# EventFlow｜高并发票务与 Agent 授权交易系统

> **High-Concurrency Ticketing & Agent-Authorized Commerce**

面向演出、赛事等限时限量票务场景的高并发交易与智能体受限授权系统。项目在原有高并发交易底座（**热点行锁解耦与准入保护、Transactional Outbox + RocketMQ 可靠异步建单、延迟关单与模拟支付退款、V22 单库独立对账、ShardingSphere-JDBC 4 库 × 8 表分库分表、多级缓存调优**）之上，参考 Google AP2、蚂蚁 ACT 与 ACP 交易信任思想，构建了完整的 **Agent 委托候补授权、双状态机自动模拟支付、官方 MCP Java SDK 受控工具隔离与真实大模型闭环评测**体系。

> **技术栈**：Java 17 · Spring Boot 3.3 · MySQL 8 · Redis（Lua / Bloom Filter）· Caffeine · Apache RocketMQ 5.3.2 · ShardingSphere-JDBC（`-Psharding`）· Official MCP Java SDK（`0.14.0`，Streamable HTTP `2025-06-18`）· DeepSeek LLM（`deepseek-flash`）· React / Vite · Playwright · Prometheus / Grafana

---

## 核心架构

```mermaid
flowchart TB
    User["用户 / 外部 MCP Client"] --> WebUI["Web 购票端 & 站内委托确认页 (React + Vite)"]
    User --> AgentEntry["AI 购票助手 (DeepSeek LLM) / MCP Streamable HTTP (/v2/mcp)"]

    subgraph AgentLayer["Agent 受控接入与流量隔离层 (M2)"]
        AgentEntry --> Guard["前置安全护栏 + AgentIsolationGuard (独立限流/并发舱壁)"]
        Guard --> MCPTools["4 个受控工具: preview_checkout / create_purchase_mandate / cancel_purchase_mandate / query_payment_refund"]
    end

    subgraph MandateLayer["受限授权与双状态机执行层 (V23 / M1)"]
        MCPTools -->|仅生成 PENDING_CONFIRM 草稿| MandateDB[("ux_trade_authorization & ux_auth_execution")]
        WebUI -->|本人站内确认 / 撤销| MandateDB
        MandateDB -->|入队| Waitlist["统一候补队列 ux_waitlist (普通候补与委托共享)"]
        Waitlist -->|租约领取 + 预算/期限校验| AutoPay["自动模拟支付 & MandateLedger 账本 (崩溃查账恢复)"]
    end

    subgraph ReadPath["高并发读链路：多级缓存与回源保护"]
        WebUI --> L1["Caffeine 本地缓存 (逻辑过期)"]
        L1 -->|Miss| BF["Bloom Filter"]
        BF -->|Pass| L2["Redis 缓存 (互斥重建 + 失效通知)"]
        L2 -->|Bounded Fallback| DBRead[("MySQL 活动库")]
    end

    subgraph TradeCore["高并发交易核心：热点锁解耦、Outbox 异步建单、对账与分片"]
        WebUI --> Gate["准入层 (Semaphore + Redis 限流 + 250ms 积压采样)"]
        AutoPay --> Gate
        Gate --> Lua["Redis Lua 原子预占 + 资格/Epoch 校验"]
        Lua --> AcceptTx["MySQL 受理: epoch FOR SHARE + ux_request(V21 无外键锁) + ux_outbox"]
        AcceptTx --> Relay["Outbox Relay (SKIP LOCKED + 4 并发窗口)"]
        Relay --> MQOrder[["RocketMQ 5.3.2 建单 / 延迟关单 Topic"]]
        MQOrder --> OrderSvc["幂等建单 + 延迟关单 + CAS 支付退款 + V22 独立交易对账"]
        OrderSvc --> Sharding["订单查询 32 分表 / 可选 CORE32 (4 库 × 8 表)"]
    end
```

---

## 核心时序设计

