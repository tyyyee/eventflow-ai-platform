package com.hmdp.upgrade;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Closed-loop fault-injection verification for simulated payments (SANDBOX_PAYMENTS),
 * RocketMQ delayed close, automatic late-payment refunds, and transactional Outbox crash recovery.
 */
class PaymentFaultClosedLoopTest {
    private static final String ORDER_TOPIC = "qupiao-orders-v2";
    private static final String CLOSE_TOPIC = "qupiao-close-v2";

    private JdbcTemplate db;
    private Transactions tx;
    private Trading trading;
    private Payments payments;
    private InMemoryBroker broker;
    private Delivery delivery;
    private DelayedClose delayedClose;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setup() {
        var source = new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
            "sa",
            ""
        );
        new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/V1__upgrade.sql"),
            new ClassPathResource("db/migration/V3__reservation_actions.sql"),
            new ClassPathResource("db/migration/V11__payment_and_close_tasks.sql"),
            new ClassPathResource("db/migration/V16__rocketmq_delivery.sql")
        ).execute(source);
        db = new JdbcTemplate(source);
        tx = new Transactions(new DataSourceTransactionManager(source));
        trading = new Trading(db, tx);
        ReflectionTestUtils.setField(trading, "closeTasks", new CloseTasks(db));
        payments = new Payments(db, tx, trading);
        broker = new InMemoryBroker();
        delivery = new Delivery(
            db, tx, trading, broker, json, mock(Admission.class), mock(Reservations.class), ORDER_TOPIC, true
        );
        delayedClose = new DelayedClose(db, trading, broker);
        var now = Instant.now();
        db.update(
            "INSERT INTO ux_activity VALUES(1,100,100,9900,?,?,?)",
            Timestamp.from(now.minusSeconds(60)),
            Timestamp.from(now.plusSeconds(600)),
            Timestamp.from(now.plusSeconds(900))
        );
    }

    private String createOrderSync(long user, String key) {
        return trading.accept(user, key, 1, true).id();
    }

    private String createPayment(long user, String requestId) {
        return (String) payments.create(user, requestId).get("id");
    }

    private void makeOrderOverdue(String requestId) {
        var past = Timestamp.from(Instant.now().minusSeconds(3));
        db.update("UPDATE ux_order SET confirm_until=? WHERE request_id=?", past, requestId);
        db.update("UPDATE ux_close_task SET due_at=?, next_enqueue_at=? WHERE request_id=?", past, past, requestId);
    }

    private int count(String table) {
        return db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private int availableStock() {
        return db.queryForObject("SELECT available FROM ux_activity WHERE id=1", Integer.class);
    }

    private void assertInvariantsClean() {
        var invariants = trading.invariants();
        assertEquals(0L, invariants.get("stockViolations"));
        assertEquals(0L, invariants.get("stateViolations"));
    }

    @Test
    void concurrentPaymentCreationReturnsSingleDurablePayment() throws Exception {
        String requestId = createOrderSync(101, "create_idem_001");
        var pool = Executors.newFixedThreadPool(8);
        try {
            var ready = new CountDownLatch(8);
            var go = new CountDownLatch(1);
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return (String) payments.create(101, requestId).get("id");
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            Set<String> paymentIds = new java.util.HashSet<>();
            for (var future : futures) {
                paymentIds.add(future.get(10, TimeUnit.SECONDS));
            }
            assertEquals(1, paymentIds.size());
            assertEquals(1, count("ux_payment"));
            assertEquals(99, availableStock());
            assertInvariantsClean();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDuplicateCallbackAppliesOnceWithZeroRefunds() throws Exception {
        String requestId = createOrderSync(102, "dup_cb_req_001");
        String paymentId = createPayment(102, requestId);
        var pool = Executors.newFixedThreadPool(10);
        try {
            var ready = new CountDownLatch(10);
            var go = new CountDownLatch(1);
            List<Future<Map<String, Object>>> futures = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return payments.received(102, paymentId, "sandbox_dup_001", 9900);
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            for (var future : futures) {
                assertEquals("APPLIED", future.get(10, TimeUnit.SECONDS).get("outcome"));
            }
            assertEquals("CONFIRMED", trading.order(102, requestId).get("state"));
            assertEquals("PAID", payments.get(102, paymentId).get("state"));
            assertEquals(1, count("ux_payment_receipt"));
            assertEquals(0, count("ux_refund"));
            assertEquals(0, count("ux_sandbox_refund"));
            assertEquals(99, availableStock());
            assertInvariantsClean();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDistinctChannelChargesApplyOneAndRefundExtra() throws Exception {
        String requestId = createOrderSync(103, "dual_ch_req_001");
        String paymentId = createPayment(103, requestId);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var ready = new CountDownLatch(2);
            var go = new CountDownLatch(1);
            var f1 = pool.submit(() -> {
                ready.countDown();
                go.await();
                return (String) payments.received(103, paymentId, "dual_channel_001", 9900).get("outcome");
            });
            var f2 = pool.submit(() -> {
                ready.countDown();
                go.await();
                return (String) payments.received(103, paymentId, "dual_channel_002", 9900).get("outcome");
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            List<String> outcomes = List.of(f1.get(10, TimeUnit.SECONDS), f2.get(10, TimeUnit.SECONDS));
            assertEquals(1, outcomes.stream().filter("APPLIED"::equals).count());
            assertEquals(1, outcomes.stream().filter("REFUND_PENDING"::equals).count());

            payments.refunds();
            assertEquals("PAID", payments.get(103, paymentId).get("state"));
            assertEquals("CONFIRMED", trading.order(103, requestId).get("state"));
            assertEquals(2, count("ux_payment_receipt"));
            assertEquals(1, count("ux_refund"));
            assertEquals(1, count("ux_sandbox_refund"));
            assertEquals(99, availableStock());
            assertInvariantsClean();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void delayedCallbackBeforeDeadlineSurvivesEarlyAndLateCloseMessages() throws Exception {
        String requestId = createOrderSync(104, "delayed_cb_001");
        String paymentId = createPayment(104, requestId);

        delayedClose.enqueue();
        assertEquals(1, broker.messagesFor(CLOSE_TOPIC).size());
        var closeMsg = broker.messagesFor(CLOSE_TOPIC).get(0);

        // Close message arrives early before payment deadline -> rejected for redelivery, order remains open.
        assertThrows(IllegalStateException.class, () -> delayedClose.consume(closeMsg));
        assertEquals("PENDING_CONFIRM", trading.order(104, requestId).get("state"));

        // Delayed payment callback arrives before close completes -> order becomes CONFIRMED.
        var receipt = payments.received(104, paymentId, "delayed_ok_001", 9900);
        assertEquals("APPLIED", receipt.get("outcome"));

        // Even after deadline passes and both MQ close redelivery and DB fallback scan run, paid order stays CONFIRMED.
        makeOrderOverdue(requestId);
        delayedClose.consume(closeMsg);
        delayedClose.reconcile();

        assertEquals("CONFIRMED", trading.order(104, requestId).get("state"));
        assertEquals("PAID", payments.get(104, paymentId).get("state"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_reservation_action WHERE action='RESTORE'", Integer.class));
        assertEquals(0, count("ux_refund"));
        assertEquals(99, availableStock());
        assertInvariantsClean();
    }

    @Test
    void latePaymentAfterCloseTriggersAutoRefundWithRetryAndCrashIdempotency() throws Exception {
        String requestId = createOrderSync(105, "late_pay_req_001");
        String paymentId = createPayment(105, requestId);

        // Step 1: Order expires and delayed close message closes order and restores stock.
        makeOrderOverdue(requestId);
        delayedClose.enqueue();
        assertEquals(1, broker.messagesFor(CLOSE_TOPIC).size());
        delayedClose.consume(broker.messagesFor(CLOSE_TOPIC).get(0));
        assertEquals("EXPIRED", trading.order(105, requestId).get("state"));
        assertEquals(100, availableStock());

        // Step 2: Late payment callback arrives concurrently 10 times with the same channelId after order closed.
        var pool = Executors.newFixedThreadPool(10);
        try {
            var ready = new CountDownLatch(10);
            var go = new CountDownLatch(1);
            List<Future<String>> outcomes = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                outcomes.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return (String) payments.received(105, paymentId, "late_after_close_01", 9900).get("outcome");
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            for (var outcome : outcomes) {
                assertEquals("REFUND_PENDING", outcome.get(10, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals("EXPIRED", trading.order(105, requestId).get("state"));
        assertEquals("REFUND_PENDING", payments.get(105, paymentId).get("state"));
        assertEquals(1, count("ux_refund"));
        assertEquals(100, availableStock());

        // Step 3: Provider refund initially fails with timeout -> durable retry attempt recorded with backoff.
        Payments transientFailure = new Payments(db, tx, trading) {
            @Override
            void providerRefund(String channel, int amount) {
                throw new IllegalStateException("sandbox provider timeout");
            }
        };
        transientFailure.refunds();
        assertEquals(1, db.queryForObject("SELECT attempts FROM ux_refund WHERE channel_id='late_after_close_01'", Integer.class));
        assertEquals(0, count("ux_sandbox_refund"));

        // Step 4: Provider refund succeeds, then local JVM crashes before updating ux_refund.done_at.
        db.update("UPDATE ux_refund SET next_at=CURRENT_TIMESTAMP(3) WHERE channel_id='late_after_close_01'");
        payments.providerRefund("late_after_close_01", 9900);
        assertEquals(1, count("ux_sandbox_refund"));
        assertNull(db.queryForMap("SELECT done_at FROM ux_refund WHERE channel_id='late_after_close_01'").get("done_at"));

        // Step 5: Restarted worker replays refunds() -> provider ledger stays deduplicated (1 row), local state finishes REFUNDED.
        Payments restarted = new Payments(db, tx, trading);
        restarted.refunds();
        restarted.refunds();

        assertEquals(1, count("ux_sandbox_refund"));
        assertEquals("REFUNDED", payments.get(105, paymentId).get("state"));
        assertEquals("REFUNDED", payments.received(105, paymentId, "late_after_close_01", 9900).get("outcome"));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_reservation_action WHERE action='RESTORE'", Integer.class));
        assertEquals(100, availableStock());
        assertInvariantsClean();
    }

    @Test
    void channelIdCannotBeReusedAcrossDifferentPayments() {
        String r1 = createOrderSync(106, "conflict_req_001");
        String r2 = createOrderSync(107, "conflict_req_002");
        String p1 = createPayment(106, r1);
        String p2 = createPayment(107, r2);

        assertEquals("APPLIED", payments.received(106, p1, "shared_ch_001", 9900).get("outcome"));
        var ex = assertThrows(Problem.class, () -> payments.received(107, p2, "shared_ch_001", 9900));
        assertEquals(409, ex.status);
        assertEquals("PAYMENT_RECEIPT_CONFLICT", ex.code);
        assertEquals("PENDING_CONFIRM", trading.order(107, r2).get("state"));
        assertInvariantsClean();
    }

    @Test
    void outboxCrashBeforeMarkAndConsumerCrashBeforeAckStillCreateExactlyOneOrder() throws Exception {
        // Step 1: Accept async request -> ux_request + ux_outbox committed atomically.
        var accepted = trading.accept(108, "outbox_crash_001", 1, false);
        assertEquals("ACCEPTED", accepted.state());
        assertEquals(0, count("ux_order"));
        assertEquals(1, count("ux_outbox"));

        // Step 2: First relay hits broker outage -> sent_at stays NULL, attempts=1, backoff scheduled.
        broker.failNextSends(1);
        delivery.relay();
        assertNull(db.queryForMap("SELECT sent_at FROM ux_outbox WHERE request_id=?", accepted.id()).get("sent_at"));
        assertEquals(1, db.queryForObject("SELECT attempts FROM ux_outbox WHERE request_id=?", Integer.class, accepted.id()));
        assertEquals(0, broker.messagesFor(ORDER_TOPIC).size());

        // Step 3: Second relay publishes to broker, then crashes before marking sent_at (send-before-mark).
        db.update("UPDATE ux_outbox SET next_at=CURRENT_TIMESTAMP(3) WHERE request_id=?", accepted.id());
        var crashOnSend = mock(Faults.class);
        doThrow(new IllegalStateException("JVM crash before outbox mark")).when(crashOnSend).hit("send-before-mark");
        ReflectionTestUtils.setField(delivery, "faults", crashOnSend);
        delivery.relay();
        assertEquals(1, broker.messagesFor(ORDER_TOPIC).size());
        assertNull(db.queryForMap("SELECT sent_at FROM ux_outbox WHERE request_id=?", accepted.id()).get("sent_at"));

        // Step 4: Restarted worker re-relays the unmarked outbox row -> broker now holds 2 duplicate messages.
        db.update("UPDATE ux_outbox SET next_at=CURRENT_TIMESTAMP(3), lease_until=NULL, owner=NULL WHERE request_id=?", accepted.id());
        var restartedDelivery = new Delivery(
            db, tx, trading, broker, json, mock(Admission.class), mock(Reservations.class), ORDER_TOPIC, true
        );
        restartedDelivery.relay();
        assertEquals(2, broker.messagesFor(ORDER_TOPIC).size());
        assertNotNull(db.queryForMap("SELECT sent_at FROM ux_outbox WHERE request_id=?", accepted.id()).get("sent_at"));

        // Step 5: Consumer commits order, then crashes before broker ACK (commit-before-ack), causing redelivery + duplicate consume.
        var crashOnAck = mock(Faults.class);
        doThrow(new IllegalStateException("JVM crash before MQ ack")).when(crashOnAck).hit("commit-before-ack");
        ReflectionTestUtils.setField(restartedDelivery, "faults", crashOnAck);
        var firstMsg = broker.messagesFor(ORDER_TOPIC).get(0);
        assertThrows(IllegalStateException.class, () -> restartedDelivery.consume(firstMsg));

        // Clean consumer processes redelivery of msg #1 and duplicate msg #2.
        ReflectionTestUtils.setField(restartedDelivery, "faults", null);
        restartedDelivery.consume(firstMsg);
        restartedDelivery.consume(broker.messagesFor(ORDER_TOPIC).get(1));

        assertEquals(1, count("ux_order"));
        assertEquals(1, count("ux_close_task"));
        assertEquals("SUCCEEDED", trading.result(108, accepted.id()).state());
        assertEquals("PENDING_CONFIRM", trading.order(108, accepted.id()).get("state"));
        assertEquals(99, availableStock());
        assertInvariantsClean();
    }

    @Test
    void endToEndOutboxCrashThenDelayedCloseCrashThenLatePaymentRefund() throws Exception {
        // 1. Async seckill accepted -> Outbox crash before mark -> restarted relay creates order once.
        var accepted = trading.accept(109, "e2e_fault_001", 1, false);
        var sendCrash = mock(Faults.class);
        doThrow(new IllegalStateException("crash after MQ send")).when(sendCrash).hit("send-before-mark");
        ReflectionTestUtils.setField(delivery, "faults", sendCrash);
        delivery.relay();
        db.update("UPDATE ux_outbox SET next_at=CURRENT_TIMESTAMP(3), lease_until=NULL, owner=NULL WHERE request_id=?", accepted.id());
        var healthyDelivery = new Delivery(
            db, tx, trading, broker, json, mock(Admission.class), mock(Reservations.class), ORDER_TOPIC, true
        );
        healthyDelivery.relay();
        for (var msg : broker.messagesFor(ORDER_TOPIC)) {
            healthyDelivery.consume(msg);
        }
        assertEquals(1, count("ux_order"));
        assertEquals(99, availableStock());

        // 2. User opens payment, then order expires; close task crashes after sending close message -> duplicate close messages delivered.
        String paymentId = createPayment(109, accepted.id());
        makeOrderOverdue(accepted.id());
        var closeCrash = mock(Faults.class);
        doThrow(new IllegalStateException("crash before close sent marker")).when(closeCrash).hit("close-send-before-mark");
        ReflectionTestUtils.setField(delayedClose, "faults", closeCrash);
        delayedClose.enqueue();
        db.update("UPDATE ux_close_task SET next_enqueue_at=CURRENT_TIMESTAMP(3) WHERE request_id=?", accepted.id());
        var healthyClose = new DelayedClose(db, trading, broker);
        healthyClose.enqueue();
        assertEquals(2, broker.messagesFor(CLOSE_TOPIC).size());
        for (var msg : broker.messagesFor(CLOSE_TOPIC)) {
            healthyClose.consume(msg);
        }
        assertEquals("EXPIRED", trading.order(109, accepted.id()).get("state"));
        assertEquals(100, availableStock());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_reservation_action WHERE action='RESTORE'", Integer.class));

        // 3. Delayed payment callback arrives after close -> queued for refund -> idempotent refund completes.
        assertEquals("REFUND_PENDING", payments.received(109, paymentId, "e2e_late_cb_001", 9900).get("outcome"));
        payments.refunds();
        assertEquals("REFUNDED", payments.get(109, paymentId).get("state"));
        assertEquals(1, count("ux_sandbox_refund"));
        assertEquals(100, availableStock());
        assertInvariantsClean();
    }

    /** Lightweight deterministic broker stub for testing Outbox & delayed close redelivery without mocks hiding SQL state. */
    private static final class InMemoryBroker implements OrderMessages {
        private final List<Received> sent = new CopyOnWriteArrayList<>();
        private final AtomicLong offset = new AtomicLong();
        private final AtomicInteger failNext = new AtomicInteger();

        void failNextSends(int count) {
            failNext.set(count);
        }

        List<Received> messagesFor(String topic) {
            return sent.stream().filter(m -> topic.equals(m.topic())).toList();
        }

        @Override
        public CompletableFuture<Void> send(String topic, String key, String body) {
            if (failNext.getAndUpdate(v -> Math.max(0, v - 1)) > 0) {
                return CompletableFuture.failedFuture(new IllegalStateException("simulated broker outage"));
            }
            sent.add(new Received(topic, "broker-a", 0, offset.incrementAndGet(), key, body, System.currentTimeMillis()));
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> sendAt(String topic, String key, String body, Instant due) {
            return send(topic, key, body);
        }

        @Override
        public void subscribe(String topic, String group, Handler handler) {
            // Driven explicitly by tests to control exact delivery order and crash windows.
        }
    }
}
