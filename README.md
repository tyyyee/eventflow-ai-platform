# EventFlow｜高并发票务交易系统

面向演出、赛事等限时限量票务场景的高并发交易系统，聚焦后端交易核心链路：**热点行锁解耦与准入保护、Transactional Outbox + RocketMQ 可靠异步建单、延迟关单与模拟支付退款闭环、ShardingSphere-JDBC 4 库 × 8 表分库分表、多级缓存热点调优与故障注入验证**。

> **技术栈**：Java 17 · Spring Boot 3.3 · MySQL 8 · Redis（Lua / Bloom Filter）· Caffeine · Apache RocketMQ 5.3.2 · ShardingSphere-JDBC（`-Psharding`）· React / Vite · Prometheus / Grafana

---

## 核心架构

```mermaid
flowchart LR
    Client["用户端 / 运营后台 (React + Vite)"] --> API["Spring Boot API (Cookie + CSRF + 限流)"]

    subgraph ReadPath["高并发读链路：多级缓存与回源保护"]
        API --> L1["Caffeine 本地缓存 (逻辑过期)"]
        L1 -->|Miss| BF["Bloom Filter (无效 ID 拦截)"]
        BF -->|Pass| L2["Redis 缓存 (互斥重建 + 失效通知)"]
        L2 -->|Bounded Fallback| DBRead[("MySQL 活动库")]
    end

    subgraph TradePath["高并发交易链路：准入保护、热点锁解耦与 Outbox 异步建单"]
        API --> Gate["前置准入层 (Semaphore + Redis 限流 + 250ms 积压采样)"]
        Gate --> Lua["Redis Lua 原子预占 + 资格校验 + Epoch 校验"]
        Lua --> AcceptTx["MySQL 异步受理: epoch FOR SHARE + ux_request(V21 解除外键锁) + ux_outbox"]
        AcceptTx --> Relay["Outbox Relay (FOR UPDATE SKIP LOCKED + 4 并发窗口 + 退避重试)"]
        Relay --> MQOrder[["RocketMQ 5.3.2 建单 Topic"]]
        MQOrder --> OrderConsumer["幂等建单消费 (ux_activity FOR UPDATE + 条件扣库)"]
        OrderConsumer --> OrderTx["MySQL 事务: ux_order + ux_close_task + 补偿动作"]
    end

    subgraph PayClosePath["交易状态机：支付回调、延迟关单与迟到付款退款闭环"]
        OrderTx --> CloseRelay["DelayedClose 发送器 (setDeliverTimeMs)"]
        CloseRelay --> MQClose[["RocketMQ 延迟关单 Topic"]]
        MQClose --> CloseConsumer["关单消费 + MySQL 定时兜底扫描"]
        API --> PaySvc["模拟支付服务 (SANDBOX_PAYMENTS)"]
        PaySvc <-->|CAS 条件更新 + 行锁协调| CloseConsumer
        PaySvc -->|关单后迟到付款 / 重复扣款| RefundJob["持久化退款任务 ux_refund + 幂等渠道账本"]
    end

    subgraph ScaleObs["水平拆分与可观测"]
        OrderTx --> Sharding["订单查询 32 分表投影 / 可选 CORE32 (4 库 × 8 表)"]
        API --> Prom["Prometheus / Grafana + 库存不变量巡检"]
    end
```

---

## 核心交易时序

