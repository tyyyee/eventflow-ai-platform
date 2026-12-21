# 趣票（EventFlow）｜高并发校园文体活动抢票平台

面向校园音乐节、话剧、赛事、讲座与社团活动的高并发票务交易平台，提供**热门活动多级缓存、限时秒杀防超卖、RocketMQ 异步建单、延迟关单与模拟支付退款闭环、订单分表查询 / CORE32 分库分表**等完整后端能力，并可扩展开启校园周边生活模块（商铺发现、优惠券、评价社区及选店/客服智能助手）。

> **技术栈**：Java 17 · Spring Boot · MySQL 8 · Redis（Lua / Bloom Filter）· Caffeine · Apache RocketMQ 5.3.2 · ShardingSphere（可选分片 Profile）· React / Vite · Prometheus / Grafana

---

## 核心架构

```mermaid
flowchart LR
    Client["用户端 / 运营后台 (React + Vite)"] --> API["Spring Boot API (Cookie + CSRF + 限流)"]

    subgraph ReadPath["高并发读链路：多级缓存"]
        API --> L1["Caffeine 本地缓存 (逻辑过期)"]
        L1 -->|Miss| BF["Bloom Filter (防穿透)"]
        BF -->|Pass| L2["Redis 缓存 (互斥重建 + 失效通知)"]
        L2 -->|Bounded Fallback| DBRead[("MySQL 活动库")]
    end

    subgraph TradePath["高并发交易链路：准入限流、防超卖与热点锁解耦"]
        API --> Gate["前置准入层 (Semaphore + Redis 限流 + 250ms 内存积压采样)"]
        Gate --> Lua["Redis Lua 原子预扣 + 一人一单 + Epoch 校验"]
        Lua --> AcceptTx["MySQL 异步受理: epoch FOR SHARE + ux_request(V21 无外键锁)/ux_outbox"]
        AcceptTx --> Relay["Outbox Relay (租约领取 + 4 并发窗口 + 退避重试)"]
        Relay --> MQOrder[["RocketMQ 5.3.2 建单 Topic"]]
        MQOrder --> OrderConsumer["幂等建单消费 (ux_activity FOR UPDATE + 条件扣库)"]
        OrderConsumer --> OrderTx["MySQL 事务: ux_order + ux_close_task + 补偿动作"]
    end

    subgraph PayClosePath["支付与延迟关单闭环"]
        OrderTx --> CloseRelay["DelayedClose 发送器 (setDeliverTimeMs)"]
        CloseRelay --> MQClose[["RocketMQ 延迟关单 Topic"]]
        MQClose --> CloseConsumer["关单消费 + MySQL 定时兜底扫描"]
        API --> PaySvc["模拟支付服务 (SANDBOX_PAYMENTS)"]
        PaySvc <-->|CAS 条件更新 + 行锁协调| CloseConsumer
        PaySvc -->|关单后迟到付款 / 重复扣款| RefundJob["持久化退款任务 ux_refund + 幂等渠道账本"]
    end

    subgraph ScaleObs["查询扩展与可观测"]
        OrderTx --> Proj["异步订单投影 (32 张按用户分表 / 可选 CORE32 4库×8表)"]
        API --> Prom["Prometheus / Grafana + 库存不变量巡检"]
    end
```

---

## 核心交易时序

### 1. 高并发秒杀与 Outbox → RocketMQ 异步建单（含崩溃恢复）

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant A as Trading API & Admission
    participant R as Redis (限流 / Lua 预扣)
    participant DB as MySQL (业务库)
    participant O as Outbox Relay (Delivery)
    participant MQ as RocketMQ 5.3.2
    participant C as 建单消费者

    U->>A: POST /v2/requests (带幂等键 requestId)
    A->>A: 参数校验 + Semaphore 槽位 + 250ms 积压快照检查
    A->>R: 用户/活动限流 + 售罄提示检查
    alt 触发 429 / 503 / 409
        A-->>U: 直接快速失败 (0 库存预扣、0 DB 写入；丢响应可走 GET /v2/requests/by-key)
    else 准入通过
        A->>R: Lua 原子校验一人一单 + 预扣库存 + 校验 Epoch
        alt 售罄 / 已购 / Epoch 失效
            R-->>A: 拒绝并返回原因
            A-->>U: 返回明确状态
        else 预扣成功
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

## 核心功能模块

