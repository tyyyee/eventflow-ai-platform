# M1 · 确定性授权候补交易系统验收报告（V23）

- **日期**：2026-12-28
- **分支 / 基线**：`feat/m1-agent-authorized-commerce`（基于 M0 已提交基线 `404c481`，未推送远端）
- **环境**：Windows、Java 17（`F:\Java17\JDK 17`）、Maven 3.9.9（离线 `-o -s .local\audit22\maven-settings.xml`）、独立本机 MySQL 8.0.31（`35307`，UTC）、Redis 3.2.100（`38380` DB13）、RocketMQ 5.3.2（`41876/41911`）
- **范围与开关**：仅单库 `LEGACY` 模式确定性交易，默认关闭（`upgrade.mandates.enabled=false`、`drain-enabled=false`）；**未接入大模型、MCP、Agent 工具**，未修改 `V1–V22`（`V22` 校验和保持 `87914795`），未改动 `CORE32` 交易路径；模拟支付账本 `ux_sandbox_charge` 不涉及真实资金。
- **工程说明**：[M1-授权候补交易说明.md](../../engineering/M1-授权候补交易说明.md)（含双状态机流转图、事务边界、无环锁序 DAG 与崩溃恢复机制）。

---

## 1. 完整变更清单（相对 M0 提交 `404c481`）

### 新增文件（7 项）

| 文件 | 作用 |
| --- | --- |
| [V23__agent_authorized_commerce.sql](../../../backend/src/main/resources/db/migration/V23__agent_authorized_commerce.sql) | 新增 `ux_trade_authorization`（含存储生成列 `open_slot` 与唯一占位约束）、`ux_auth_execution`（独立唯一键与配对租约约束）、`ux_sandbox_charge`（追加写模拟扣款账本），以及 `ux_request.mandate_max_amount_cents`、`ux_waitlist.authorization_id`（Flyway `V23_CHECKSUM=-914070039`） |
| [MandateLedger.java](../../../backend/src/main/java/com/eventflow/MandateLedger.java) | 追加写模拟扣款账本封装、`recordChargeInTx` 与受控故障注入钩子（支持模拟丢响应、拒付、不可查与金额冲突） |
| [TradeMandates.java](../../../backend/src/main/java/com/eventflow/TradeMandates.java) | 授权草稿/确认/撤销/详情服务、`/v2/account/purchase-mandates` 控制器（`TradeMandateApi`）、并发抢占、双状态机推进、租约接管（`fence + 1`）与独立恢复扫描 |
| [TradeMandatesTest.java](../../../backend/src/test/java/com/eventflow/TradeMandatesTest.java) | H2 单元与并发竞态测试（11 项，覆盖 B1 Bean 隔离、草稿幂等、历史三态、Auth/CSRF/版本/防绕过、B2–B8 关键分支、无库存撤销/过期与停用排空） |
| [M1AcceptanceVerificationTest.java](../../../backend/src/test/java/com/eventflow/M1AcceptanceVerificationTest.java) | 真实 MySQL 8.0.31 + Redis 3.2.100 验收套（`M1_VERIFY=true` 门控，覆盖 B1、B2、B4、B5 全 8 边界、B6、B7 千份委托与混排、B8 V22 vs V23 对照） |
| [verify-m1.ps1](../../../backend/scripts/verify-m1.ps1) | 复用 M0 C6 安全防护模式（端口/配置匹配、随机 `runId` 隔离库、PID + 命令行归属校验）的一键实机验收脚本 |
| [M1-授权候补交易说明.md](../../engineering/M1-授权候补交易说明.md) | M1 数据契约、双状态机图、事务边界、锁序 DAG 与恢复机制说明 |

### 修改文件（6 项，+277 / -47 行）