### 1. 热点行锁解耦与 Outbox → RocketMQ 可靠异步建单

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant A as Trading API & Admission
    participant R as Redis (限流 / Lua 预占)
    participant DB as MySQL (业务库)
    participant O as Outbox Relay (Delivery)
    participant MQ as RocketMQ 5.3.2
    participant C as 建单消费者

    U->>A: POST /v2/requests (带幂等键 requestId)
    A->>A: 参数校验 + Semaphore 槽位 + 250ms 积压快照检查
    A->>R: 用户/活动限流 + 售罄提示检查
    alt 触发 429 / 503 / 409
        A-->>U: 直接快速失败 (0 库存预占、0 DB 写入；丢响应可走 GET /v2/requests/by-key)
    else 准入通过
        A->>R: Lua 原子校验资格 + 预占库存 + 校验 Epoch
        alt 售罄 / 重复抢购 / Epoch 失效
            R-->>A: 拒绝并返回原因
            A-->>U: 返回明确状态
        else 预占成功
            A->>DB: epoch FOR SHARE + 快照读活动 + 写 ux_request(V21 解除外键锁) + ux_outbox
            DB-->>A: 事务提交成功 (不阻塞于消费端 ux_activity FOR UPDATE)
            A-->>U: 返回 202 已受理 (requestId)
            O->>DB: FOR UPDATE SKIP LOCKED 领取待发 Outbox (4 并发窗口)
            O->>MQ: 发送建单消息 (仅 SEND_OK 才标记 sent_at)
            Note over O,DB: 若发 MQ 后、标记 sent_at 前崩溃 (send-before-mark)<br/>重启后租约过期重发，由消费端幂等兜底
            MQ->>C: 投递建单消息
            C->>DB: 锁 ux_activity FOR UPDATE，条件扣减 + 写 ux_order + 写 ux_close_task
            Note over C,MQ: 若提交后 ACK 丢失 (commit-before-ack)<br/>Broker 重投时读取终态直接幂等返回，不重复建单
            C-->>MQ: 消费成功 (ACK)
        end
    end
```

### 2. 模拟支付、RocketMQ 延迟关单与迟到付款自动退款

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户 / 模拟支付渠道
    participant P as Payments 服务
    participant DB as MySQL (订单/支付/退款)
    participant MQ as RocketMQ 延迟关单
    participant D as DelayedClose 消费者

    Note over DB,MQ: 建单时同事务写入 ux_close_task，发送绝对时间戳延迟消息

    par 支付回调路径
        U->>P: 支付成功通知 (paymentId, channelId, amount)
        P->>DB: 校验归属/金额 + 按 channelId 唯一去重
        P->>DB: CAS 条件更新 ux_order (PENDING_CONFIRM -> CONFIRMED)
        alt CAS 成功 (订单未关闭且未过期)
            P->>DB: 记回执 APPLIED + 标记支付单 PAID + 完成关单任务
            P-->>U: 返回 APPLIED (出票确认)
        else CAS 失败 (订单已 EXPIRED / CANCELLED 或已 PAID)
            P->>DB: 记回执 REFUND_PENDING + 持久化退款任务 ux_refund
            P-->>U: 返回 REFUND_PENDING (不复活订单/不重复扣库存)
        end
    and 延迟关单路径 (含 MySQL 兜底扫描)
        MQ->>D: 到达截止时间触发关单
        D->>DB: CAS 条件更新 ux_order (PENDING_CONFIRM -> EXPIRED)
        alt 首次关闭成功
            D->>DB: 同事务回补 MySQL 库存 + 写 Redis 库存恢复动作 RESTORE
        else 订单已 CONFIRMED 或已 EXPIRED
            D-->>MQ: 幂等结束，不覆盖已支付订单、不重复回补库存
        end
    end

    loop 后台退款补偿任务 (指数退避重试，上限 60s)
        P->>DB: 独立事务写入模拟渠道退款账本 ux_sandbox_refund (channelId 唯一)
        P->>DB: 本地事务标记 ux_refund.done_at、回执与支付单 REFUNDED
    end
```

---

## 核心技术模块

