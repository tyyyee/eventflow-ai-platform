# M3 验收报告：混合流量隔离对照、委托竞争公平性与真实进程崩溃恢复

- **日期**：2026-12-29
- **分支**：`feat/m2-agent-mcp`（基于 M2 二次评审通过 + R5 关闭提交 `ee6261a`）
- **方案依据**：`docs/verification/2026-12-29-agent-authorized-commerce/m3-experiment-plan.md` 与 `m3-plan-review.md`
- **数据完整性声明**：全部实验在隔离的本地真实 MySQL 8.0.31 + Redis 3.2.100 + RocketMQ 5.3.2 环境下执行，**保留全部 9 轮原始数据，未删除任何轮次、未修改交易核心语义、未篡改指标**。对未达建议目标的指标（C2 vs C0 受理 P95）如实标注并定位原因。

---

## 1. 实验环境与可复现命令

- **硬件与运行时**：Windows 本机、Java 17（`F:\Java17\JDK 17`）、Spring Boot 3.3.5、Maven 3.9.9 离线模式
- **隔离中间件**：独立临时 MySQL 8.0.31（端口 `35407`，完整 Flyway `V1–V23`）、独立 Redis 3.2.100（端口 `38480`，DB `14`）、独立 RocketMQ 5.3.2（NameServer `41976` / Broker `42011`，堆 `512m`）
- **固定服务上限**：Tomcat `max-threads=48` / `max-connections=128`；Hikari `maximum-pool-size=12` / `connection-timeout=2000ms`
- **一键复现命令**：
  ```powershell
  # 阶段 1（B1–B8 实库）+ 阶段 2（B5 真实 JVM halt(137) 重启 + B7 3 轮混排公平性）
  powershell -NoProfile -ExecutionPolicy Bypass -File backend/scripts/run-m3.ps1 -SkipMixedBench

  # 阶段 3（MCP 拒绝校准 + 正式均衡 9 轮 C0/C1/C2 混合流量对照）
  powershell -NoProfile -ExecutionPolicy Bypass -File backend/scripts/run-m3.ps1 -SkipM1 -SkipCrashFairness
  ```
- **原始证据目录**：`docs/verification/2026-12-29-agent-authorized-commerce/m3-raw/`

---

## 2. 实验一：混合流量隔离对照实验（C0 / C1 / C2，runId=`d7689dd8`）

### 2.1 冻结参数与预实验校准

- **普通交易（固定到达率）**：`40 req/s` × `30s` = 计划 `1,200` 笔，来自 `1,200` 名不同合格用户，竞争同一热点活动（容量 `5,000`，避免售罄快速拒绝失真），在途上限 `16`，预热使用独立活动与用户，不提前结束。
- **C1 / C2 相同干扰回放（固定种子 `20261229L`）**：
  - **MCP 工具流**：`60 req/s` × `30s` = `1,800` 次（在途上限 `32`），`preview_checkout` 与 `query_payment_refund` 各 50%，经由官方 `McpClient.sync` 访问 `/v2/mcp`（协议 `2025-06-18`）。
  - **模拟慢模型流（Synthetic Slow Model Stub，非真实外部大模型）**：`8 req/s` × `30s` = `240` 次（在途上限 `16`），真实经过 `AssistantRuntime` → `AgentIsolationGuard(Lane.MODEL_INFERENCE)`（70% 800ms 慢成功、15% 1800ms 极慢成功、10% 真实截止超时、5% 主动报错）。
- **预实验 MCP 拒绝计数校准**（`m3-raw/calibration-check.json`）：主动触发 4 次调用（限流 2 次/分）→ `okCount=2`、`rateLimited429Count=2`、`otherCount=0`、`verified=true`（互斥归类准确，无重复计数）。
- **均衡 9 轮执行顺序**：`C0, C1, C2` → `C1, C2, C0` → `C2, C0, C1`（每组 3 轮，覆盖全部位置）。

### 2.2 逐轮原始数据（完整 9 轮，来源：`m3-raw/mixed-traffic-rounds.csv`）