| 文件 | 变更摘要 |
| --- | --- |
| [Trading.java](../../../backend/src/main/java/com/eventflow/Trading.java) | 新增保留前缀常量与大小写不敏感拦截；`processLocked` 复用已锁定的 `ux_request` 行读取 `request_key` 和预算快照（**普通订单零新增 SQL、不锁授权表**），前缀/快照失配拒单转核查、超价扣库存前拒单释放；新增 `acceptReservedMandate` 与 `transitionExternal` |
| [Waitlists.java](../../../backend/src/main/java/com/eventflow/Waitlists.java) | 全部普通候补更新（30s `PROMOTING` 重置、批量到期、取消、重入、回调回退、普通领取）限定 `authorization_id IS NULL`；`promoteSharedBatch` 改为无锁 FIFO 候选读 + 按序单条锁定重验；`promote()` 30s 重置与批量到期改为兼容 MySQL 8 与 H2 的标准 SQL |
| [Payments.java](../../../backend/src/main/java/com/eventflow/Payments.java) | 外部 `create()` / `received()` 拦截委托请求（`403 MANDATE_MANAGED_PAYMENT`）及保留渠道前缀 `agt_c_`（`400 RESERVED_PREFIX`）；新增包级 `createForMandate()` 与 `receivedFromMandateLedger()` |
| [Api.java](../../../backend/src/main/java/com/eventflow/Api.java) | `submit()` 拒绝外部传入 `agt_r_`/`agt_c_`/`agt_w_` 前缀（`400 RESERVED_PREFIX`）；`change()` 路由至 `trading.transitionExternal()` 拦截委托订单的人工确认/取消 |
| [application.yml](../../../backend/src/main/resources/application.yml) | 新增 `upgrade.mandates.{enabled,drain-enabled,batch,lease-seconds,max-unknown-checks}` 配置（默认关闭） |
| [WaitlistsTest.java](../../../backend/src/test/java/com/eventflow/WaitlistsTest.java) | 同步 `terminal()` 断言以校验新增的 `AND authorization_id IS NULL` 隔离条件（保留原行为语义） |

---

## 2. 测试与编译总览（区分原有与新增）

| 验证项 | 执行命令 / 入口 | 原有用例 | 新增用例 | 合计通过 / 总数 | 失败 / 错误 / 跳过 |
| --- | --- | ---: | ---: | ---: | --- |
| H2 单元与回归（14 个测试类） | `mvn -o -s .local\audit22\maven-settings.xml -f backend/pom.xml -B -ntp test -Dtest=...` | 110 | 11（`TradeMandatesTest`） | **121 / 121** | 0 / 0 / 0 |
| 实机 MySQL + Redis M1 验收（B1–B8） | `verify-m1.ps1 -WithIntegration`（`runId=d40df789`） | 0 | 1（`M1AcceptanceVerificationTest`） | **1 / 1** | 0 / 0 / 0 |
| 真实中间件 `MiddlewareTest` | 同上（独立库 `m1_verify_it_d40df789`） | 32 | 0 | **32 / 32** | 0 / 0 / 0 |
| 真实中间件 `ReliabilityIntegrationTest` | 同上（独立库 `m1_verify_it_d40df789`） | 8 | 0 | **8 / 8** | 0 / 0 / 0 |
| 分片 Profile 编译兼容 | `mvn -o -s .local\audit22\maven-settings.xml -f backend/pom.xml -B -ntp -Psharding test-compile` | — | — | **BUILD SUCCESS**（107 主源码 + 56 测试源码，01:15 min） | 0 / 0 / 0 |
| **自动化测试总计** | — | **150** | **12** | **162 / 162** | **0 / 0 / 0** |

> 注：原有 110 项 H2 用例 = M0 提交基线 `404c481` 中的 109 项 + M0 最终补齐的 1 项 `d2OrderOwnerMismatchAloneIsReportedManualAndBlocksWaitingAndConvergesAfterRepair`（`TradeReconciliationTest` 共 34 项）。

### 2.1 H2 单元与回归明细（121 / 121，耗时 24.314s）

```powershell
$env:JAVA_HOME = 'F:\Java17\JDK 17'
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8'
mvn -o -s .local\audit22\maven-settings.xml -f backend/pom.xml -B -ntp test `
  -Dtest='TradeMandatesTest,TradeReconciliationTest,HotspotOptimizationTest,WaitlistsTest,PaymentsTest,PaymentFaultClosedLoopTest,TradingTest,DeliveryErrorTest,DeliveryWindowTest,AuthTest,ReservationsPagingTest,ShopCacheTest,ShopBloomTest,CacheCircuitTest'
