# M0 · 单库交易独立对账验收报告

- **日期**：2026-12-28（第三轮收尾修复：关闭 Codex 三次评审 [m0-review-round3.md](m0-review-round3.md) 中的 D1、D2；前两轮 R1–R5、C1–C6 均已通过并保留）
- **分支 / 基线**：`feat/m0-trade-reconciliation`（基于 `9c6d0de`，未推送远端）
- **环境**：Windows、Java 17（`F:\Java17\JDK 17`）、Maven 3.9.9（离线 `-o -s .local\audit22\maven-settings.xml`）、独立本机 MySQL 8.0.31（`35307`，UTC）、Redis 3.2.100（`38380` DB13）、RocketMQ 5.3.2（`41876/41911`）
- **范围**：仅单库 `LEGACY` 交易对账与 `V22__trade_reconciliation.sql` 迁移（模拟支付渠道，无真实资金；未改动 `V1–V21`，未启动 M1 / V23 / Agent / MCP）

---

## 1. 本轮收尾修复（D1–D2）修复前后对照

修复前先在 [TradeReconciliationTest.java](../../../backend/src/test/java/com/eventflow/TradeReconciliationTest.java) 新增 2 条失败回归用例（各覆盖“先对账再执行”与“先执行再对账”两种顺序及正常对照），实测 **2 / 2 准确复现失败（2 Failures）**；修复后 **109 / 109（单元）+ 41 / 41（实机集成）= 150 / 150 全部通过**（原 148 项全部保留 + 新增 2 项）。

| 编号 | 问题描述与回归测试 | 修复位置 | 修复前实测 | 修复后实测（订单 / 支付单 / 回执 / 退款任务 / 模拟账本） |
| --- | --- | --- | --- | --- |
| **D1** | 订单 990 分、支付单 991 分时，新流水 991 分回调仍确认订单（`d1PaymentAmountConflictRejectsCallbackInEitherOrder`） | [Payments.java](../../../backend/src/main/java/com/eventflow/Payments.java)（`received()` 首次处理新流水时在原事务校验 `amount == orderPrice && paymentAmount == orderPrice`，不符抛 `409 PAYMENT_AMOUNT_MISMATCH`；同流水重放仍幂等返回） | `received()` 未抛异常，订单变 `CONFIRMED`、支付单变 `PAID`、写 `APPLIED` 回执（测试报 `Expected com.eventflow.Problem to be thrown`） | 先对账再回调、先回调再对账均抛 `409 PAYMENT_AMOUNT_MISMATCH`；订单 `PENDING_CONFIRM`、支付单 `OPEN`、回执 `0`、退款任务 `0`、模拟账本 `0`、对账记 `PAYMENT_AMOUNT_MISMATCH=MANUAL`；正常 990 分回调与重复重放仍仅产生 1 条 `APPLIED` 且 `CONFIRMED/PAID` |
| **D2** | 支付单 `user_id` 被改为 222/333 与订单/请求用户 2/3 不一致时，对账仍标 `WAITING` 且 `refunds()` 执行退款（`d2PaymentOwnerMismatchBlocksRefundInEitherOrderAndConvergesAfterRepair`） | [Payments.java](../../../backend/src/main/java/com/eventflow/Payments.java)（`verifyRefundBinding()` 与 `providerRefund()` 均校验 `payment.user_id == order.user_id && request.user_id == order.user_id`，不符抛 `409 REFUND_OWNER_MISMATCH`）；[TradeChecks.java](../../../backend/src/main/java/com/eventflow/TradeChecks.java)（`REFUND_PENDING` 分支结合 `ownerMatches`，归属矛盾时记 `REFUND_TASK_MISMATCH=MANUAL` 而非 `WAITING`） | 对账仍产出 `REFUND_PENDING_d2_owner_bad_001=WAITING`（`expected: <0> but was: <1>`）；`providerRefund()` 直调未拒绝 | 两种顺序均无 `WAITING`、报 `PAYMENT_USER_MISMATCH=MANUAL` 与 `REFUND_TASK_MISMATCH=MANUAL`；`refunds()` 与直调 `providerRefund()` 均拒绝；`ux_sandbox_refund=0`、`done_at=NULL`、回执保持 `REFUND_PENDING`；修复 `user_id=2` 后两次 `refunds()` 仅产生 1 笔 `ux_sandbox_refund`、`done_at` 非空、回执与支付单均 `REFUNDED` |

> **说明**：首次补丁时因缩进差异仅命中 `verifyRefundBinding()`，未命中 `providerRefund()`，被新增测试中的 `assertThrows(Problem.class, () -> payments.providerRefund(...))` 及时捕获（108/109）；随后补齐 `providerRefund()` 并完成复测。

---

## 2. 本轮测试与验证总览（区分原 148 项与新增 2 项）

| 验证项 | 命令 / 入口 | 原有用例 | 新增用例 | 合计通过 / 总数 | 失败 / 错误 / 跳过 |
| --- | --- | ---: | ---: | ---: | --- |
| H2 单元与回归（13 个测试类） | `mvn -o -s .local\audit22\maven-settings.xml test -Dtest=...` | 107 | 2（D1、D2） | **109 / 109** | 0 / 0 / 0 |
| 可复现 MySQL 迁移与活库对账 | `verify-m0-migration.ps1 -WithIntegration`（`M0MigrationVerificationTest`） | 1 | 0 | **1 / 1** | 0 / 0 / 0 |
| 真实中间件 `MiddlewareTest` | 同上（独立库 `m0_verify_it_9e2e45e0`） | 32 | 0 | **32 / 32** | 0 / 0 / 0 |
| 真实中间件 `ReliabilityIntegrationTest` | 同上（独立库 `m0_verify_it_9e2e45e0`） | 8 | 0 | **8 / 8** | 0 / 0 / 0 |
| **自动化测试总计** | — | **148** | **2** | **150 / 150** | **0 / 0 / 0** |