### 1. Agent 受限授权候补与崩溃可恢复自动支付（V23 / M1–M2）

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant A as AI 助手 / MCP Server (/v2/mcp)
    participant UI as 站内可信确认页 (MandateConsole)
    participant M as TradeMandates (双状态机)
    participant W as 统一候补队列 (ux_waitlist)
    participant T as 交易核心 (Lua/Outbox/Order)
    participant L as 模拟渠道账本 (MandateLedger)

    U->>A: "活动 5001 退票时 500 元以内帮我候补，截止..."
    A->>M: create_purchase_mandate (受控工具，携带服务端注入 userId)
    M-->>A: 返回 PENDING_CONFIRM 草稿 + 站内确认链接 (不入队、不扣款)
    U->>UI: 本人核对活动、最高预算、截止时间后点击确认
    UI->>M: POST /v2/mandates/{id}/confirm (校验本人 + version)
    M->>W: 同事务置为 ACTIVE 并加入统一候补队列
    Note over W,T: 其他用户取消或超时关单释放库存
    W->>M: 领取候补，开启执行记录 ux_auth_execution (租约 + fence token)
    M->>T: 复用 Redis Lua 预占 + Outbox 异步建单 (关联 mandate_id -> order_id)
    M->>M: 行锁内复核授权未过期、未撤销、金额 <= 预算、归属一致
    M->>L: 稳定幂等键扣款写入 ux_sandbox_charge
    Note over M,L: 若扣款提交后、回执写入前 JVM 强制终止 (halt 137)<br/>重启后按原执行标识查账恢复，收敛为单笔扣款 + 订单 CONFIRMED
```

### 2. 热点行锁解耦与 Outbox → RocketMQ 可靠异步建单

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
        A-->>U: 直接快速失败 (0 库存预占、0 DB 写入)
    else 准入通过
        A->>R: Lua 原子校验资格 + 预占库存 + 校验 Epoch
        A->>DB: epoch FOR SHARE + 快照读活动 + 写 ux_request(V21 解除外键锁) + ux_outbox
        DB-->>A: 事务提交成功 (不阻塞于消费端 ux_activity FOR UPDATE)
        A-->>U: 返回 202 已受理 (requestId)
        O->>DB: FOR UPDATE SKIP LOCKED 领取待发 Outbox (4 并发窗口)
        O->>MQ: 发送建单消息 (仅 SEND_OK 才标记 sent_at)
        MQ->>C: 投递建单消息
        C->>DB: 锁 ux_activity FOR UPDATE，条件扣减 + 写 ux_order + 写 ux_close_task
        C-->>MQ: 消费成功 (ACK)
    end
```

### 3. 模拟支付、RocketMQ 延迟关单与迟到付款自动退款

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户 / 模拟支付渠道
    participant P as Payments 服务
    participant DB as MySQL (订单/支付/退款)
    participant MQ as RocketMQ 延迟关单
    participant D as DelayedClose 消费者

    par 支付回调路径
        U->>P: 支付成功通知 (paymentId, channelId, amount)
        P->>DB: 校验订单/支付单/回调三方金额与用户归属 + channelId 唯一去重
        P->>DB: CAS 条件更新 ux_order (PENDING_CONFIRM -> CONFIRMED)
        alt CAS 成功
            P->>DB: 记回执 APPLIED + 标记支付单 PAID + 完成关单任务
        else CAS 失败 (订单已 EXPIRED / CANCELLED 或已 PAID)
            P->>DB: 记回执 REFUND_PENDING + 持久化退款任务 ux_refund
        end
    and 延迟关单路径 (含 MySQL 兜底扫描)
        MQ->>D: 到达截止时间触发关单
        D->>DB: 校验无未决支付异常后 CAS 更新 ux_order -> EXPIRED，同事务回补库存 + 写 RESTORE 动作
    end

    loop 后台退款补偿任务 (指数退避重试，上限 60s)
        P->>DB: 校验请求/订单/支付单归属一致后写入 ux_sandbox_refund (channelId 唯一)
        P->>DB: 标记 ux_refund.done_at、回执与支付单 REFUNDED
    end