```

| 测试类 | 用例数 | 耗时 | 结果 |
| --- | ---: | ---: | --- |
| `TradeReconciliationTest` | 34 | 8.363s | 全部通过 |
| `TradingTest` | 20 | 0.656s | 全部通过 |
| `PaymentsTest` | 15 | 0.455s | 全部通过 |
| `TradeMandatesTest`（新增） | 11 | 3.320s | 全部通过 |
| `PaymentFaultClosedLoopTest` | 8 | 0.395s | 全部通过 |
| `HotspotOptimizationTest` | 5 | 1.018s | 全部通过 |
| `DeliveryErrorTest` | 5 | 2.550s | 全部通过 |
| `AuthTest` | 5 | 0.144s | 全部通过 |
| `ShopCacheTest` | 5 | 0.076s | 全部通过 |
| `DeliveryWindowTest` | 3 | 0.059s | 全部通过 |
| `ReservationsPagingTest` | 3 | 0.074s | 全部通过 |
| `WaitlistsTest` | 3 | 0.006s | 全部通过 |
| `CacheCircuitTest` | 2 | 0.007s | 全部通过 |
| `ShopBloomTest` | 2 | 0.019s | 全部通过 |

### 2.2 真实中间件验收与集成回归明细（41 / 41，`runId=d40df789`，耗时 04:39）

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File backend/scripts/verify-m1.ps1 -WithIntegration
```

- 隔离数据库：`m1_empty_v23_d40df789`、`m1_v22_snap_d40df789`、`m1_v22_to_v23_d40df789`、`m1_verify_it_d40df789`（结束后全部自动清理）；
- 进程归属清理：退出前已核实 PID 并关闭自有 `broker`（29740）、`namesrv`（59068）、`redis`（33316）、`mysql`（2488）；
- `M1AcceptanceVerificationTest`：**1/1**（191.2s）；`MiddlewareTest`：**32/32**（24.46s）；`ReliabilityIntegrationTest`：**8/8**（4.742s）。

---

## 3. B1–B8 验收实验结果明细

| 编号 | 验证环境与测试入口 | 关键输入 / 故障点 | 实测结果 | 结论 |
| --- | --- | --- | --- | --- |
| **B1** | 真实 MySQL 8.0.31（`M1AcceptanceVerificationTest`）+ Spring Runner（`TradeMandatesTest`） | 空库 `V1..V23`、`V22` 快照升级 `V23`、保留前缀存量排查、FK 检查、`upgrade.core32.enabled=true` | `V1–V22` 校验和完全一致（`V22=87914795`、`V23=-914070039`）；`ux_request -> ux_activity` FK 为 `0`、`ux_trade_authorization -> ux_activity` FK 为 `0`；`CORE32` 下不注册 `tradeMandates`/`tradeMandateApi` Bean；默认开关关闭返回 `404 MANDATES_DISABLED` | ✅ 通过 |
| **B2** | 真实 MySQL + Redis（`M1AcceptanceVerificationTest`）& H2（`TradeMandatesTest`） | 售罄后确认 1 份委托，正常关单释放 100 张并同步 Redis，`CyclicBarrier(100)` 并发抢占 + 重复投递 outbox 与回执 | `claim=1`、`ux_auth_execution=1`、`ux_order=1`、`CHARGED=1`、`APPLIED=1`、`used_count=1`、剩余库存 `99`、库存守恒通过 | ✅ 通过 |
| **B3** | H2（`TradeMandatesTest`） | 领取后涨价超预算（`OVER_BUDGET`）、手动买走最后一张票（`CONFLICT`）、Redis 超时（保持 `CLAIMED`）、旧执行器租约过期后 `fence=2` 接管拦截 `fence=1`、前缀与快照失配（`MANDATE_SNAPSHOT_MISMATCH`） | 无交易且释放完成后回队保持原 `created_at` 且 `used_count=0`；手动订单保持 `PENDING_CONFIRM` 且 `ux_payment=0`；旧执行器零写入；快照失配转 `REVIEW` | ✅ 通过 |
| **B4** | 真实 MySQL + Redis（`M1AcceptanceVerificationTest`）& H2（`TradeMandatesTest`） | `CountDownLatch` 屏障分别构造“撤销先提交”与“扣款先提交”竞态，**各 100 次**（共 200 次） | 撤销先提交 `100/100`：`CHARGED=0`、全收口 `REVOKED`、库存恢复；扣款先提交 `100/100`：`CHARGED=1`、全收口 `CONSUMED (CHARGED_BEFORE_REVOKE)` 且保留 `cancelRequested=true` | ✅ 通过 |
| **B5** | 真实 MySQL + Redis（`M1AcceptanceVerificationTest`）& H2（`TradeMandatesTest`） | 8 个中断边界：`afterClaim`、`afterReserve`、`afterAccept`、`afterOrder`、`afterPayment`、`afterChargeLost`、`afterReceipt`、`afterRefundCommit` | 8/8 全部按**同一 `execution_id`** 恢复；扣款丢响应期间展示 `paymentState=VERIFYING` / `支付结果核实中`，恢复后仅 1 条 `CHARGED` 与 1 条 `APPLIED`；迟到关单退款仅 1 条 `ux_sandbox_refund`，最终 `REFUNDED` 且库存守恒 | ✅ 通过 |
| **B6** | 真实 MySQL + Redis（`M1AcceptanceVerificationTest`）& H2（`TradeMandatesTest`） | `UNKNOWN` 期间撤销、连续 10 次 `ChargeUnreadableException`、`REVIEW` 占位阻断新建、账本金额不符（14999/17999 vs 15000/18000） | `UNKNOWN` 与 `REVIEW` 均锁住原授权不开新尝试；10 次不可查后转 `REVIEW` 且阻断同人同场新建（`MANDATE_EXISTS`）；金额不符转 `REVIEW (CHANNEL_LEDGER_MISMATCH)` | ✅ 通过 |
| **B7** | 真实 MySQL + Redis（`M1AcceptanceVerificationTest`）& H2（`TradeMandatesTest`） | 售罄后创建并确认 **1,000 份不同用户委托**，通过正常关单恰好释放 **100 张**；另设普通+超价委托+合格委托混排小样本 | `consumed=100`、`charges=100`、`active=900`、`waiting=900`、`expired=0`、`available=0`、库存守恒通过；批大小 `20`，共 `6` 轮（第 6 轮空退），`promoted=100`，耗时 `17,477.03 ms`；混排中超价队首被跳过（`WAITING`），后续普通候补与合格委托均 `PROMOTED` | ✅ 通过 |
| **B8** | 真实 MySQL + Redis（`M1AcceptanceVerificationTest`）& H2（`TradeMandatesTest`） | 同库先测 V22 再升级 V23（各 40 单对称预热 + 120 单 16 并发消费），并测历史失败/在途/已关单三类委托申请 | 普通消费 SQL 数严格一致（**V22=11、V23=11**，对 `ux_trade_authorization`/`ux_auth_execution`/`ux_sandbox_charge` 访问均为 **0**）；历史三态分别放行、返回 `REQUEST_IN_FLIGHT`、拒绝 `ALREADY_PURCHASED`；详见下表 | ✅ 通过 |