| 轮次 | 模式 | 受理/计划 | 建单 | 支付 | 成功受理 P50/P95/P99 (ms) | 受理 RPS | 建单 RPS | 调度迟到 P95 (ms) | MCP 成功/429/503/未发 | 模型慢成功/429/503/超时/报错 | 排空耗时 (ms) | 排空残留 | 一致性 |
|---:|---|---:|---:|---:|---|---:|---:|---:|---|---|---:|---:|---|
| 1 | C0 | 1200/1200 | 1200 | 0 | 94 / 465 / 707 | 39.94 | 23.91 | 244 | 0 / 0 / 0 / 0 | 0 / 0 / 0 / 0 / 0 | 20148 | 0 | ✅ true |
| 2 | C1 | 1200/1200 | 1200 | 0 | 92 / 559 / 1006 | 38.40 | 27.06 | 752 | 1799 / 0 / 0 / 1 | 205 / 0 / 0 / 25 / 10 | 13097 | 0 | ✅ true |
| 3 | C2 | 1200/1200 | 1200 | 0 | 21 / 175 / 270 | 38.27 | 38.01 | 43 | 1749 / 51 / 0 / 0 | 96 / 0 / 128 / 10 / 6 | 211 | 0 | ✅ true |
| 4 | C1 | 1200/1200 | 1200 | 0 | 27 / 126 / 229 | 38.37 | 33.13 | 37 | 1800 / 0 / 0 / 0 | 205 / 0 / 0 / 25 / 10 | 4948 | 0 | ✅ true |
| 5 | C2 | 1200/1200 | 1200 | 0 | 24 / 199 / 373 | 39.07 | 36.29 | 36 | 960 / 840 / 0 / 0 | 97 / 11 / 117 / 10 / 5 | 2358 | 0 | ✅ true |
| 6 | C0 | 1200/1200 | 1200 | 0 | 26 / 120 / 259 | 39.85 | 30.41 | 43 | 0 / 0 / 0 / 0 | 0 / 0 / 0 / 0 / 0 | 9349 | 0 | ✅ true |
| 7 | C2 | 1200/1200 | 1200 | 0 | 21 / 90 / 229 | 39.08 | 39.08 | 29 | 960 / 840 / 0 / 0 | 97 / 11 / 119 / 10 / 3 | 1 | 0 | ✅ true |
| 8 | C0 | 1200/1200 | 1200 | 0 | 18 / 50 / 114 | 39.96 | 39.39 | 24 | 0 / 0 / 0 / 0 | 0 / 0 / 0 / 0 / 0 | 433 | 0 | ✅ true |
| 9 | C1 | 1200/1200 | 1200 | 0 | 21 / 93 / 156 | 38.39 | 37.61 | 34 | 1800 / 0 / 0 / 0 | 205 / 0 / 0 / 25 / 10 | 654 | 0 | ✅ true |

> 注：全部 9 轮普通交易 `err5xx=0`、`rej429=0`、`rej503=0`、`clientTimeout=0`、`unsent=0`、`fullSuccessRate=1.0000`；未支付普通订单 `confirmedPaid=0`，与 `ordered=1200` 严格区分。

### 2.3 三组中位数对照与诚实判定

| 指标（3 轮中位数） | C0（基线） | C1（混合无隔离） | C2（混合开启隔离） | C2 vs C0 | C2 vs C1 |
|---|---:|---:|---:|---|---|
| 普通交易成功受理数 | 1200 | 1200 | 1200 | 0% | 0% |
| 普通交易成功受理 P50 (ms) | 26 | 27 | **21** | -19.2% | -22.2% |
| 普通交易成功受理 P95 (ms) | **120** | **126** | **175** | **+45.8%（未达 ≤10% 目标）** | +38.9% |
| 普通交易成功受理 P99 (ms) | 259 | 229 | 270 | +4.2% | +17.9% |
| 普通交易受理交付吞吐 (req/s) | 39.94 | 38.39 | **39.07** | **-2.18%（达标 ≤5%）** | +1.77% |
| 异步建单排空耗时中位数 (ms) | 9349 | 4948 | **211** | 显著缩短 | 显著缩短 |
| Hikari 获取连接均值中位数 (ms) | 0.03 | 0.06 | 0.21 | +0.18ms | +0.15ms |
| MCP 成功 / 429 限流 / 503 并发 | — | 1800 / 0 / 0 | 960 / **840** / 0 | — | 限流拦截 46.7% |
| 模拟慢模型成功 / 429 / 503 并发 | — | 205 / 0 / 0 | 97 / **11** / **119** | — | 并发+限流拦截 54.2% |
| 全表库存与逐请求终态一致性 | 3/3 ✅ | 3/3 ✅ | 3/3 ✅ | 100% 通过 | 100% 通过 |

