# M3 实验设计方案（已落实 Codex 评审修订口径）

- **日期**：2026-12-29
- **基线版本**：`feat/m2-agent-mcp`（R5 已关闭，M3 方案评审 `m3-plan-review.md` 有条件通过）
- **设计依据**：`docs/design/agent-authorized-commerce.md` 第 6 节 + `m3-plan-review.md` 全部修订条款
- **原则约束**：不扩展业务功能，不修改已验收的交易核心语义；禁止选择性删减失败轮次或篡改原始数据。

---

## 1. 实验环境与固定基线配置

- **运行模式**：单库 LEGACY 模式（`upgrade.core32.enabled=false`），`upgrade.mandates.enabled=true`、`upgrade.mcp.enabled=true`、`upgrade.sandbox-payments=true`。
- **中间件**：本机独立隔离实例 MySQL 8.0.31（端口 `35307`）、Redis 3.2.100（端口 `38380`，DB `14`）、RocketMQ 5.3.2（NameServer `41876` / Broker `41911`）。
- **固定资源上限**：Tomcat `max-threads=48`、`max-connections=128`；Hikari `maximum-pool-size=12`、`connection-timeout=2000ms`。
- **每轮完全隔离**：每轮创建独立 MySQL 数据库（完整 Flyway `V1–V23`）、清空隔离 Redis DB、分配独立 RocketMQ Topic 与消费组（`m3-orders-{runId}-r{i}` / `m3-grp-{runId}-r{i}` / `m3-close-{runId}-r{i}`）；停止发压后等待在途完成并限时排空（上限 25s），单列任何排空残留，再执行全量逐请求终态对账。

---

## 2. 实验一：混合流量隔离对照实验（C0 / C1 / C2，固定到达率 + 均衡 9 轮）

### 2.1 固定到达率与均衡顺序

- **普通交易（固定到达率）**：`40 req/s` × `30s` = 计划 **`1,200`** 次请求，来自 **`1,200` 名不同合格用户**，竞争同一热点活动（容量 `5,000`，避免售罄快速拒绝失真），每人限购一单；在途并发上限 `16`；预热使用独立活动与独立用户；不提前结束。
- **统计完整性**：分别记录 `planned`、`sent`、`unsent`、`scheduleLateCount`、`scheduleLateP95Ms`、`clientTimeout`；明确区分 **成功受理（ACCEPTED）**、**异步建单（ORDERED）**、**确认支付（PAID，普通未支付单为 0）**，仅对**成功受理**请求计算 `P50/P95/P99`，另报全量成功比例 `accepted / planned`。
- **C1 / C2 相同干扰序列回放**：预生成固定随机种子（`20261229L`）的带时间戳干扰序列，在每轮 C1 与 C2 中完全一致回放：
  - **MCP 工具流**：固定 `60 req/s` × `30s` = `1,800` 次（在途上限 `32`），`preview_checkout` 与 `query_payment_refund` 各 50%，覆盖 8 个有效用户 × 2 个客户端、有效活动与有效委托目标；通过真实 HTTP Streamable MCP（`/v2/mcp`）执行。
  - **模拟慢模型流**：固定 `8 req/s` × `30s` = `240` 次（在途上限 `16`），真实经过 `AssistantRuntime` → `AgentIsolationGuard(Lane.MODEL_INFERENCE)` → `SyntheticSlowAssistantModel`；分布为 70% 慢成功（800ms）、15% 极慢成功（1800ms，记为慢成功而非超时）、10% 真实截止超时（`ASSISTANT_BUDGET_EXCEEDED`）、5% 主动模型报错（`MODEL_UPSTREAM_ERROR`）。
- **轮次顺序**：预实验校准并核对 MCP 拒绝计数后冻结参数，正式执行均衡 9 轮：**`C0, C1, C2` → `C1, C2, C0` → `C2, C0, C1`**（`012 / 120 / 201`）。

### 2.2 互斥结果口径（禁止重复归类）

- **MCP 请求互斥桶**：解析 HTTP 状态码、JSON-RPC 错误及 `CallToolResult.isError` 内部 JSON `status`/`error`，互斥归类为：`ok`、`rateLimited429`（`AGENT_RATE_LIMITED`）、`concurrencyLimited503`（`AGENT_CONCURRENCY_LIMITED`）、`toolBusinessError`、`protocolOrHttpError`、`clientTimeout`、`unsent`（总和严格等于 `planned`）。
- **慢模型请求互斥桶**：`slowSuccess`、`rateLimited429`、`concurrencyLimited503`、`deadlineTimeout`、`activeModelError`、`unsent`（总和严格等于 `planned`）。

### 2.3 验收判据

- **C2 vs C0**：普通交易成功受理 `P95` 增幅 ≤ 10%，成功受理交付吞吐下降 ≤ 5%，每轮全量逐请求终态与库存/Redis 对账 100% 通过。
- **C2 vs C1**：如实报告普通交易改善值及 Agent 成功量、限流率、并发拒绝代价；若无明显收益亦保留原始结果。

---

## 3. 实验二与实验三：B 组实库竞争、公平性、故障注入与真实进程重启

- **B1 / B2 / B4 / B5（8 阶段）/ B6 / B7（1000 抢 100 单轮观察）/ B8（真实 V22 vs V23 基线对照）**：通过 `M1AcceptanceVerificationTest` 在本轮同一真实 MySQL + Redis 环境下完整复跑并归档原始输出；B7 1000 抢 100 明确限定为单轮观察，B8 明确报告 V22 vs V23 SQL 次数、吞吐、P95、持锁时间及三类历史请求核验。
- **B7 混排公平性专项（3 轮）**：`M3ContentionAndCrashRecoveryTest` 构造 20 普通候补 + 20 委托混排（含队首超预算故障样本）争抢 10 张释放票，保存完整排队顺序、资格变化、领取顺序、跳过原因、无理由越位数（要求为 `0`）与剩余队列。
- **B5 真实隔离进程崩溃重启**：`M3ContentionAndCrashRecoveryTest` 启动独立子 JVM 进程 `M3ProcessCrashWorker`（PID1），在模拟扣款账本 `ux_sandbox_charge` 提交 `CHARGED` 后、回执 `ux_payment_receipt` 落库前调用 `Runtime.getRuntime().halt(137)` 真实杀停；随后启动第二个独立子 JVM 进程（PID2）执行恢复，留存前后 PID、原 `execution_id`、`channel_id`、崩溃前后数据库快照及收敛后 `CONSUMED`/`APPLIED`/`CHARGED=1` 证据。

---

## 4. 真实模型评测 A6（继续单列为待验收项）

- 当前离线环境无 `DEEPSEEK_API_KEY`，A6 真实模型 24 条中文用例继续单列为**待验收项**；Stub 回归（24/24）与混合压测中的模拟慢模型负载均独立统计，绝不混入真实模型指标。