### 3.1 B8 实机性能对照原值（真实 MySQL 8.0.31 + HikariCP 池化 + 对称预热）

> 诚实说明：以下为单轮 120 单（16 并发）对照采样，两轮分别记录于修正 B7 种子前（`runId=26e62c1c`）与最终全绿运行（`runId=d40df789`），用于验证 V23 未对普通消费链路引入额外 SQL 或显著锁回归，**不作为高吞吐压测或“V23 比 V22 更快”的结论**（本机单轮波动属正常噪声）。

| 采样轮次 | 普通消费 SQL 数（V22 / V23） | 吞吐 TPS（V22 / V23） | 消费 P95 ms（V22 / V23） | 累计锁等待查询 ms（V22 / V23） | 累计活动行锁持有 ms（V22 / V23） |
| --- | --- | ---: | ---: | ---: | ---: |
| `runId=26e62c1c` | **11 / 11**（新增 0） | 74.62 / 75.00 | 278.59 / 275.53 | 21,114.31 / 21,646.84 | 2,011.08 / 1,987.42 |
| `runId=d40df789`（最终全绿） | **11 / 11**（新增 0） | 53.23 / 63.35 | 395.71 / 365.75 | 28,482.41 / 25,402.02 | 2,807.41 / 2,402.98 |

### 3.2 补充分支与防绕过实测结果（`TradeMandatesTest`）

