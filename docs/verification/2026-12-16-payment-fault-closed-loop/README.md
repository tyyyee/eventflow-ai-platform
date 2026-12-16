# 模拟支付与 Outbox 故障闭环验收记录

完成时间：2026-12-16（本地 Java 17 + Maven 3.9.16，H2 MySQL 兼容模式确定性故障注入验证）。

本轮针对 `SANDBOX_PAYMENTS` 模拟支付、RocketMQ 延迟关单与 MySQL 事务发件箱（Outbox）补齐了端到端故障闭环测试类 [PaymentFaultClosedLoopTest.java](../../../backend/src/test/java/com/hmdp/upgrade/PaymentFaultClosedLoopTest.java)，并与既有交易、支付与消息测试联合回归。

## 执行命令与汇总结果

```powershell
$env:JAVA_HOME='F:\Java17\JDK 17'
mvn -f backend/pom.xml -B -ntp test -Dtest='PaymentFaultClosedLoopTest,PaymentsTest,DeliveryErrorTest,DeliveryWindowTest,TradingTest'
```

| 测试类 | 运行数 | 失败 | 错误 | 跳过 | 耗时 |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `PaymentFaultClosedLoopTest` | 8 | 0 | 0 | 0 | 0.676 s |
| `PaymentsTest` | 15 | 0 | 0 | 0 | 0.494 s |
| `DeliveryErrorTest` | 5 | 0 | 0 | 0 | 4.846 s |
| `DeliveryWindowTest` | 3 | 0 | 0 | 0 | 0.137 s |
| `TradingTest` | 20 | 0 | 0 | 0 | 1.058 s |
| **合计** | **51** | **0** | **0** | **0** | **18.650 s（含编译）** |

## 故障闭环覆盖明细（`PaymentFaultClosedLoopTest`）

| 序号 | 用例名称 | 注入故障 / 并发场景 | 核验断言 |
| :--- | :--- | :--- | :--- |
| 1 | `concurrentPaymentCreationReturnsSingleDurablePayment` | 8 线程同 `requestId` 并发创建支付单 | 全部返回同一 `paymentId`，`ux_payment=1`，库存精确扣 1，不变量为 0 |
| 2 | `concurrentDuplicateCallbackAppliesOnceWithZeroRefunds` | 10 线程同 `channelId` 并发重复回调 | 全部返回 `APPLIED`，`ux_payment_receipt=1`，`ux_refund=0`，订单终态 `CONFIRMED` |
| 3 | `concurrentDistinctChannelChargesApplyOneAndRefundExtra` | 2 线程不同 `channelId` 并发扣同一支付单 | 恰好 1 笔 `APPLIED`、1 笔 `REFUND_PENDING`；退款后 `ux_sandbox_refund=1`，支付单保持 `PAID`、订单保持 `CONFIRMED` |
| 4 | `delayedCallbackBeforeDeadlineSurvivesEarlyAndLateCloseMessages` | 关单消息提前到达 + 支付回调延迟到达 + 到期后关单重投及兜底扫描 | 早到关单抛异常拒关；付款成功后，迟到关单与 `reconcile()` 均不覆盖 `CONFIRMED`，0 库存回补、0 退款 |
| 5 | `latePaymentAfterCloseTriggersAutoRefundWithRetryAndCrashIdempotency` | 延迟关单后 10 线程并发迟到付款 + 退款渠道首次超时退避 + 渠道退款落账后本地崩溃重启 | 订单保持 `EXPIRED` 不复活；`ux_refund=1`；退避 `attempts=1`；重启重放后 `ux_sandbox_refund=1`（不重复退）、支付单 `REFUNDED`、库存精确恢复 1 次 |
| 6 | `channelIdCannotBeReusedAcrossDifferentPayments` | 同一 `channelId` 误投至不同用户的另一支付单 | 拦截返回 `409 PAYMENT_RECEIPT_CONFLICT`，不污染第二张订单 |
| 7 | `outboxCrashBeforeMarkAndConsumerCrashBeforeAckStillCreateExactlyOneOrder` | Outbox 首轮遇 Broker 故障退避 → 二轮发 MQ 后标记 `sent_at` 前崩溃（`send-before-mark`）→ 重启重发产生重复消息 → 消费落库后 ACK 前崩溃（`commit-before-ack`） | 经 3 次重复/重投消费后，`ux_order=1`、`ux_close_task=1`、库存精确扣 1、状态 `SUCCEEDED`、不变量为 0 |
| 8 | `endToEndOutboxCrashThenDelayedCloseCrashThenLatePaymentRefund` | Outbox 崩溃重发建单 → 关单任务 `close-send-before-mark` 崩溃重发 → 关单后迟到付款自动退款全链路串联 | 零重复建单、零重复库存回补、零重复退款，最终库存完全守恒 |

## 验证边界说明

- 本轮用例使用 H2 MySQL 模式与确定性内存 Broker 精确控制崩溃窗口与并发竞态，适合快速回归与代码级排障演示。
- 真实 MySQL 8.0 + Redis + Apache RocketMQ 5.3.2 进程强杀恢复验证见 [2026-10-29 RocketMQ 验收记录](../2026-10-29-rocketmq/README.md)。
- 模拟支付仅记录于 `ux_payment` / `ux_payment_receipt` / `ux_refund` / `ux_sandbox_refund` 账本，不接入真实第三方收单与真实资金。
