# 高并发抢票链路瓶颈优化与前后对照验收

完成时间：2026-12-21（Java 17 + Maven 3.9.16，H2 MySQL 兼容模式确定性并发压测与一致性验证）。

本轮围绕**“已使用 Redis Lua + RocketMQ 异步建单，为何抢票链路仍存在高并发瓶颈”**展开源码级排查，定位并修复了 4 处真实瓶颈，在同机同环境完成优化前基线与优化后对照实测。

## 一、定位到的 4 个真实源码瓶颈与优化方案

1. **限流顺序倒置导致拒绝流量反打 MySQL（[Api.java](../../../backend/src/main/java/com/hmdp/upgrade/Api.java)）**
   - **优化前**：先执行 `productionReservations.reserve()` 预扣 Redis 库存，再执行 `gate.enter()` 限流/准入；每笔触发 `429 RATE_LIMITED` 或 `503 ADMISSION_BUSY` 的请求都不得不调用 `releaseNow() -> adjudicateReservation()`，反过来打开 MySQL 事务、争抢 `ux_activity FOR UPDATE` 并向 `ux_request` 与 `ux_reservation_action` 各写入 1 行。
   - **优化后**：先执行入参校验与 `gate.enter()` 准入限流，再执行 `reserve()` 预扣库存；超限流量直接快速失败，不触碰 Redis 库存与 MySQL；同时保留 `ADMISSION_UNAVAILABLE` 异常时的原幂等键结果重查能力。
2. **准入层同步 `COUNT(*)` 积压检查（[Admission.java](../../../backend/src/main/java/com/hmdp/upgrade/Admission.java)）**
   - **优化前**：每笔抢票请求同步执行 `SELECT COUNT(*), MIN(created_at) FROM ux_request WHERE state='ACCEPTED'`，有积压时再补一次 `SELECT CURRENT_TIMESTAMP(3)`。
   - **优化后**：合并为单条 SQL（带 `CURRENT_TIMESTAMP(3) AS now_ts`），由 `@Scheduled(fixedDelay = 250ms)` 与单飞双检锁维护内存快照；数据库短暂抖动时在 5 秒窗口内沿用旧快照，超时则 fail-closed 返回 `503 ADMISSION_UNAVAILABLE`。
3. **异步受理与建单消费互相争抢 `ux_activity FOR UPDATE` 热点行锁（[Trading.java](../../../backend/src/main/java/com/hmdp/upgrade/Trading.java)、[Reservations.java](../../../backend/src/main/java/com/hmdp/upgrade/Reservations.java)）**
   - **优化前**：异步受理 `acceptTransaction(synchronous=false)` 与孤儿裁决 `adjudicateReservation` 均对 `ux_activity` 加排他锁 `FOR UPDATE`，导致上游写 Outbox 与下游 `Trading.process()` 扣库存完全串行互斥。
   - **优化后**：引入基于 `ux_reservation_epoch` 的读写锁分离与全局无环加锁顺序（`ux_reservation_epoch -> ux_activity -> ux_request`）：
     - 异步受理与孤儿裁决：对 `ux_reservation_epoch` 加 **MySQL `FOR SHARE` 共享读锁**（H2 回退为 `ux_reservation_epoch FOR UPDATE`，仍与 `ux_activity` 完全解耦），普通快照读校验活动元数据，单请求并发竞争交由 `ux_request` 的 `UNIQUE(user_id, request_key)` + 事务外 `DuplicateKeyException` 重读裁决。
     - 消费建单 `Trading.process()`：独占 `ux_activity FOR UPDATE` 扣库存，与上游受理彻底零锁互斥。
     - Redis 故障恢复 `Reservations.rebuild()`：按 DAG 顺序先锁 `ux_reservation_epoch FOR UPDATE`（排他写锁，自动排空并阻塞并发 `FOR SHARE` 受理），再锁 `ux_activity FOR UPDATE` 完成过期清理与 `epoch` 切换，杜绝老 `epoch` 幽灵请求。