- **鉴权 / CSRF / 版本**：未登录 401、跨用户读 404、缺 `X-CSRF-Token` 403、旧版本号 `409 VERSION_CONFLICT`、重复确认幂等返回 `ACTIVE` 且不重复入队。
- **绕过拦截**：`Api.purchase` 拒绝 `agt_r_`/`AGT_R_`/`agt_c_`/`agt_w_`（`400 RESERVED_PREFIX`）；`Api.change` 拒绝委托订单人工确认/取消（`403 MANDATE_MANAGED_ORDER`）；`Payments.create`/`received` 拒绝委托请求与 `agt_c_`/`AGT_C_` 前缀；`Waitlists.cancel`/`join` 隔离委托行。
- **无库存退出与停用排空**：库存为 0 时主动撤销和自然到期均正常退出 `ux_waitlist`（`CANCELLED`/`EXPIRED`）；关闭 `enabled=false` 并开启 `drain-enabled=true` 后，新草稿被拒（`404 MANDATES_DISABLED`），已建单的存量委托不再新增扣款而是安全关单收敛至 `CLOSED`。
- **普通候补 30s 重置隔离**：人为将委托行 `updated_at` 置为 60 秒前并运行 `Waitlists.promote()`，委托行状态保持 `PROMOTED` 未被重置。

---

## 4. 未验证项与已知限制（如实披露）

1. **未单独运行 `verify-m1.ps1` 的 C6 风格脚本演练**（端口占用拒启、中途异常退出）：脚本直接沿用已通过 C6 三项演练的 `verify-m0-migration.ps1` 进程归属与随机库模式，但本次未对 `verify-m1.ps1` 单独注入端口占用故障。
2. **B5 为进程内确定性故障注入，未做真实 `Runtime.halt(91)` 子进程强杀**：8 个崩溃边界通过 `TradeMandates.FaultInjector` / `MandateLedger.FaultInjector` 在提交前后精准抛异常并由新所有者递增 `fence` 接管恢复验证；`TradeReconciliationTest` 中的真实子进程强杀回归仍保持通过。
3. **B3 的部分分支（限流释放、Redis 超时、旧执行器暂停、前缀与快照失配）仅在 H2 `TradeMandatesTest` 中验证**，未在 `M1AcceptanceVerificationTest` 中重复编写实机 MySQL 版本。
4. **未执行非 M1 测试套与 HTTP 网络端到端**：`LocalLife*`、`Assistant*` 测试类及完整 Tomcat 实网 HTTP 压测未在本轮运行；`B8` 仅为单机 120 单 16 并发对照，正式多轮混合隔离压测（C0/C1/C2）按计划留待 M3。
5. **H2 DDL 适配注记**：`TradeMandatesTest` 在 H2 2.2.224 加载 `V23` 时测试夹具剥离了 MySQL 存储生成列关键字 `STORED`；实机 MySQL 8.0.31 通过 Flyway 执行的是**未改动原文件** `V23__agent_authorized_commerce.sql`。
6. **核心设计取舍（供 Codex 评审重点核查）**：
   - 扣款决定点事务内同步落账 `ux_sandbox_charge`（持有 `ux_trade_authorization` 锁），确保单库模拟环境下撤销与扣款严格可线性化、无竞态空窗；`notifyCommitted` 在事务提交后触发以复现丢响应。
   - `REVIEW` 状态的运维人工复核恢复入口未在本期暴露外部 HTTP 接口，仅保留数据库审计字段与占位保护（避免误操作绕过核查）。

---

## 5. 首轮评审返修记录（M1-R1、M1-R2）

依据 Codex 首轮独立评审报告 [m1-review.md](m1-review.md)（基线 `364b09b`），采用先补失败回归（RED）、再做最小修复、最后复测（GREEN）的流程关闭全部 2 项高优先级问题；未改动 `V1–V23` 迁移、未扩大单库范围、未启动 M2。

### 5.1 修复前后对照（RED → GREEN）