### 2.1 H2 单元与回归明细（109 / 109）

```powershell
$env:JAVA_HOME = 'F:\Java17\JDK 17'
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8'
mvn -o -s .local\audit22\maven-settings.xml -f backend/pom.xml -B -ntp test `
  -Dtest='TradeReconciliationTest,HotspotOptimizationTest,WaitlistsTest,PaymentsTest,PaymentFaultClosedLoopTest,TradingTest,DeliveryErrorTest,DeliveryWindowTest,AuthTest,ReservationsPagingTest,ShopCacheTest,ShopBloomTest,CacheCircuitTest'
```

- **注记（诚实记录抖动）**：补齐 `providerRefund()` 后首次重跑时，`TradeReconciliationTest` **33/33** 已全部通过，未改动的 `DeliveryWindowTest.pipelineIsBoundedAndAcknowledgesEveryCompletedSend` 出现一次时序竞态抖动（`maximum` 测得 `3` 而非 `2`，`complete()` 唤醒工作线程与 `whenComplete` 递减的竞态）；紧接着原样重跑全套 13 个测试类即 **109 / 109 全部通过**（`BUILD SUCCESS`，51.930s）。未改动 `Delivery` 或 `DeliveryWindowTest`。

| 测试类 | 用例数 | 耗时 | 结果 |
| --- | ---: | ---: | --- |
| `TradeReconciliationTest` | 33（首轮 17 + R1–R5 9 + C1–C5 5 + D1–D2 2） | 18.90s | 全部通过 |
| `TradingTest` | 20 | 4.782s | 全部通过 |
| `PaymentsTest` | 15 | 3.866s | 全部通过 |
| `PaymentFaultClosedLoopTest` | 8 | 1.604s | 全部通过 |
| `HotspotOptimizationTest` | 5 | 3.803s | 全部通过 |
| `DeliveryErrorTest` | 5 | 6.109s | 全部通过 |
| `AuthTest` | 5 | 0.648s | 全部通过 |
| `ShopCacheTest` | 5 | 0.230s | 全部通过 |
| `DeliveryWindowTest` | 3 | 0.123s | 全部通过 |
| `ReservationsPagingTest` | 3 | 0.302s | 全部通过 |
| `WaitlistsTest` | 3 | 0.015s | 全部通过 |
| `CacheCircuitTest` | 2 | 0.108s | 全部通过 |
| `ShopBloomTest` | 2 | 0.058s | 全部通过 |

### 2.2 真实 MySQL 8.0.31 + Redis + RocketMQ 5.3.2 回归（41 / 41）

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File backend/scripts/verify-m0-migration.ps1 -WithIntegration
```

- `runId = 9e2e45e0`，新建并自动清理 `m0_empty_v22_9e2e45e0`、`m0_v21_to_v22_9e2e45e0`、`m0_verify_it_9e2e45e0`；
- `M0MigrationVerificationTest`：**1/1**（17.31s），`V1–V21` 校验和一致，`V22_CHECKSUM=87914795`；
- `MiddlewareTest`：**32/32**（68.38s）；
- `ReliabilityIntegrationTest`：**8/8**（7.606s）；
- 结束后已核实 PID 并关闭自有 `broker`（52064）、`namesrv`（46264）、`redis`（32728）、`mysql`（54448）。

### 2.3 未执行与保留记录

- 本轮仅修改 `Payments.java`、`TradeChecks.java` 及 `TradeReconciliationTest.java`，未重新运行分片 Profile 编译（上一轮 C1–C6 修复后 `-Psharding test-compile` 已通过）及 C6 脚本演练（脚本未改）；未运行 `LocalLife*` / `Assistant*` 等非 M0 测试套、HTTP 网络端到端或新吞吐压测；三轮评审记录 [m0-review.md](m0-review.md)、[m0-review-round2.md](m0-review-round2.md)、[m0-review-round3.md](m0-review-round3.md) 及专项复核 [m0-d1-d2-review.md](m0-d1-d2-review.md) 均原样保留。

---

## 3. 专项复核遗留修正（M0 最终提交前关闭）

根据 [m0-d1-d2-review.md](m0-d1-d2-review.md) 指出的唯一剩余差异（仅修改 `ux_order.user_id=999`，请求与支付单用户均为 `1` 时对账未提示归属冲突）：

- **先复现失败（RED）**：在 [TradeReconciliationTest.java](../../../backend/src/test/java/com/eventflow/TradeReconciliationTest.java) 新增 `d2OrderOwnerMismatchAloneIsReportedManualAndBlocksWaitingAndConvergesAfterRepair`，修复前报 `EmptyResultDataAccessException`（未产生 `PAYMENT_USER_MISMATCH`）。
- **最小修复**：[TradeChecks.java](../../../backend/src/main/java/com/eventflow/TradeChecks.java#L247) 中 `ownerMatches` 改为三方比对 `Objects.equals(paymentUser, user) && Objects.equals(orderUser, user)`，并在明细中输出 `request=..., order=..., payment=...`；冲突时同时阻断 `WAITING` 归类与缺失退款任务补建。
- **复测结果（GREEN）**：`TradeReconciliationTest`（**34/34**，含新增 1 项）、`PaymentsTest`（**15/15**）、`PaymentFaultClosedLoopTest`（**8/8**），合计 **57/57** 通过（0 失败、0 错误、0 跳过）；本项改动为纯 `TradeChecks` 分类补充，未改动迁移、支付或中间件代码，未重复执行实机中间件测试。