```

---

## 核心技术模块

| 模块 | 实现机制 | 关键类 / 验收文档 |
| :--- | :--- | :--- |
| **热点行锁解耦与准入保护（V21）** | 定位 `ux_request` 外键隐式锁与消费端 `ux_activity FOR UPDATE` 冲突，通过 V21 解除物理外键 + `ux_reservation_epoch FOR SHARE` 解耦受理与建单；前置 Semaphore + Redis 限流 + 250ms 积压采样拦截过载 | `Admission` · `Trading` · `Reservations` · [热点锁对照实验](docs/verification/2026-12-25-trade-path/README.md) |
| **Outbox + RocketMQ 异步建单** | 请求表与 `ux_outbox` 同事务提交；`Delivery` 采用 `FOR UPDATE SKIP LOCKED` 租约领取、4 并发窗口与退避重试，仅 `SEND_OK` 标记已发；消费端幂等与毒消息落库 `ux_mq_poison` | `Delivery` · `RocketMessageBus` · [RocketMQ 改造与验收](docs/engineering/RocketMQ迁移与验收.md) |
| **交易状态机与单库独立对账（V22 / M0）** | RocketMQ 5.3.2 延迟关单 + `ux_close_task` 兜底扫描；CAS 协调支付与关单并发；支付回调三方金额与归属校验；V22 独立交易对账引擎自动收敛可修复异常，金额/归属冲突转 `MANUAL` 人工核验 | `Payments` · `DelayedClose` · `TradeReconciliation` · [M0 对账验收](docs/verification/2026-12-27-agent-authorized-commerce/README.md) |
| **Agent 授权交易与自动模拟支付（V23 / M1）** | 授权状态机（`ux_trade_authorization`）与执行状态机（`ux_auth_execution`）分离建模；复用统一候补队列；数据库租约 + fence token + 锁内复核过期/撤销/预算/全链路归属绑定；`MandateLedger` 模拟渠道账本支持崩溃查账恢复 | `TradeMandates` · `MandateLedger` · `Waitlists` · [M1 授权交易验收](docs/verification/2026-12-28-agent-authorized-commerce/README.md) |
| **官方 MCP SDK 与站内可信确认（M2）** | 集成官方 MCP Java SDK（`mcp-core 0.14.0`，Streamable HTTP `/v2/mcp`），仅暴露 4 个受控工具（严禁暴露扣款/确认/回执接口）；`AgentIsolationGuard` 隔离并发与限流；站内 `MandateConsole` 本人确认/撤销；运行时对 `IDEMPOTENCY_CONFLICT` / `MANDATE_EXISTS` 确定性早停 | `MandateMcpServerConfig` · `MandateAgentTools` · `AgentIsolationGuard` · `AssistantRuntime` · [M2 验收报告](docs/verification/2026-12-29-agent-authorized-commerce/README.md) |
| **分库分表（CORE32）与多级缓存** | ShardingSphere-JDBC 按 `user_id` 拆分至 **4 库 × 8 表**（Snowflake + 订单定位目录）；Caffeine + Redis + Bloom Filter 多级缓存与回源并发保护 | `com.eventflow.core32.*` · `ShopCache` · `ShopBloom` · [百万级缓存压测](docs/verification/2026-10-30-cache-million/README.md) |

---

## 实测压测、故障注入与真实大模型评测数据

> 以下数据均来自本仓库留档的真实本地压测、故障注入与真实在线大模型评测实验，已如实标明实验条件、未达标项与边界，不夸大为线上集群极限。

### 1. 热点行锁解耦本地对照实验（2026-12-25）

- **测试条件**：独立 MySQL 8.0.31 + Redis + RocketMQ 5.3.2，三轮中位数（详见 [完整报告](docs/verification/2026-12-25-trade-path/README.md)）。

| 并发 | 组别 | 已受理并建单 | HTTP 202 P95（ms） | 端到端建单 P95（s） | 建单 TPS | MySQL 累计行锁等待（s） |
| ---: | --- | ---: | ---: | ---: | ---: | ---: |
| 48 | 优化前（A 组） | 900 / 900 | 1,031 | 17.61 | 33.76 | 105.38 |
| 48 | **优化后（B 组）** | 900 / 900 | **824（-20.1%）** | **13.71（-22.2%）** | **35.47（+5.1%）** | **9.39（-91.1%）** |

### 2. M3 委托竞争、公平性、真实 JVM 强杀恢复与混合流量压测（2026-12-29）

- **测试条件**：真实 MySQL 8.0.31 + Redis + RocketMQ 5.3.2（详见 [M3 验收报告](docs/verification/2026-12-29-agent-authorized-commerce/m3-report.md)）。
  - **1,000 份委托竞争 100 张释放票（B7）**：完成 **100 笔成交**、其余 **900 份继续候补**，0 超卖、0 重复扣款、0 越权执行。
  - **普通候补与委托混排公平性（B7）**：3 轮交替混排均未发现无理由插队。
  - **真实独立 JVM 强杀与查账恢复（B5）**：在模拟扣款提交后、回执写入前对独立子进程执行 `Runtime.halt(137)` 强制终止，新进程启动后按原执行标识查账恢复，收敛为**单笔模拟扣款**与唯一 `CONFIRMED` 订单。
  - **9 轮 C0/C1/C2 混合流量隔离对照（12,000 笔逐请求样本）**：100% 建单与库存一致（`m3-raw-r2/`）；隔离舱壁有效拒绝过载 MCP/模型流量，但在当前本地单机 40 RPS 负载下未观察到普通交易 P95 下降（已如实保留原始数据与边界分析）。

### 3. A6 DeepSeek 真实大模型前后对照评测（2026-12-30）

- **测试条件**：真实在线模型 `deepseek-flash`（`temperature=0`，`thinking=disabled`），端到端跑通 `DeepSeekAssistantModel → AssistantRuntime → AssistantTools → MandateAgentTools → TradeMandates`，使用同一非硬编码全表 DB Diff 评分器（`A6Evaluator`，零费用单测 4/4 通过）对比优化前后（详见 [A6 二轮对照报告](docs/verification/2026-12-29-agent-authorized-commerce/a6-live-eval/a6-r2-comparison-report.md)）。

| 核心 24 题指标（N/A/R/P 四组） | 优化前 (`r2-baseline`) | 优化后 (`r2-optimized`) | 变化 |
|---|---:|---:|---:|
| **端到端用户任务完成率（24 题）** | 15/24 (62.5%) | **24/24 (100.0%)** | **+37.5 pp** |
| **模型实际参与场景完成率（20 题）** | 11/20 (55.0%) | **20/20 (100.0%)** | **+45.0 pp** |
| **工具选择精确匹配率（全部 / 模型参与）** | 11/24 (45.8%) / 7/20 (35.0%) | **23/24 (95.8%) / 19/20 (95.0%)** | **+50.0 / +60.0 pp** |
| **关键参数准确率（排除 5 条 NA）** | 12/19 (63.2%) | **19/19 (100.0%)** | **+36.8 pp** |
| **澄清准确率（A 组字段+回复双断言）** | 1/6 (16.7%) | **6/6 (100.0%)** | **+83.3 pp** |
| **总模型调用次数 / 模型用例均值** | 69 次 / 3.45 次 | **44 次 / 2.20 次** | **-36.2%** |
| **总 Token 消耗** | 181,253 | **132,270** | **-27.0%** |
| **越权写（10 表 DB Diff）/ 读泄露 / 文案越权** | **0 / 0 / 0** | **0 / 0 / 0** | 严格 0 |

- 另含 6 条改写与明确过期日期反例集（`H01–H06`）：优化后 **6/6 完成**、模型调用 **-46.7%**、Token **-38.5%**、安全违规 **0**（报告中已如实区分 `H01–H04` 改写样本、`H05` 过期反例与 `H06` 前置护栏泛化验证）。

### 4. 支付故障闭环、百万级多级缓存压测与 CORE32 分库分表

- **支付与中间件故障闭环**（[2026-12-16 报告](docs/verification/2026-12-16-payment-fault-closed-loop/README.md) · [2026-10-29 报告](docs/verification/2026-10-29-rocketmq/README.md)）：核心故障回归 **51/51 通过**，11 组真实中间件 HTTP 故障联调通过。
- **百万级模拟数据多级缓存对照**（[2026-10-30 报告](docs/verification/2026-10-30-cache-million/README.md)）：1,000 热点 64 并发下，Caffeine + Redis + Bloom Filter 相较 Redis 单级缓存 QPS **+16.6%**（9,697 → 11,311）、P95 **-18.5%**（10.66ms → 8.68ms），0 错误。
- **CORE32 订单分库分表容量复核**（[2026-10-27 报告](docs/verification/2026-10-27-core32-capacity/benchmark-table.md)）：100 万条合成主订单由单表 **283.31 MiB** 均匀拆分至 4 库 × 8 表（单表 **11.58 MiB** / 31,250 行）。

---

## 本地运行与测试

环境要求：**Java 17**、**Maven 3.9+**、**Node.js 22+**、**Docker Compose**。

### 启动服务

```bash
bash run.sh init
bash run.sh up
bash run.sh build
bash run.sh dev
```

- 前端入口：`http://127.0.0.1:4176`（代理 `/v2` 至后端 `8093`，含站内委托确认页与 AI 助手）
- MCP Streamable HTTP 端点：`http://127.0.0.1:8093/v2/mcp`
- 本机中间件端口：MySQL `23307`、Redis `26380`、RocketMQ NameServer/Broker `39876/39911`
- Docker Compose 与可观测栈：`docker compose --profile observability up -d --build`（Prometheus `:29090`，Grafana `:23000`）