| 模块 | 实现机制 | 关键类 / 验收文档 |
| :--- | :--- | :--- |
| **热点行锁解耦与准入保护** | 定位 `ux_request` 外键隐式锁与消费端 `ux_activity FOR UPDATE` 冲突，通过 V21 解除物理外键 + `ux_reservation_epoch FOR SHARE` 共享锁解耦受理与建单；前置 Semaphore + Redis 限流 + 250ms 积压采样拦截过载 | `Admission` · `Trading` · `Reservations` · [2026-12-25 抢票链路对照实验](docs/verification/2026-12-25-trade-path/README.md) · [2026-12-21 热点锁验收](docs/verification/2026-12-21-hotspot-lock-and-admission/README.md) |
| **Outbox + RocketMQ 异步建单** | 请求表与 `ux_outbox` 同事务提交；`Delivery` 采用 `FOR UPDATE SKIP LOCKED` 租约领取、有界并发窗口与退避重试，仅 `SEND_OK` 标记已发；消费端幂等、毒消息持久化落 `ux_mq_poison` | `Delivery` · `RocketMessageBus` · [RocketMQ 改造与验收](docs/engineering/RocketMQ迁移与验收.md) |
| **交易状态机与支付退款闭环** | RocketMQ 5.3.2 延迟消息 + MySQL `ux_close_task` 定时兜底扫描；CAS 条件更新协调支付与关单并发；模拟支付重复回调去重、双渠道多扣与关单后迟到付款自动退款 | `DelayedClose` · `Payments` · `PaymentApi` · [2026-12-16 故障闭环验收](docs/verification/2026-12-16-payment-fault-closed-loop/README.md) |
| **订单分库分表（CORE32）** | 基于 ShardingSphere-JDBC 按 `user_id` 将订单及关联交易表拆分至 **4 库 × 8 表**，通过绑定表、Snowflake 与订单定位目录支持交易路由及订单号查询；支持增量镜像与迁移校验回退 | `com.eventflow.core32.*` · `OrderProjection` · [核心业务分库分表](docs/learning/09-核心业务分库分表-按参考文档学习.md) |
| **多级缓存与回源保护** | Caffeine → Redis → MySQL 多级缓存；Bloom Filter 拦截无效 ID；逻辑过期 + 互斥锁重建缓解击穿；Redis 异常时限制数据库回源并发 | `ShopCache` · `ShopBloom` · `CacheCircuit` · [百万级缓存压测](docs/verification/2026-10-30-cache-million/README.md) |
| **候补补位与可观测** | 售罄后候补排队，释放票额沿用统一预占建单规则；集成 Prometheus / Grafana 监控与库存不变量巡检 | `Waitlists` · `BusinessMetrics` |

---

## 实测压测与故障注入验收数据

> 以下数据均来自本仓库留档的真实本地压测与故障注入实验，已标明测试环境与边界条件，不夸大为线上集群极限。

### 1. 热点行锁解耦本地对照实验（2026-12-25）

- **测试条件**：独立 MySQL 8.0.31 + Redis + RocketMQ 5.3.2，Java 17 / Spring Boot，对比旧方案（活动行 `FOR UPDATE` + 请求表物理外键）与优化方案（`epoch FOR SHARE` + V21 解除外键），三轮中位数（详见 [完整报告](docs/verification/2026-12-25-trade-path/README.md)）。

| 并发 | 组别 | 已受理并建单 | HTTP 202 P95（ms） | 端到端建单 P95（s） | 建单 TPS | MySQL 累计行锁等待（s） |
| ---: | --- | ---: | ---: | ---: | ---: | ---: |
| 48 | 优化前（A 组） | 900 / 900 | 1,031 | 17.61 | 33.76 | 105.38 |
| 48 | **优化后（B 组）** | 900 / 900 | **824（-20.1%）** | **13.71（-22.2%）** | **35.47（+5.1%）** | **9.39（-91.1%）** |

- 正式统计 18 轮、11,700 次请求，11,342 笔已受理请求均生成唯一订单，库存差异与未决预占均为 0。

### 2. 模拟支付、延迟关单与 Outbox 故障闭环验收（2026-12-16 & 2026-10-29）

- 核心故障注入回归（[验收报告](docs/verification/2026-12-16-payment-fault-closed-loop/README.md)）：`PaymentFaultClosedLoopTest` 等 5 个测试类 **51/51 全部通过**。
- 真实中间件故障联调（MySQL 8 + Redis + RocketMQ 5.3.2 + 四库 CORE32，[2026-10-29 报告](docs/verification/2026-10-29-rocketmq/README.md)）：完成 **11 组 HTTP 故障联调**（覆盖 JVM 强杀、Broker/Redis/单库中断、Outbox `send-before-mark` 与 `commit-before-ack` 重投、关单后 10 并发迟到付款自动退款与退款崩溃恢复），订单唯一性与库存不变量均通过校验。