| 模块 | 实现机制 | 关键代码 / 文档 |
| :--- | :--- | :--- |
| **多级缓存与热点治理** | Caffeine → Redis → MySQL 多级缓存；Bloom Filter 过滤无效 ID 缓解穿透；逻辑过期 + 互斥锁重建缓解击穿；失效通知与有界回源保障一致性 | `ShopCache` · `ShopBloom` · [百万级缓存压测](docs/verification/2026-10-30-cache-million/README.md) |
| **高并发防超卖与热点锁解耦** | 前置 `Admission` 限流与 250ms 周期积压采样阻断拒绝流量反打；Redis Lua 原子预扣 + `ux_reservation_epoch FOR SHARE` 共享锁解耦异步受理与消费端 `ux_activity` 排他锁；`UNIQUE(user_id, request_key)` + `rebuild` 排他栅栏保障强一致 | `Admission` · `Trading` · `Reservations` · [热点锁与准入优化验收](docs/verification/2026-12-21-hotspot-lock-and-admission/README.md) |
| **RocketMQ 异步建单与 Outbox** | MySQL 请求表与 `ux_outbox` 同事务提交；`Delivery` 有界窗口 + 租约领取 + 指数退避重试；仅 `SEND_OK` 标记已发；消费端幂等、毒消息持久化落 `ux_mq_poison` | `Delivery` · `RocketMessageBus` · [RocketMQ 改造与验收](docs/engineering/RocketMQ迁移与验收.md) |
| **延迟关单与模拟支付退款** | RocketMQ 5.3.2 绝对时间延迟消息触发 + MySQL `ux_close_task` 定时兜底；CAS 条件更新解决支付/关单并发；模拟支付重复回调去重、双渠道多扣与关单后迟到付款自动退款 | `DelayedClose` · `Payments` · `PaymentApi` · [支付与关单说明](docs/learning/06-延迟关单与模拟支付.md) |
| **订单查询扩展与分库分表** | 默认单库异步投影至按用户路由的 **32 张查询表**（版本号防乱序 + 定时核对修复）；可选 `-Psharding` 启用跨实例历史库或 **CORE32 主交易模式（4 库 × 8 表）** | `OrderProjection` · `core32.*` · [核心业务分库分表](docs/learning/09-核心业务分库分表-按参考文档学习.md) |
| **候补与活动规划** | 售罄后候补排队，释放票额沿用同一预占建单规则；Discovery / Planner / Review 多阶段规划并用 Java 校验时间、预算与余票 | `Waitlists` · `planning.*` |
| **扩展模块：校园周边生活与助手** | 通过 `LOCAL_LIFE_ENABLED=true` 可选开启商铺、免费券、评价社区、个人中心与运营后台；内置只读票务/选店/客服智能助手（工具白名单，严禁自动锁票下单） | [产品 PRD](docs/product/校园周边生活平台-PRD.md) · [生活平台实现](docs/engineering/校园周边生活平台-运行与实现.md) · [票务助手说明](docs/engineering/第一期智能票务助手.md) |

---

## 实测压测与故障验收数据

> 以下所有数据均来自本仓库留档的真实本地测试与压测记录，已标明测试条件与边界，不夸大为生产集群极限。

### 1. 百万级模拟数据多级缓存对照压测

- **测试条件**：100 万条模拟商家数据、独立 MySQL 8 + Redis、双 384 MiB JVM 实例、256 真实 Cookie 会话鉴权、AB/BA 交替多轮计量，累计 **7,349,486 次请求**（详见 [完整报告](docs/verification/2026-10-30-cache-million/README.md)）。
- **对照组 vs 优化组**：Redis 单级 TTL 缓存 vs Caffeine + Redis（逻辑过期 + 互斥重建 + Bloom Filter）。

| 场景 | 并发 | 成功 QPS（前 → 后） | P95 延迟 ms（前 → 后） | QPS 变化 | P95 降幅 | 错误数（前 / 后） |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| **1000 热点（80% 访问前 20%，主场景）** | 32 | 10,520 → **11,340** | 5.39 → **4.85** | **+7.8%** | **-10.0%** | 0 / 0 |
| 1000 热点（80/20） | 8 | 7,727 → **9,260** | 1.51 → **1.29** | **+19.8%** | **-14.2%** | 0 / 0 |
| 1000 热点（80/20） | 64 | 9,697 → **11,311** | 10.66 → **8.68** | **+16.6%** | **-18.5%** | 0 / 0 |
| 20 极热点（诊断场景） | 32 | 10,502 → **12,333** | 5.39 → **4.45** | **+17.4%** | **-17.5%** | 0 / 0 |
| 10,000 商家均匀访问（边界对照组） | 32 | 10,141 → 9,251 | 5.71 → 6.45 | -8.8% | -12.9% | 64 / **0** |

- **防穿透实测**：2,000 个无效 ID 探测请求中，Bloom Filter 直接拦截 **1,982 个（99.1%）**，全部返回 `404`。
- **工程边界结论**：本地缓存收益高度依赖热点命中率；在完全均匀的 10,000 Key 访问下因命中率下降与异步刷新开销出现 QPS 回落，但错误数从 64 降至 0。