| 编号 | 问题描述与新增回归用例 | 修复位置 | 修复前实测（RED） | 修复后实测（GREEN） |
| --- | --- | --- | --- | --- |
| **M1-R1** | 扣款决定点在等 `ux_activity`/`ux_payment` 行锁前读取 `now()`，锁等待期间授权/订单/租约失效仍继续扣款（`TradeMandatesTest.m1R1ExpiryOrLeaseTimeoutDuringLockWaitBlocksCharge`） | [TradeMandates.java](../../../backend/src/main/java/com/eventflow/TradeMandates.java)（获取 `ux_activity` 与 `ux_payment` 行锁后再重读 `afterLocks = now()`，复核 `lease_until`、`auth.expires_at`、`order.confirm_until`）；[MandateLedger.java](../../../backend/src/main/java/com/eventflow/MandateLedger.java)（首次扣款改为 5 表联查条件 `INSERT ... SELECT`，以数据库 `CURRENT_TIMESTAMP(3)` 兜底有效期与绑定；已扣款重放仍按原流水收敛） | 另连锁住 `ux_payment` 行等待超过 `expires_at` 后仍写入 1 笔 `CHARGED`（`M1-R1(a): expected: <0> but was: <1>`） | 分别锁 `ux_payment`/`ux_activity` 使授权、订单或租约在等待中过期均写入 **0 笔扣款**（旧租约持有者直接退出，保持 `PAYING`）；期限内短暂等锁正常成交（`CONSUMED`）；已扣款丢响应后授权过期仍按原账本收敛至 `CONSUMED` |
| **M1-R2** | 恢复入口与扣款/回执事务未核对 `payment.request_id == exec.request_id` 及 `request` 绑定，错绑同用户同金额手动支付单时错误确认手动单（`TradeMandatesTest.m1R2MismatchedPaymentBindingBlocksChargeAndRecoveryWithoutTouchingManualOrder`） | [TradeMandates.java](../../../backend/src/main/java/com/eventflow/TradeMandates.java)（`stepPayingOrUnknown` 恢复入口、扣款决定点事务与 `reconcileCharged` 全面核对 `ux_request`/`ux_order`/`ux_payment`/`exec` 的用户、场次、`request_id`、`request_key`、`order_id`、`amount_cents`，冲突即转 `REVIEW`）；[Payments.java](../../../backend/src/main/java/com/eventflow/Payments.java)（`receivedFromMandateLedger` 强制传入 `expectedRequestId` 与 `expectedActivityId`，在事务内锁后、确认订单与写回执前强校验，不符抛 `409 PAYMENT_REQUEST_MISMATCH` / `PAYMENT_ACTIVITY_MISMATCH`） | 空账本错绑手动支付单时直接写入 1 笔 `CHARGED` 并确认场次 2 手动单（`M1-R2(A): expected: <0> but was: <1>`） | 空账本错绑：`0` 扣款、`0` 回执、手动单保持 `PENDING_CONFIRM`/`OPEN`、授权转 `REVIEW`；已有 `CHARGED` 错绑恢复：保留原账本不重扣、`0` 新回执、手动单保持 `PENDING_CONFIRM`/`OPEN`、转 `REVIEW`；直调回执接口亦被 `409` 拦下；正确绑定丢响应对照正常恢复 `CONSUMED` |

### 5.2 本轮复测结果

- **修复前 RED 复现**：`TradeMandatesTest#m1R1...+m1R2...` → **2 / 2 Failures**（精确复现两项问题）。
- **H2 单元与回归（14 个测试类）**：**123 / 123 通过**（原有 121 + 新增 2 项，0 失败、0 错误、0 跳过，耗时 `30.219s`），其中 `TradeMandatesTest` **13 / 13**。
- **实机 MySQL 8.0.31 + Redis 3.2.100 复验（`verify-m1.ps1`，`runId=19564f35`）**：`M1AcceptanceVerificationTest` **1 / 1 通过**（47.47s），验证新增 5 表条件 `INSERT ... SELECT` 与 6 参数回执绑定在真实 MySQL 8.0.31 下完全生效：
  - `V23_CHECKSUM=-914070039`
  - `B8_METRICS v22_sql=11 v23_sql=11 v22_tps=263.23 v23_tps=269.13 v22_p95_ms=76.94 v23_p95_ms=71.56 v22_lock_query_ms=6230.70 v23_lock_query_ms=6190.07 v22_lock_hold_ms=615.30 v23_lock_hold_ms=582.49`
  - `B4_DONE revoke_first=100 charge_first=100`、`B5_DONE boundaries=8`、`B6_DONE unknown_exhausted=REVIEW mismatch=REVIEW`
  - `B7_METRICS mandates=1000 released=100 consumed=100 active=900 waiting=900 expired=0 rounds=6 promoted=100 elapsed_ms=4222.31`、`B7_MIXED_DONE over_budget_skipped=1 ordinary_promoted=1 mandate_promoted=1`
- **本轮未重跑项（如实记录）**：本次仅修改 `MandateLedger.java`、`Payments.java`、`TradeMandates.java` 与测试文件，未重跑 `MiddlewareTest` / `ReliabilityIntegrationTest`（RocketMQ）及 `-Psharding test-compile`（均已于基线 `364b09b` 全绿通过，本次未改动相关代码）。
