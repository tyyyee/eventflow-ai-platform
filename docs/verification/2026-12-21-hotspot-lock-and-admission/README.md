# 高并发抢票链路瓶颈优化、真机 MySQL 锁解耦与验收报告

完成时间：2026-12-21（Java 17 + Maven 3.9.16；分别完成 H2 确定性单元测试与**本机独立 MySQL 8.0.31 + Redis + RocketMQ 5.3.2 真机集成验收**）。

本轮围绕**“已使用 Redis Lua + RocketMQ 异步建单，为何抢票链路仍存在高并发瓶颈”**展开源码排查，并结合独立对抗审计发现的 **InnoDB 外键隐式共享锁** 与 **JVM/MySQL 时区差** 两个真机问题完成二次整改与真机复验。

---

## 一、定位并修复的 5 项核心工程问题

1. **限流顺序倒置导致拒绝流量反打 MySQL（[Api.java](../../../backend/src/main/java/com/hmdp/upgrade/Api.java)）**
   - **修复前**：先执行 `productionReservations.reserve()` 预扣 Redis 库存，再执行 `gate.enter()` 限流；被限流拒绝的请求必须触发 `releaseNow() -> adjudicateReservation()` 反打 MySQL 写 `ux_request` 与 `ux_reservation_action`。
   - **修复后**：先执行参数校验与 `gate.enter()` 准入限流，再执行 `reserve()` 预扣；超限流量直接返回 `429`/`503`/`409`，不触碰 Redis 库存与 MySQL。同时新增只读幂等键查询端点 `GET /v2/requests/by-key/{requestKey}?activityId=...`，保障写接口限流期间客户端仍可按原幂等键恢复丢失的响应，且不向 429 洪峰放开数据库写入。
2. **准入层积压采样与时区免疫（[Admission.java](../../../backend/src/main/java/com/hmdp/upgrade/Admission.java)）**
   - **时区修复**：使用数据库侧 `COALESCE(TIMESTAMPDIFF(SECOND, MIN(created_at), CURRENT_TIMESTAMP(3)), 0)` 直接在 MySQL 会话时区（UTC）计算积压秒数，彻底消除 Connector/J `LocalDateTime` 与 JVM 默认 `GMT+08:00` 之间的 8 小时偏差。
   - **并发与降级加固**：`@Scheduled(fixedDelay = 250ms)` + 单飞双检锁缓存内存快照；数据库查询失败时写入 250ms 退避窗口防止同步线程串行雪崩；异常分支在 SQL 返回后重新读取 `nanoTime()` 严格校验 5 秒上限，超时立即 fail-closed 返回 `503 ADMISSION_UNAVAILABLE`。
3. **异步受理与建单消费热点行锁解耦 + 解除 InnoDB 外键隐式共享锁（[Trading.java](../../../backend/src/main/java/com/hmdp/upgrade/Trading.java)、[Reservations.java](../../../backend/src/main/java/com/hmdp/upgrade/Reservations.java)、[V21__decouple_request_activity_fk.sql](../../../backend/src/main/resources/db/migration/V21__decouple_request_activity_fk.sql)）**
   - **第一阶段**：异步受理 `acceptTransaction(synchronous=false)` 与孤儿裁决 `adjudicateReservation` 移除显式 `ux_activity FOR UPDATE`，改为普通快照读活动元数据 + 对 `ux_reservation_epoch` 加 **MySQL 8 `FOR SHARE` 共享读锁**（H2 自动回退为 `ux_reservation_epoch FOR UPDATE`）；运维恢复 `Reservations.rebuild()` 按 `ux_reservation_epoch (X) -> ux_activity (X) -> ux_request (X)` 顺序加锁，排空并栅栏拦截老 `epoch` 受理。
   - **第二阶段（真机 MySQL 8.0 发现的深层根因）**：在真实 MySQL 8.0.31（`foreign_key_checks=1`）下复现发现，`INSERT INTO ux_request` 会因 `FOREIGN KEY (activity_id) REFERENCES ux_activity(id)` 隐式申请父行 `S,REC_NOT_GAP` 锁，仍阻塞在消费端 `ux_activity` 排他锁上。
   - **最终闭环**：通过 Flyway `V21__decouple_request_activity_fk.sql` 解除高并发受理表 `ux_request` 对 `ux_activity` 的物理外键（保留 `ux_order` 与 `ux_reservation_epoch` 的物理外键，并在 `Trading.activityRead()` 与 `Trading.invariants()` 保障应用层引用完整性），同时将 `Trading` 数据库方言检测改为延迟重试并记录告警日志。
4. **Outbox 并发投递窗口调优（[application.yml](../../../backend/src/main/resources/application.yml)）**
   - `upgrade.relay-window` 从 `1` 调整为 `4`（受 `Delivery.validateSettings()` `1..8` 有界限制），显式配置 `backlog-sample-ms: 250`。

---