### 2. 高并发抢票准入、真机 MySQL 8.0 热点锁解耦与集成验收

最新瓶颈优化与真机复验（2026-12-21，[验收报告](docs/verification/2026-12-21-hotspot-lock-and-admission/README.md)）：

- **真实中间件集成（MySQL 8.0.31 V1→V21 + Redis + RocketMQ 5.3.2）**：`MiddlewareTest` **32/32** + `ReliabilityIntegrationTest` **8/8** 共 **40/40 全部通过**（JVM `GMT+08:00` 与 `UTC` 双时区复验通过）。
- **核心单元测试（H2 MySQL 模式）**：`HotspotOptimizationTest` 等 11 个测试类共 **71/71 全部通过**。

| 验证维度 | 验证环境 | 实测结果 |
| :--- | :--- | :--- |
| **真机 InnoDB 热点行锁解耦（RC & RR）** | MySQL 8.0.31（`V21` 解除 `ux_request` 物理外键 + `ux_reservation_epoch FOR SHARE`） | 消费端持有 `ux_activity FOR UPDATE` 期间，8 个工作线程并发提交 16 笔异步受理**全部在释放前直接提交**；随后 16 笔建单完成，不变量为 0 |
| **跨时区积压超龄保护** | MySQL 8.0.31（`UTC`）+ JVM `GMT+08:00` / `UTC` | SQL `TIMESTAMPDIFF` 消除 8 小时偏移，`MiddlewareTest` 32/32 与 UTC 对照全通过 |
| **限流前置与丢响应回查** | H2 + Redis 限流桩（200 请求：20 通过 / 180 触发 429） | 180 笔拒绝请求 0 次触碰 `reserve()`、0 次触发 `releaseNow()` 与 MySQL 写入；429 期间通过 `GET /v2/requests/by-key/{key}` 可恢复原结果 |
| **积压内存采样与严格 5 秒 fail-closed** | H2 确定性时钟与故障注入 | 500 次连续准入仅执行 1 次积压 SQL；250ms 失败退避防串行雪崩，慢查询跨越 5 秒边界严格返回 `503 ADMISSION_UNAVAILABLE` |

### 3. 模拟支付、延迟关单与 Outbox 故障闭环验收

最新故障注入回归（2026-12-16，[验收报告](docs/verification/2026-12-16-payment-fault-closed-loop/README.md)）：`PaymentFaultClosedLoopTest` + `PaymentsTest` + `DeliveryErrorTest` + `DeliveryWindowTest` + `TradingTest` 共 **51/51 项全部通过（0 失败、0 错误、0 跳过）**。

| 故障测试场景 | 注入方式与并发度 | 实测验证结果 |
| :--- | :--- | :--- |
| **高并发创建支付单幂等** | 8 线程同 `requestId` 并发创建 | 返回唯一 `paymentId`，`ux_payment=1` |
| **高并发重复支付回调** | 10 线程同 `channelId` 并发回调 | 全部返回 `APPLIED`，`ux_payment_receipt=1`，`ux_refund=0`，订单 `CONFIRMED` |
| **双渠道并发重复扣款** | 2 线程不同 `channelId` 同时扣同一支付单 | 1 笔 `APPLIED` + 1 笔自动退款，最终支付单保持 `PAID`、订单保持 `CONFIRMED` |
| **早到/迟到关单与延迟支付竞态** | 关单消息提前到达重投 + 付款后重放关单与兜底扫描 | 已支付订单保持 `CONFIRMED`，0 库存回补、0 误退款 |
| **关单后迟到付款自动退款 + 退款崩溃恢复** | 关单后 10 并发迟到回调 → 渠道首次超时退避 → 渠道落账后本地崩溃重启 | 订单不复活，`ux_refund=1`；重启重放后渠道账本 `ux_sandbox_refund=1`，支付单 `REFUNDED`，库存精确恢复 1 次 |
| **Outbox 崩溃重发 + 消费 ACK 丢失** | Broker 故障退避 → `send-before-mark` 崩溃重发 → `commit-before-ack` 消费重投 | 经 3 次重复/重投消费仍仅 1 张订单、1 条关单任务，库存精确扣 1，不变量为 0 |
| **真实 RocketMQ 5.3.2 回归与 JVM 强杀恢复** | 真实 MySQL 8 + Redis + RocketMQ 5.3.2 + 四库 CORE32（[2026-10-29 报告](docs/verification/2026-10-29-rocketmq/README.md)） | 完整回归 160 通过、四库专项 18 通过、11 组 HTTP 故障联调与 JVM 强杀重启恢复全部通过，不变量与错片数均为 0 |