**诚实结论与原因定位**：
1. **吞吐、一致性与隔离拦截均达标**：C2 相对 C0 受理吞吐仅下降 **2.18%**（≤ 5%），9/9 轮全部 1,200 笔普通请求 100% 受理并完成异步建单，排空残留为 0，库存公式与无孤儿扣款 100% 通过；C2 的 `AgentIsolationGuard` 在负载冲击下准确拦截了 46.7% 的高频 MCP 查询（`840/1800` `AGENT_RATE_LIMITED`）与 54.2% 的慢模型推理（`119` `AGENT_CONCURRENCY_LIMITED` + `11` `AGENT_RATE_LIMITED`），并显著缩短了异步建单排空耗时（`211ms vs 4948ms`）。
2. **C2 相对 C0 受理 P95 未达 ≤ 10% 目标（+45.8%），且本次负载下 C1 未显著拖垮 C0**：
   - 从逐轮数据可见，单 JVM 内连续重建 Spring Context 导致前 2 轮存在明显冷热漂移（R1 C0 `P95=465ms`、R2 C1 `P95=559ms`），而进入稳态后（R7 C2 `90ms`、R8 C0 `50ms`、R9 C1 `93ms`）延迟显著下降。
   - 同时，从 `Hikari` 获取连接耗时（C0 `0.03ms` vs C1 `0.06ms`）可见，在 `40 req/s` 普通流量与 `60 req/s` 只读 MCP 查询下，MySQL 12 连接池尚未进入重度排队饱和区，因此**本次负载下 C1 对普通交易的 P95 干扰有限，未观察到显著的 P95 隔离收益**；如实保留全部 9 轮原值与定位，不人为重跑挑数。

---

## 3. 实验二与实验三：B 组实库竞争、公平性、故障注入与真实进程重启

### 3.1 B1–B8 实库复测（`M1AcceptanceVerificationTest`，真实 MySQL 8.0.31 + Redis，`stage1-b-group.log`）

| 编号 | 实测结果 | 关键实测数值 |
|---|---|---|
| **B1** | ✅ 通过 | 空库→V23（23 迁移）、V22→V23 校验和一致，CORE32 下委托入口禁用 |
| **B2** | ✅ 通过 | 100 线程屏障竞争单授权 + 重复投递：执行尝试=1、有效订单=1、`CHARGED`=1、`APPLIED`=1、`used_count`=1、余票=99 |
| **B4** | ✅ 通过 | `revoke_first=100`（0 新扣款）+ `charge_first=100`（全部收敛，0 撤销后新扣款） |
| **B5（8 阶段）** | ✅ 通过 | 8 个崩溃边界（`afterClaim`、`afterReserve`、`afterAccept`、`afterOrder`、`afterPayment`、`afterChargeLost`、`afterReceipt`、`afterRefundCommit`）全部按原 `execution_id` 收敛 |
| **B6** | ✅ 通过 | `UNKNOWN` 耗尽→`REVIEW`、渠道金额不符→`REVIEW`，锁住原授权不开新尝试 |
| **B7（1000 抢 100，单轮观察）** | ✅ 通过 | `mandates=1000`, `released=100`, `consumed=100`, `active=900`, `waiting=900`, `expired=0`, `rounds=6`, `elapsed_ms=5269.83`（仅单轮观察） |
| **B8（真实 V22 vs V23 对照）** | ✅ 通过 | `v22_sql=11`, `v23_sql=11`（普通订单消费 0 次访问授权表）；`v22_tps=212.38` vs `v23_tps=264.11`；`v22_p95_ms=112.92` vs `v23_p95_ms=70.27`；`v22_lock_hold_ms=734.92` vs `v23_lock_hold_ms=590.88`；历史失败/在途/已关单三类请求全部符合预期 |