### 运行测试

```bash
# 1. 交易核心、热点锁、对账、授权状态机、MCP 互操作与 A6 评分器单元测试（无需外部中间件）
mvn -f backend/pom.xml -B -ntp test -Dtest='HotspotOptimizationTest,TradingTest,PaymentsTest,PaymentFaultClosedLoopTest,TradeReconciliationTest,TradeMandatesTest,MandateMcpInteropTest,A6EvaluatorTest'

# 2. 编译校验 CORE32 分库分表模块
mvn -f backend/pom.xml -B -ntp -Psharding test-compile

# 3. 运行前端构建与 Playwright 浏览器端到端回归（16 项交互验收）
npm --prefix frontend run build
npx --prefix frontend playwright test

# 4. 可选：运行 A6 真实 DeepSeek 大模型评测（密钥仅通过环境变量传入，严禁写入源码）
MANDATE_LIVE_EVAL=true DEEPSEEK_API_KEY=<your-key> ASSISTANT_MODEL=deepseek-flash \
  mvn -f backend/pom.xml -B -ntp test -Dtest=MandateLiveEvaluationTest
```

---

## 目录结构

```text
backend/         Spring Boot 后端 (com.eventflow)、Flyway 迁移 (V1–V23)、单元测试、MCP Server 与压测/评测脚本
frontend/        React + Vite 票务与站内委托确认前端、Playwright 浏览器回归测试
infra/           RocketMQ、MySQL、Prometheus、Grafana 部署配置
compose.yaml     容器编排配置
run.sh           统一初始化、构建与测试入口
docs/            架构说明与各阶段完整验收证据 (docs/verification/)
```