### 4. 订单主表分库分表（CORE32：4 库 × 8 表）存储拆分实测

- 100 万条合成订单在单表与 4 库 × 8 表分片下的空间分布（详见 [容量测试明细](docs/verification/2026-10-27-core32-capacity/benchmark-table.md)）：
  - 单库单表：数据 + 索引 **283.31 MiB**（1,000,000 行）
  - CORE32（4 库 × 8 表）：单张分表 **11.58 MiB**（均匀分布 **31,250 行/表**），显著降低单表索引深度与维护成本

---

## 本地运行与复现

需要 **Java 17**、**Maven 3.9+**、**Node.js 22+**、**Docker Compose**。配置由脚本生成，不提交 `.env`。

### 方式一：标准票务模式（RocketMQ + 模拟支付）

```bash
bash run.sh init
bash run.sh up
bash run.sh build
bash run.sh dev
```

- 前端入口：`http://127.0.0.1:4176`（代理 `/v2` 至后端 `8093`）
- 本机中间件端口：MySQL `23307`、Redis `26380`、RocketMQ NameServer/Broker `39876/39911`
- `bash run.sh dev` 默认开启 `SANDBOX_PAYMENTS=true`（仅模拟支付流程，不涉及真实资金）；关闭可执行 `SANDBOX_PAYMENTS=false VITE_SANDBOX_PAYMENTS=false bash run.sh dev`
- 规划模块演示：`PLANNING_MODE=stub bash run.sh dev`（真实模型可配置 `PLANNING_MODE=deepseek` 与 `DEEPSEEK_API_KEY`）

### 方式二：Docker Compose 与可观测栈

```bash
bash run.sh init
docker compose up -d --build                          # 入口 http://127.0.0.1:8080
docker compose --profile observability up -d --build  # Prometheus :29090, Grafana :23000
```

### 方式三：Windows 独立模块脚本（可选扩展）

- **校园周边生活与选店/客服助手**（`LOCAL_LIFE_ENABLED=true`，单库模式）：`./backend/scripts/local-life.ps1 start`（入口 `http://127.0.0.1:4386`；需与 `CORE32_ENABLED` 互斥）
- **第一期智能票务助手**（默认 `ASSISTANT_MODE=stub`，可配 DeepSeek）：`./backend/scripts/assistant-local.ps1 start`（入口 `http://127.0.0.1:4286`）
- **CORE32 主交易四库模式**：需 `-Psharding` 构建并通过 `./backend/scripts/core32-local.ps1` 启动

---

## 测试命令

```bash
# 运行热点锁解耦、准入保护、模拟支付与 Outbox 全套核心故障测试（无需外部中间件，H2 MySQL 模式）
mvn -f backend/pom.xml -B -ntp test -Dtest='HotspotOptimizationTest,TradingTest,PaymentsTest,PaymentFaultClosedLoopTest,DeliveryErrorTest,DeliveryWindowTest,WaitlistsTest,ReservationsPagingTest,ShopCacheTest,ShopBloomTest,CacheCircuitTest'

# 运行全部后端单元测试（外部中间件集成测试自动按环境变量跳过）
bash run.sh test

# 运行完整中间件集成验收（需先启动 MySQL / Redis / RocketMQ）
bash run.sh verify
```

---

## 目录结构

```text
backend/         Spring Boot 后端、Flyway 迁移（V1–V16+）、单元测试与故障注入/压测脚本
frontend/        React + Vite 统一前端（票务主流程 + 可选本地生活与助手视图）
infra/           RocketMQ、MySQL、Prometheus、Grafana 部署配置
compose.yaml     全容器部署配置（compose.host.yaml 用于本机 JVM 连接容器中间件）
run.sh           统一初始化、启动、构建与测试入口
docs/            架构/工程文档、学习笔记与各轮完整验收证据（docs/verification/）
```

## 深入阅读

- [资料总导航](docs/资料导航.md) · [后端工程收尾清单](docs/后端收尾清单.md)
- [RocketMQ 异步建单与延迟关单改造说明](docs/engineering/RocketMQ迁移与验收.md)
- [延迟关单、CAS 支付与退款补偿](docs/learning/06-延迟关单与模拟支付.md)
- [订单查询分库分表](docs/learning/07-订单查询分库分表.md) · [核心业务分库分表（CORE32）](docs/learning/09-核心业务分库分表-按参考文档学习.md)
- [百万级缓存压测报告](docs/verification/2026-10-30-cache-million/README.md) · [热点锁与准入优化验收](docs/verification/2026-12-21-hotspot-lock-and-admission/README.md) · [支付与 Outbox 故障闭环验收](docs/verification/2026-12-16-payment-fault-closed-loop/README.md)