### 3.2 B5 真实隔离进程崩溃与重启恢复（`m3-raw/b5-real-process-crash.json`）

- **崩溃进程（PID1）**：独立子 JVM `M3ProcessCrashWorker`（`pid=43068`）执行委托候补 → 建单 → 支付创建 → 提交 `ux_sandbox_charge`（`outcome=CHARGED`）后，在写入 `ux_payment_receipt` 前调用 `Runtime.getRuntime().halt(137)` 真实杀停（`exitCode=137`）。
- **崩溃后 / 恢复前数据库快照**：`authorizationId=910af8a7-3a66-45ff-8514-cd290f76d03f`、`executionId=13003cdd-a16e-4210-92bf-d92df188d492`、`channelId=agt_c_13003cdda16e421092bfd92df188d492`、`authState=EXECUTING`、`execState=PAYING`、`sandboxChargeRows=1`、`paymentReceiptRows=0`。
- **重启恢复进程（PID2）**：启动全新独立子 JVM（`pid=36452`, `exitCode=0`）执行 `TradeMandates.sweepExpiriesAndRecover()`。
- **恢复后数据库快照**：沿用同一 `executionId` 与 `channelId` 补收回执，最终收敛为 `authState=CONSUMED`、`usedCount=1`、`execState=APPLIED`、`orderState=CONFIRMED`、`paymentState=PAID`、`sandboxChargeRows=1`（0 重复扣款）、`paymentReceiptRows=1`、`activityAvailable=0`。

### 3.3 B7 混排公平性与队首故障隔离（3 轮，`m3-raw/b7-fairness.json`）

- 每轮构造 41 名候选（位置 0：超预算委托 350 元 < 票价 399 元；位置 1–40：20 名普通候补与 20 名合格委托交替入队）争抢 10 张释放票。
- **3/3 轮实测结果**：每轮队首超预算者均被跳过（`overBudgetHeadSkipped=true`），实际推进用户与理论前 10 名合格候选完全一致（`[80001..80010]`，5 普通 + 5 委托），`unjustifiedBypassCount=0`，剩余 31 人保持 `WAITING`，`ordersCreated=10`，`availableAfter=0`。

---

## 4. 真实模型评测 A6（继续单列为待验收项）

- 当前离线环境未配置 `DEEPSEEK_API_KEY`，设计第 199 行 A6 的 **真实模型 24 条中文用例（正常/歧义/拒绝/重放各 6 条）** 继续保留为**待验收项**。
- 本次 M3 混合压测中的慢模型负载为 **本地模拟慢模型（Synthetic Slow Model Stub）**，M2 中的 24 条中文用例为 **确定性 Stub 回归（`DemoAssistantModel`）**，两者均不计入真实模型正确率。

---

## 5. 归档证据清单

- 实验方案：`docs/verification/2026-12-29-agent-authorized-commerce/m3-experiment-plan.md`
- 执行脚本：`backend/scripts/run-m3.ps1`
- 压测与故障源码：`backend/src/test/java/com/eventflow/M3MixedTrafficBenchmarkTest.java`、`M3ContentionAndCrashRecoveryTest.java`、`M3ProcessCrashWorker.java`
- 原始数据与日志（`docs/verification/2026-12-29-agent-authorized-commerce/m3-raw/`）：
  - `calibration-check.json`、`mixed-traffic-rounds.csv`、`mixed-traffic-summary.json`、`round-1-C0.json`..`round-9-C1.json`
  - `b5-real-process-crash.json`、`b7-fairness.json`
  - `stage1-b-group.log`、`stage2-crash-fairness.log`、`stage3-mixed-bench.log`