### 3. 百万级模拟数据多级缓存对照压测（2026-10-30）

- **测试条件**：100 万条模拟数据、双 384 MiB JVM 实例、256 Cookie 会话、AB/BA 多轮对照（详见 [完整报告](docs/verification/2026-10-30-cache-million/README.md)）。
- **对照组 vs 优化组**：Redis 单级缓存 vs Caffeine + Redis（逻辑过期 + 互斥重建 + Bloom Filter）。

| 场景 | 并发 | 成功 QPS（前 → 后） | P95 延迟 ms（前 → 后） | QPS 变化 | P95 降幅 | 错误数（前 / 后） |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| **1,000 热点（80/20）** | 64 | 9,697 → **11,311** | 10.66 → **8.68** | **+16.6%** | **-18.5%** | 0 / 0 |
| 1,000 热点（80/20） | 32 | 10,520 → **11,340** | 5.39 → **4.85** | **+7.8%** | **-10.0%** | 0 / 0 |
| 20 极热点 | 32 | 10,502 → **12,333** | 5.39 → **4.45** | **+17.4%** | **-17.5%** | 0 / 0 |
| 10,000 均匀访问（边界对照） | 32 | 10,141 → 9,251 | 5.71 → 6.45 | -8.8% | -12.9% | 64 / **0** |

### 4. 订单主表分库分表（CORE32：4 库 × 8 表）容量复核（2026-10-27）

- 100 万条合成主订单水平拆分验证（[容量复核](docs/verification/2026-10-27-core32-capacity/benchmark-table.md)）：
  - 单库单表：数据 + 索引 **283.31 MiB**（1,000,000 行）
  - CORE32（4 库 × 8 表）：单张分表 **11.58 MiB**（均匀分布 **31,250 行/表**），并完成路由、连接上限及单分库导出恢复验证。

---

## 本地运行与测试

环境要求：**Java 17**、**Maven 3.9+**、**Node.js 22+**、**Docker Compose**。

### 启动标准票务交易模式（RocketMQ + 模拟支付）

```bash
bash run.sh init
bash run.sh up
bash run.sh build
bash run.sh dev
```

- 前端入口：`http://127.0.0.1:4176`（代理 `/v2` 至后端 `8093`）
- 本机中间件端口：MySQL `23307`、Redis `26380`、RocketMQ NameServer/Broker `39876/39911`
- Docker Compose 与可观测栈：`docker compose --profile observability up -d --build`（Prometheus `:29090`，Grafana `:23000`）
- CORE32 四库分片模式：使用 `-Psharding` 构建并通过 `./backend/scripts/core32-local.ps1` 启动

### 运行测试

```bash
# 运行热点锁解耦、准入保护、模拟支付与 Outbox 全套核心单元测试（H2 MySQL 模式，无需外部中间件）
mvn -f backend/pom.xml -B -ntp test -Dtest='HotspotOptimizationTest,TradingTest,PaymentsTest,PaymentFaultClosedLoopTest,DeliveryErrorTest,DeliveryWindowTest,WaitlistsTest,ReservationsPagingTest,ShopCacheTest,ShopBloomTest,CacheCircuitTest'

# 编译校验 CORE32 分库分表模块
mvn -f backend/pom.xml -B -ntp -Psharding test-compile

# 运行完整外部中间件集成验收（需先启动 MySQL / Redis / RocketMQ）
bash run.sh verify
```

---

## 目录结构

```text
backend/         Spring Boot 后端 (com.eventflow)、Flyway 迁移 (V1–V21)、单元测试与压测/故障脚本
frontend/        React + Vite 票务前端界面
infra/           RocketMQ、MySQL、Prometheus、Grafana 部署配置
compose.yaml     容器编排配置
run.sh           统一初始化、构建与测试入口
docs/            架构文档与各轮验收证据 (docs/verification/)
```