## 二、真机 MySQL 8.0.31 + Redis + RocketMQ 5.3.2 集成验收（核心证据）

在独立洁净库 `qupiao_verify_clean`（MySQL 8.0.31 端口 `35307`，会话时区 `UTC`；Redis `38380` DB13；RocketMQ 5.3.2 `41876/41911`）从零执行 Flyway **V1 → V21** 迁移并运行全量集成测试：

| 验收项目 | 运行环境与时区 | 实测结果 |
| :--- | :--- | :--- |
| Flyway 全量迁移（V1 → V21） | MySQL 8.0.31，洁净库 | **21/21 成功**；`information_schema` 核验 `ux_request` 外键已解除，`ux_order`、`ux_reservation_epoch` 外键保留 |
| `MiddlewareTest` 全量集成 | JVM `GMT+08:00` + MySQL `UTC` | **32/32 全部通过**（含 `backlogAndAgeProtectDatabaseAdmission`、`redisLuaLimitIsAtomic`） |
| `ReliabilityIntegrationTest` 全量集成 | JVM `GMT+08:00` + MySQL `UTC` | **8/8 全部通过**（含真机 RC & RR 锁解耦测试 + Epoch 恢复栅栏测试） |
| 时区交叉复验 `MiddlewareTest#backlogAndAgeProtectDatabaseAdmission` | JVM `UTC` + MySQL `UTC` | **1/1 通过** |
| **真机 InnoDB 双连接锁解耦证明**（`asyncAcceptCommitsWhileConsumerHoldsActivityExclusiveLockInBothRcAndRr`） | MySQL 8.0.31，分别在 `READ COMMITTED` 与 `REPEATABLE READ` 下执行 | 连接 A 持有 `ux_activity FOR UPDATE` 期间，8 个工作线程并发提交 16 笔异步 `acceptReserved`（`FOR SHARE` 锁 `ux_reservation_epoch` + `INSERT ux_request` + `INSERT ux_outbox`）**全部在连接 A 释放锁前直接提交成功**；随后 16 笔建单完成，剩余库存精确为 `14/30`，`invariants()` 零违背 |

---

## 三、H2 确定性单元测试与边界回归

```powershell
$env:JAVA_HOME='F:\Java17\JDK 17'
mvn -f backend/pom.xml -B -ntp test -Dtest='HotspotOptimizationTest,TradingTest,PaymentsTest,PaymentFaultClosedLoopTest,DeliveryErrorTest,DeliveryWindowTest,WaitlistsTest,ReservationsPagingTest,ShopCacheTest,ShopBloomTest,CacheCircuitTest'
```

- **执行结果**：11 个测试类共 **71/71 项全部通过（0 失败、0 错误、0 跳过）**。
- **`HotspotOptimizationTest`（5 项确定性边界覆盖）**：
  1. **限流前置与丢响应回查**：200 请求（20 通过 / 180 触发 429，Redis 限流桩模拟）下，仅 20 次进入 `reserve()`，0 次触发 `releaseNow()`，0 行 `EXPIRED`/`RELEASE` 误写库；429 期间通过 `GET /v2/requests/by-key/{key}` 成功恢复原 `ACCEPTED` 结果。
  2. **500 次准入采样**：500 次连续 `Admission.enter()` 仅触发 1 次积压 SQL 查询。
  3. **Semaphore 槽位零泄漏**：逐分支断言 `INVALID_REQUEST(400)`、`RATE_LIMITED(429)`、`SOLD_OUT_HINT(409)`、`SOLD_OUT(409)`、`ALREADY_PURCHASED(409)` 与正常 `202` 后 `availablePermits() == 16`。
  4. **严格 5 秒 fail-closed 与 250ms 失败退避**：覆盖 58s 放行 / 61s 拒单、4.9s 快照短故障降级、250ms 退避防串行雪崩、4.9s 快照遇 3s 慢查询（总龄 7.9s > 5s）严格 fail-closed、5.1s 过期立即 fail-closed。
  5. **恢复排他栅栏与双向同键竞态**：模拟 `rebuild()` 持 `ux_reservation_epoch FOR UPDATE` 拦截老 `epoch` 受理返回 `503 RESERVATION_EPOCH_CHANGED`；40 轮 `acceptReserved` 与 `adjudicateReservation` 同键并发收敛后建单，不变量均为 0。

---

## 四、验证边界与适用范围说明

- 本轮真机集成测试验证了 **MySQL 8.0.31 RC/RR 下的真实锁解耦、跨时区积压年龄计算、Epoch 恢复栅栏与 40/40 中间件集成正确性**；尚未执行多节点生产规模的全链路 TPS 对比压测，因此不宣称具体生产建单 TPS 倍数。
- 候补晋升链路（`Waitlists`）为后台定时单任务消费，仍沿用其既有预占逻辑；本轮前置准入优化作用于用户高频 HTTP 抢票入口 `POST /v2/requests`。