4. **Outbox 投递并发窗口调优（[application.yml](../../../backend/src/main/resources/application.yml)）**
   - 将 `upgrade.relay-window` 从 `1` 调整为 `4`（有界范围 `1..8` 内），在保持内存与在途队列严格有界的前提下提升单轮 Outbox 并发投递能力。

## 二、优化前后对照实测（[HotspotOptimizationTest.java](../../../backend/src/test/java/com/hmdp/upgrade/HotspotOptimizationTest.java)）

| 实测指标 | 优化前基线 | 优化后 | 变化 |
| :--- | ---: | ---: | :--- |
| 200 请求限流场景（20 通过 / 180 拒绝 429）Redis `reserve` 次数 | 200 | **20** | 消除 180 次无效库存预扣 |
| 180 笔被限流请求触发 `releaseNow` 与 MySQL 写入行数 | 180 次 / **360 行** | **0 次 / 0 行** | **100% 消除拒绝流量反打 MySQL** |
| 500 次通过请求的准入层积压 SQL 次数 | 500 | **1** | **热路径 SQL 减少 99.8%** |
| 消费端持 `ux_activity FOR UPDATE`（300ms）期间完成异步受理数（共 40 并发） | 0 / 40 | **40 / 40** | 上下游彻底解除活动行锁互斥 |
| 上述 40 并发异步受理总耗时 | 331 ms | **43 ms** | **耗时降低 87.0%（7.7x）** |
| 上述 40 并发 `ACCEPT_LOCK_QUERY` 累计锁等待耗时 | 2,293.3 ms | **0.0 ms** | 彻底消除异步受理端活动行锁等待 |

## 三、全量回归与一致性验证结果

```powershell
$env:JAVA_HOME='F:\Java17\JDK 17'
mvn -f backend/pom.xml -B -ntp test -Dtest='HotspotOptimizationTest,TradingTest,PaymentsTest,PaymentFaultClosedLoopTest,DeliveryErrorTest,DeliveryWindowTest,WaitlistsTest,ReservationsPagingTest,ShopCacheTest,ShopBloomTest,CacheCircuitTest'
```

- **执行结果**：11 个测试类共 **70/70 项全部通过（0 失败、0 错误、0 跳过，耗时 15.139 s）**。
- **一致性专项覆盖**：
  - `recoveryExclusiveEpochLockFencesConcurrentAsyncAccept`：模拟 `rebuild()` 持有 `ux_reservation_epoch FOR UPDATE` 期间老 `epoch` 异步受理到达，验证受理被栅栏阻塞并在切换后返回 `503 RESERVATION_EPOCH_CHANGED`，0 条幽灵请求漏入。
  - `concurrentAsyncAcceptAdjudicateAndOrderConsumerPreserveZeroViolations`：40 轮高并发同键 `acceptReserved` 与 `adjudicateReservation` 竞态叠加 `Trading.process()` 建单，验证每轮收敛为唯一持久请求，库存与状态不变量全为 0。
  - `sampledBacklogEnforcesLimitsDegradesBrieflyAndFailsClosedWhenDbUnavailable`：验证 `BACKLOG_FULL`、`BACKLOG_TOO_OLD` 与数据库不可用时 fail-closed（`503 ADMISSION_UNAVAILABLE`）。

## 四、验证边界说明

- 本轮前后对照在 H2 MySQL 兼容模式 + 确定性并发夹具下完成，用于精确量化限流放大、SQL 采样削减与行锁解耦效果，不直接等同于多节点生产集群 QPS 极限。
- 生产环境 MySQL 8.0 自动启用 `SELECT epoch FROM ux_reservation_epoch WHERE activity_id=? FOR SHARE` 共享读锁（多并发受理间零互斥）；H2 不支持 `FOR SHARE` 语法时自动降级为 `ux_reservation_epoch FOR UPDATE`（仍与 `ux_activity` 消费锁完全分离并保持与 `rebuild()` 互斥）。
