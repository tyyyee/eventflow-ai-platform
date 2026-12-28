package com.eventflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TradeReconciliationTest {
    private static final String TEST_AUTH_SECRET = "test-only-0123456789-0123456789-0123456789";

    JdbcTemplate db;
    Transactions tx;
    Trading trading;
    Payments payments;
    LegacyTradeReconciliation source;
    TradeReconciliation audit;

    static DriverManagerDataSource data(String url) {
        return new DriverManagerDataSource(url, "sa", "");
    }

    static void schema(DriverManagerDataSource ds) {
        new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/V1__upgrade.sql"),
            new ClassPathResource("db/migration/V3__reservation_actions.sql"),
            new ClassPathResource("db/migration/V7__reservation_epoch.sql"),
            new ClassPathResource("db/migration/V11__payment_and_close_tasks.sql"),
            new ClassPathResource("db/migration/V16__rocketmq_delivery.sql"),
            new ClassPathResource("db/migration/V22__trade_reconciliation.sql")
        ).execute(ds);
    }

    void connect(String url, boolean initialize) {
        var ds = data(url);
        if (initialize) {
            schema(ds);
        }
        db = new JdbcTemplate(ds);
        tx = new Transactions(new DataSourceTransactionManager(ds));
        trading = new Trading(db, tx);
        ReflectionTestUtils.setField(trading, "closeTasks", new CloseTasks(db));
        payments = new Payments(db, tx, trading);
        source = new LegacyTradeReconciliation(db, tx, trading, null);
        audit = new TradeReconciliation(db, List.of(source));
    }

    @BeforeEach
    void setup() {
        connect("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", true);
        seed();
    }

    void seed() {
        db.update(
            "INSERT INTO ux_activity VALUES(1,10,10,990,?,?,?)",
            Timestamp.from(Instant.now().minusSeconds(60)),
            Timestamp.from(Instant.now().plusSeconds(600)),
            Timestamp.from(Instant.now().plusSeconds(900))
        );
    }

    void scan() {
        audit.sweep(source, 0, 200);
        audit.sweep(source, 0, 200);
    }

    Trading.Request accept(long user) {
        return trading.accept(user, "audit_request_" + user, 1, false);
    }

    Trading.Event event(Trading.Request r) {
        return db.queryForObject(
            "SELECT * FROM ux_outbox WHERE request_id=?",
            (s, n) -> new Trading.Event(1, s.getString("id"), r.id(), 1),
            r.id()
        );
    }

    String order(long user) {
        var r = accept(user);
        trading.process(event(r));
        return r.id();
    }

    void old(String id) {
        db.update("UPDATE ux_request SET created_at=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(60)), id);
    }

    int count(String table) {
        return db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    void valid() {
        assertEquals(0L, trading.invariants().get("stockViolations"));
        assertEquals(0L, trading.invariants().get("stateViolations"));
    }

    static String signedBearer(long userId, String role, long expiresAtEpochSeconds) throws Exception {
        String payload = userId + ":" + role + ":" + expiresAtEpochSeconds;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(TEST_AUTH_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        return "Bearer " + payload + "." + sig;
    }

    @Test
    void missingOutboxRebuiltAndDuplicateDeliveryCreatesOnlyOneOrder() {
        var r = accept(1);
        old(r.id());
        db.update("DELETE FROM ux_outbox WHERE request_id=?", r.id());
        scan();
        assertEquals(1, count("ux_outbox"));
        var e = event(r);
        trading.process(e);
        trading.process(e);
        scan();
        assertEquals(1, count("ux_order"));
        assertEquals("RESOLVED", db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE kind='OUTBOX_MISSING'", String.class));
        valid();
    }

    @Test
    void sentWithoutResultReplaysOnlyAfterGraceAndRespectsLiveLease() {
        var r = accept(1);
        old(r.id());
        db.update(
            "UPDATE ux_outbox SET sent_at=?,owner='other',lease_until=?",
            Timestamp.from(Instant.now().minusSeconds(60)),
            Timestamp.from(Instant.now().plusSeconds(60))
        );
        scan();
        assertNotNull(db.queryForMap("SELECT sent_at FROM ux_outbox").get("sent_at"));
        db.update("UPDATE ux_outbox SET lease_until=NULL");
        scan();
        assertNull(db.queryForMap("SELECT sent_at FROM ux_outbox").get("sent_at"));
    }

    @Test
    void acceptedDeadlineClosesWithoutBroker() {
        var r = accept(1);
        db.update("UPDATE ux_request SET deadline=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(1)), r.id());
        scan();
        assertEquals("EXPIRED", trading.result(1, r.id()).state());
        assertEquals(0, count("ux_order"));
        assertEquals("RELEASE", db.queryForObject("SELECT action FROM ux_reservation_action", String.class));
        valid();
    }

    @Test
    void expireAcceptedIsIdempotentAndSkipsNonExpiredOrTerminalRequests() {
        var active = accept(1);
        trading.expireAccepted(1, active.id());
        assertEquals("ACCEPTED", trading.result(1, active.id()).state());
        assertEquals(0, count("ux_reservation_action"));

        db.update("UPDATE ux_request SET deadline=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(1)), active.id());
        trading.expireAccepted(1, active.id());
        trading.expireAccepted(1, active.id());
        assertEquals("EXPIRED", trading.result(1, active.id()).state());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_reservation_action WHERE request_id=? AND action='RELEASE'", Integer.class, active.id()));

        String ordered = order(2);
        db.update("UPDATE ux_request SET deadline=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(1)), ordered);
        trading.expireAccepted(2, ordered);
        assertEquals("SUCCEEDED", trading.result(2, ordered).state());
        valid();
    }

    @Test
    void missingCloseTaskAndExpiredOrderConvergeAndRestoreOnce() {
        String r = order(1);
        db.update("DELETE FROM ux_close_task");
        db.update("UPDATE ux_order SET confirm_until=?", Timestamp.from(Instant.now().minusSeconds(1)));
        scan();
        scan();
        assertEquals("EXPIRED", trading.order(1, r).get("state"));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_reservation_action WHERE action='RESTORE'", Integer.class));
        assertEquals(10, db.queryForObject("SELECT available FROM ux_activity", Integer.class));
        valid();
    }

    @Test
    void missingRefundAndProviderCommitBeforeLocalCrashConverge() {
        String r = order(1);
        String p = (String) payments.create(1, r).get("id");
        trading.transition(1, r, "cancel");
        payments.received(1, p, "audit_late_payment", 990);
        db.update("DELETE FROM ux_refund");
        scan();
        payments.providerRefund("audit_late_payment", 990);
        payments.refunds();
        payments.refunds();
        scan();
        assertEquals(1, count("ux_sandbox_refund"));
        assertEquals("REFUNDED", payments.get(1, p).get("state"));
        assertEquals("REFUNDED", db.queryForObject("SELECT outcome FROM ux_payment_receipt", String.class));
        valid();
    }

    @Test
    void paidOrderIsNeverClosedByReconciliation() {
        String r = order(1);
        String p = (String) payments.create(1, r).get("id");
        payments.received(1, p, "audit_paid_receipt", 990);
        db.update("UPDATE ux_order SET confirm_until=?", Timestamp.from(Instant.now().minusSeconds(1)));
        scan();
        assertEquals("CONFIRMED", trading.order(1, r).get("state"));
        assertEquals(0, count("ux_refund"));
        valid();
    }

    @Test
    void closingOverdueOrderDoesNotRecreateAnObsoleteConfirmAction() {
        String r = order(1);
        db.update("DELETE FROM ux_reservation_action WHERE action='CONFIRM'");
        db.update("UPDATE ux_order SET confirm_until=?", Timestamp.from(Instant.now().minusSeconds(1)));
        scan();
        assertEquals("EXPIRED", trading.order(1, r).get("state"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_reservation_action WHERE action='CONFIRM'", Integer.class));
        valid();
    }

    @Test
    void missingInventoryActionIsRebuiltWithoutDirectStockOverwrite() {
        String r = order(1);
        trading.transition(1, r, "cancel");
        db.update("DELETE FROM ux_reservation_action WHERE action='RESTORE'");
        scan();
        scan();
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_reservation_action WHERE action='RESTORE'", Integer.class));
        assertEquals(10, db.queryForObject("SELECT available FROM ux_activity", Integer.class));
        valid();
    }

    @Test
    void impossibleMoneyAndInventoryStatesRequireManualReview() {
        String r = order(1);
        String p = (String) payments.create(1, r).get("id");
        db.update("UPDATE ux_payment SET state='PAID' WHERE id=?", p);
        db.update("UPDATE ux_activity SET available=8");
        scan();
        assertEquals(
            2,
            db.queryForObject(
                "SELECT COUNT(*) FROM ux_trade_reconcile_issue WHERE status='MANUAL' AND kind IN ('PAID_WITHOUT_RECEIPT','STOCK_TOTAL_MISMATCH')",
                Integer.class
            )
        );
        assertEquals("PENDING_CONFIRM", trading.order(1, r).get("state"));
        assertEquals(8, db.queryForObject("SELECT available FROM ux_activity", Integer.class));
    }

    @Test
    void cursorIsBoundedDurableAndLeasedAndExpiredLeaseIsTakenOver() {
        accept(1);
        accept(2);
        assertEquals(1, audit.sweep(source, 0, 1));
        var restarted = new TradeReconciliation(db, List.of(source));
        assertEquals(1, restarted.sweep(source, 0, 1));

        // Live lease blocks takeover.
        db.update(
            "UPDATE ux_trade_reconcile_cursor SET owner='live-worker',lease_until=? WHERE mode='LEGACY' AND partition_id=0",
            Timestamp.from(Instant.now().plusSeconds(60))
        );
        assertEquals(0, restarted.sweep(source, 0, 1));

        // Expired lease allows takeover and releases cleanly after sweep.
        db.update(
            "UPDATE ux_trade_reconcile_cursor SET owner='dead-worker',lease_until=? WHERE mode='LEGACY' AND partition_id=0",
            Timestamp.from(Instant.now().minusSeconds(5))
        );
        restarted.sweep(source, 0, 1);
        var cursor = db.queryForMap("SELECT owner,lease_until FROM ux_trade_reconcile_cursor WHERE mode='LEGACY' AND partition_id=0");
        assertNull(cursor.get("owner"));
        assertNull(cursor.get("lease_until"));
        assertEquals(1, count("ux_trade_reconcile_cursor"));
    }

    @Test
    void overdueOrderIsRepairedEvenWhenHistoricalCursorHasPassedIt() {
        String r = order(1);
        db.update("UPDATE ux_order SET confirm_until=?", Timestamp.from(Instant.now().minusSeconds(1)));
        db.update("DELETE FROM ux_close_task");
        db.update("INSERT INTO ux_trade_reconcile_cursor(mode,partition_id,last_id) VALUES('LEGACY',0,'zzzz')");
        audit.sweep(source, 0, 1);
        assertEquals("EXPIRED", trading.order(1, r).get("state"));
        valid();
    }

    @Test
    void failedRepairIsDurableAndRetriedAfterDependencyReturns() {
        var r = accept(1);
        old(r.id());
        db.update("DELETE FROM ux_outbox");
        db.execute("ALTER TABLE ux_outbox RENAME TO temporarily_unavailable");
        scan();
        assertTrue(audit.failures.sum() > 0);
        assertEquals("ERROR", db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE kind='INSPECTION_FAILED'", String.class));
        db.execute("ALTER TABLE temporarily_unavailable RENAME TO ux_outbox");
        scan();
        assertEquals(1, count("ux_outbox"));
        assertEquals("RESOLVED", db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE kind='INSPECTION_FAILED'", String.class));
    }

    @Test
    void failedInspectionDoesNotAdvanceCursorPastUncheckedData() {
        var first = new TradeReconciliation.Key(1, "req_a");
        var second = new TradeReconciliation.Key(2, "req_b");
        var failFirst = new boolean[] { true };
        var calls = new java.util.ArrayList<String>();
        TradeReconciliation.Source flaky = new TradeReconciliation.Source() {
            @Override public String mode() { return "LEGACY"; }
            @Override public int partitions() { return 1; }
            @Override public boolean active() { return true; }
            @Override public List<TradeReconciliation.Key> page(int part, String after, int limit) {
                return List.of(first, second).stream().filter(k -> k.request().compareTo(after) > 0).limit(limit).toList();
            }
            @Override public void inspect(TradeReconciliation.Key key, TradeReconciliation.Reporter reporter) {
                calls.add(key.request());
                if (failFirst[0] && key.equals(first)) {
                    throw new IllegalStateException("Simulated transient dependency failure");
                }
            }
        };
        var localAudit = new TradeReconciliation(db, List.of(flaky));
        assertEquals(2, localAudit.sweep(flaky, 0, 10));
        assertEquals(List.of("req_a", "req_b"), calls);
        assertEquals("", db.queryForObject("SELECT last_id FROM ux_trade_reconcile_cursor WHERE mode='LEGACY' AND partition_id=0", String.class));
        assertEquals("ERROR", db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id='req_a' AND kind='INSPECTION_FAILED'", String.class));

        calls.clear();
        failFirst[0] = false;
        assertEquals(2, localAudit.sweep(flaky, 0, 10));
        assertEquals(List.of("req_a", "req_b"), calls);
        assertEquals("req_b", db.queryForObject("SELECT last_id FROM ux_trade_reconcile_cursor WHERE mode='LEGACY' AND partition_id=0", String.class));
        assertEquals("RESOLVED", db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id='req_a' AND kind='INSPECTION_FAILED'", String.class));
    }

    @Test
    void reconciliationApiEnforcesAdminAuthAndRejectsNormalUsers() throws Exception {
        var auth = new Auth(TEST_AUTH_SECRET);
        var accounts = mock(Accounts.class);
        when(accounts.authenticate("normal-session")).thenReturn(
            new Accounts.Session(new Accounts.User("42", "user42", "普通用户"), "csrf-token", Instant.now().plusSeconds(3600))
        );
        ReflectionTestUtils.setField(auth, "accounts", accounts);
        ReflectionTestUtils.setField(auth, "laboratory", true);

        var mvc = MockMvcBuilders.standaloneSetup(new TradeReconciliationApi(audit))
            .addFilters(auth)
            .build();

        long exp = Instant.now().getEpochSecond() + 120;
        String userBearer = signedBearer(42, "user", exp);
        String adminBearer = signedBearer(1, "admin", exp);

        for (String path : List.of("/v2/admin/reconciliation", "/v2/admin/reconciliation/issues")) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).cookie(new Cookie("life_session", "normal-session")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("ADMIN_REQUIRED"));
            mvc.perform(get(path).header("Authorization", userBearer))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("ADMIN_REQUIRED"));
            mvc.perform(get(path).header("Authorization", adminBearer))
                .andExpect(status().isOk());
        }
        assertThrows(Problem.class, () -> audit.issues("UNKNOWN_STATUS", 1));
    }

    @Test
    void core32PropertyDisablesReconciliationAndAdminApi() {
        var runner = new ApplicationContextRunner()
            .withBean(JdbcTemplate.class, () -> db)
            .withBean(Transactions.class, () -> tx)
            .withBean(Trading.class, () -> trading)
            .withBean(CoreModeGate.class, () -> mock(CoreModeGate.class))
            .withUserConfiguration(LegacyTradeReconciliation.class, TradeReconciliation.class, TradeReconciliationApi.class);

        runner.withPropertyValues("upgrade.core32.enabled=false").run(ctx -> {
            assertNotNull(ctx.getBean(LegacyTradeReconciliation.class));
            assertNotNull(ctx.getBean(TradeReconciliation.class));
            assertNotNull(ctx.getBean(TradeReconciliationApi.class));
        });
        runner.withPropertyValues("upgrade.core32.enabled=true").run(ctx -> {
            assertEquals(0, ctx.getBeansOfType(LegacyTradeReconciliation.class).size());
            assertEquals(0, ctx.getBeansOfType(TradeReconciliation.class).size());
            assertEquals(0, ctx.getBeansOfType(TradeReconciliationApi.class).size());
        });
    }

    @Test
    void r1PaidPaymentWithoutReceiptBlocksAutoCloseAndDirectExpire() {
        String r = order(1);
        String p = (String) payments.create(1, r).get("id");
        db.update("UPDATE ux_payment SET state='PAID' WHERE id=?", p);
        db.update("UPDATE ux_order SET confirm_until=?", Timestamp.from(Instant.now().minusSeconds(1)));

        scan();
        assertEquals("PENDING_CONFIRM", trading.order(1, r).get("state"));
        assertEquals("PAID", payments.get(1, p).get("state"));
        assertEquals(9, db.queryForObject("SELECT available FROM ux_activity WHERE id=1", Integer.class));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_reservation_action WHERE action='RESTORE'", Integer.class));
        assertEquals("MANUAL", db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE kind='PAID_WITHOUT_RECEIPT'", String.class));

        Problem blocked = assertThrows(Problem.class, () -> trading.transition(1, r, "expire"));
        assertEquals(409, blocked.status);
        assertEquals("PAYMENT_STATE_CONFLICT", blocked.code);
        assertEquals("PENDING_CONFIRM", trading.order(1, r).get("state"));
        assertEquals(9, db.queryForObject("SELECT available FROM ux_activity WHERE id=1", Integer.class));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_reservation_action WHERE action='RESTORE'", Integer.class));
    }

    @Test
    void r2OrderAndPaymentAmountMismatchIsManualAndNeverRefundsWrongAmount() {
        String r = order(1);
        String p = (String) payments.create(1, r).get("id");
        trading.transition(1, r, "cancel");
        payments.received(1, p, "late_amt_mismatch", 990);
        db.update("UPDATE ux_payment SET amount_cents=991 WHERE id=?", p);
        db.update("UPDATE ux_payment_receipt SET amount_cents=991 WHERE channel_id='late_amt_mismatch'");
        db.update("DELETE FROM ux_refund WHERE channel_id='late_amt_mismatch'");

        scan();
        assertEquals(0, count("ux_refund"));
        assertEquals(0, count("ux_sandbox_refund"));
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE kind='PAYMENT_AMOUNT_MISMATCH'", String.class)
        );

        // Even if a mismatched refund row already exists, providerRefund must refuse to record it.
        db.update("INSERT INTO ux_refund(channel_id,payment_id,amount_cents,next_at) VALUES('late_amt_mismatch',?,991,CURRENT_TIMESTAMP(3))", p);
        payments.refunds();
        assertEquals(0, count("ux_sandbox_refund"));
    }

    @Test
    void r2MutatedRefundTaskAmountIsManualNotWaitingAndRejectedByExecutor() {
        String r = order(1);
        String p = (String) payments.create(1, r).get("id");
        trading.transition(1, r, "cancel");
        payments.received(1, p, "late_refund_mutated", 990);
        db.update("UPDATE ux_refund SET amount_cents=991 WHERE channel_id='late_refund_mutated'");

        scan();
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE kind='REFUND_TASK_MISMATCH'", String.class)
        );
        assertEquals(
            0,
            db.queryForObject(
                "SELECT COUNT(*) FROM ux_trade_reconcile_issue WHERE kind='REFUND_PENDING_late_refund_mutated' AND status='WAITING'",
                Integer.class
            )
        );
        payments.refunds();
        assertEquals(0, count("ux_sandbox_refund"));
    }

    @Test
    void r2DuplicateAppliedReceiptsRequireManualWhileAppliedPlusRefundPendingIsAllowed() {
        String r1 = order(1);
        String p1 = (String) payments.create(1, r1).get("id");
        payments.received(1, p1, "applied_first_001", 990);
        db.update(
            "INSERT INTO ux_payment_receipt(channel_id,payment_id,amount_cents,outcome,created_at) VALUES('applied_second_002',?,990,'APPLIED',CURRENT_TIMESTAMP(3))",
            p1
        );

        // Valid duplicate-payment compensation: 1 APPLIED + 1 REFUND_PENDING.
        String r2 = order(2);
        String p2 = (String) payments.create(2, r2).get("id");
        payments.received(2, p2, "applied_valid_001", 990);
        payments.received(2, p2, "extra_refund_002", 990);

        scan();
        assertEquals(
            "MANUAL",
            db.queryForObject(
                "SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='MULTIPLE_APPLIED_RECEIPTS'",
                String.class,
                r1
            )
        );
        assertEquals(
            0,
            db.queryForObject(
                "SELECT COUNT(*) FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='MULTIPLE_APPLIED_RECEIPTS'",
                Integer.class,
                r2
            )
        );
        assertEquals(
            "WAITING",
            db.queryForObject(
                "SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='REFUND_PENDING_extra_refund_002'",
                String.class,
                r2
            )
        );
    }

    @Test
    void r3PriorityFailureOverlappingCurrentPageDoesNotAdvanceCursor() {
        var r1 = accept(1);
        var r2 = accept(2);
        // Ensure deterministic id ordering: first < second.
        var firstId = r1.id().compareTo(r2.id()) < 0 ? r1.id() : r2.id();
        var secondId = r1.id().compareTo(r2.id()) < 0 ? r2.id() : r1.id();
        old(firstId);
        db.update("DELETE FROM ux_outbox WHERE request_id=?", firstId);
        db.execute("ALTER TABLE ux_outbox RENAME TO temporarily_unavailable");

        // Exactly ONE sweep: must not be masked by a second wrap-around scan.
        assertEquals(2, audit.sweep(source, 0, 200));
        assertEquals(
            "ERROR",
            db.queryForObject(
                "SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='INSPECTION_FAILED'",
                String.class,
                firstId
            )
        );
        assertEquals(
            "",
            db.queryForObject("SELECT last_id FROM ux_trade_reconcile_cursor WHERE mode='LEGACY' AND partition_id=0", String.class)
        );
        assertEquals(1L, audit.scanned.sum()); // Healthy second row was still inspected.

        db.execute("ALTER TABLE temporarily_unavailable RENAME TO ux_outbox");
        assertEquals(2, audit.sweep(source, 0, 200));
        assertEquals(
            secondId,
            db.queryForObject("SELECT last_id FROM ux_trade_reconcile_cursor WHERE mode='LEGACY' AND partition_id=0", String.class)
        );
        assertEquals(
            "RESOLVED",
            db.queryForObject(
                "SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='INSPECTION_FAILED'",
                String.class,
                firstId
            )
        );
    }

    @Test
    void r4UnverifiedOldPaymentIssueIsNotResolvedWhenRequestOrderMismatchOccurs() {
        String r = order(1);
        String p = (String) payments.create(1, r).get("id");
        db.update("UPDATE ux_payment SET state='PAID' WHERE id=?", p);
        scan();
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='PAID_WITHOUT_RECEIPT'", String.class, r)
        );

        // Corrupt request state so TradeChecks returns early before checking payments.
        db.update("UPDATE ux_request SET state='ACCEPTED' WHERE id=?", r);
        db.update("UPDATE ux_trade_reconcile_cursor SET last_id='' WHERE mode='LEGACY' AND partition_id=0");
        audit.sweep(source, 0, 200);
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='REQUEST_ORDER_MISMATCH'", String.class, r)
        );
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='PAID_WITHOUT_RECEIPT'", String.class, r)
        );

        // Restore request state only: payment mismatch must remain MANUAL.
        db.update("UPDATE ux_request SET state='SUCCEEDED' WHERE id=?", r);
        db.update("UPDATE ux_trade_reconcile_cursor SET last_id='' WHERE mode='LEGACY' AND partition_id=0");
        audit.sweep(source, 0, 200);
        assertEquals(
            "RESOLVED",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='REQUEST_ORDER_MISMATCH'", String.class, r)
        );
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='PAID_WITHOUT_RECEIPT'", String.class, r)
        );

        // Fix payment evidence completely: now PAID_WITHOUT_RECEIPT may resolve.
        db.update(
            "INSERT INTO ux_payment_receipt(channel_id,payment_id,amount_cents,outcome,created_at) VALUES('reconciled_ok_001',?,990,'APPLIED',CURRENT_TIMESTAMP(3))",
            p
        );
        db.update("UPDATE ux_order SET state='CONFIRMED' WHERE request_id=?", r);
        db.update("UPDATE ux_trade_reconcile_cursor SET last_id='' WHERE mode='LEGACY' AND partition_id=0");
        audit.sweep(source, 0, 200);
        assertEquals(
            "RESOLVED",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='PAID_WITHOUT_RECEIPT'", String.class, r)
        );
    }

    @Test
    void r4ReceiptBatchOverflowKeepsExistingPaymentIssueOpen() {
        String r = order(1);
        String p = (String) payments.create(1, r).get("id");
        db.update("UPDATE ux_payment SET state='PAID' WHERE id=?", p);
        scan();
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='PAID_WITHOUT_RECEIPT'", String.class, r)
        );

        for (int i = 0; i < 101; i++) {
            db.update(
                "INSERT INTO ux_payment_receipt(channel_id,payment_id,amount_cents,outcome,created_at) VALUES(?,?,990,'REFUND_PENDING',CURRENT_TIMESTAMP(3))",
                "overflow_ch_" + i,
                p
            );
        }
        audit.sweep(source, 0, 200);
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='RECEIPT_BATCH_REQUIRED'", String.class, r)
        );
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='PAID_WITHOUT_RECEIPT'", String.class, r)
        );
    }

    @Test
    void r5RolledBackRepairTransactionNeverReportsRepairPending() {
        String r = order(1);
        db.update("DELETE FROM ux_close_task WHERE request_id=?", r);
        db.execute("ALTER TABLE ux_payment RENAME TO temporarily_unavailable_payment");

        audit.sweep(source, 0, 200);
        assertEquals(0, count("ux_close_task"));
        assertEquals(
            0,
            db.queryForObject(
                "SELECT COUNT(*) FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='CLOSE_TASK_MISSING' AND status='REPAIR_PENDING'",
                Integer.class,
                r
            )
        );
        assertEquals(
            "ERROR",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='INSPECTION_FAILED'", String.class, r)
        );

        db.execute("ALTER TABLE temporarily_unavailable_payment RENAME TO ux_payment");
        audit.sweep(source, 0, 200);
        assertEquals(1, count("ux_close_task"));
        assertEquals(
            "REPAIR_PENDING",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='CLOSE_TASK_MISSING'", String.class, r)
        );
        db.update("UPDATE ux_trade_reconcile_cursor SET last_id='' WHERE mode='LEGACY' AND partition_id=0");
        audit.sweep(source, 0, 200);
        assertEquals(
            "RESOLVED",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='CLOSE_TASK_MISSING'", String.class, r)
        );
    }

    @Test
    void r5FailureAfterRepairWriteBeforeCommitMarksIssueErrorNotRepairPending() {
        String r = order(1);
        db.update("DELETE FROM ux_close_task WHERE request_id=?", r);
        var failAfterRepair = new boolean[] { true };
        TradeReconciliation.Source failingAfterRepair = new TradeReconciliation.Source() {
            @Override public String mode() { return source.mode(); }
            @Override public int partitions() { return source.partitions(); }
            @Override public boolean active() { return source.active(); }
            @Override public List<TradeReconciliation.Key> priority(int part, int limit) { return source.priority(part, limit); }
            @Override public List<TradeReconciliation.Key> page(int part, String after, int limit) { return source.page(part, after, limit); }
            @Override public void inspect(TradeReconciliation.Key key, TradeReconciliation.Reporter reporter) {
                tx.run(() -> {
                    var req = db.queryForMap("SELECT * FROM ux_request WHERE id=? AND user_id=?", key.request(), key.user());
                    TradeChecks.inspect(
                        db, db, false, key.user(), req, reporter,
                        () -> trading.expireAccepted(key.user(), key.request()),
                        () -> trading.transition(key.user(), key.request(), "expire")
                    );
                    if (failAfterRepair[0]) {
                        throw new IllegalStateException("Injected post-repair rollback before commit");
                    }
                    return null;
                });
            }
        };
        var localAudit = new TradeReconciliation(db, List.of(failingAfterRepair));
        localAudit.sweep(failingAfterRepair, 0, 200);
        assertEquals(0, count("ux_close_task"));
        assertEquals(
            "ERROR",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='CLOSE_TASK_MISSING'", String.class, r)
        );
        assertTrue(
            db.queryForObject("SELECT error_code FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='CLOSE_TASK_MISSING'", String.class, r)
                .startsWith("ROLLED_BACK:")
        );

        failAfterRepair[0] = false;
        localAudit.sweep(failingAfterRepair, 0, 200);
        assertEquals(1, count("ux_close_task"));
        assertEquals(
            "REPAIR_PENDING",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='CLOSE_TASK_MISSING'", String.class, r)
        );
        db.update("UPDATE ux_trade_reconcile_cursor SET last_id='' WHERE mode='LEGACY' AND partition_id=0");
        localAudit.sweep(failingAfterRepair, 0, 200);
        assertEquals(
            "RESOLVED",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='CLOSE_TASK_MISSING'", String.class, r)
        );
    }

    @Test
    void c1AppliedReceiptCannotBeRefundedByRogueRefundTaskInEitherOrder() {
        // Order A: reconcile first, then refunds().
        String r1 = order(1);
        String p1 = (String) payments.create(1, r1).get("id");
        payments.received(1, p1, "applied_rogue_001", 990);
        db.update(
            "INSERT INTO ux_refund(channel_id,payment_id,amount_cents,next_at) VALUES('applied_rogue_001',?,990,CURRENT_TIMESTAMP(3))",
            p1
        );
        scan();
        payments.refunds();
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_refund WHERE channel_id='applied_rogue_001'", Integer.class));
        assertEquals("APPLIED", db.queryForObject("SELECT outcome FROM ux_payment_receipt WHERE channel_id='applied_rogue_001'", String.class));
        assertEquals("CONFIRMED", trading.order(1, r1).get("state"));
        assertEquals("PAID", payments.get(1, p1).get("state"));
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='REFUND_TASK_MISMATCH'", String.class, r1)
        );

        // Order B: refunds() directly first, then reconcile.
        String r2 = order(2);
        String p2 = (String) payments.create(2, r2).get("id");
        payments.received(2, p2, "applied_rogue_002", 990);
        db.update(
            "INSERT INTO ux_refund(channel_id,payment_id,amount_cents,next_at) VALUES('applied_rogue_002',?,990,CURRENT_TIMESTAMP(3))",
            p2
        );
        payments.refunds();
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_refund WHERE channel_id='applied_rogue_002'", Integer.class));
        assertEquals("APPLIED", db.queryForObject("SELECT outcome FROM ux_payment_receipt WHERE channel_id='applied_rogue_002'", String.class));
        scan();
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='REFUND_TASK_MISMATCH'", String.class, r2)
        );

        // Control: legitimate second charge on a PAID payment still refunds cleanly, including crash recovery replay.
        payments.received(1, p1, "extra_valid_003", 990);
        payments.providerRefund("extra_valid_003", 990);
        new Payments(db, tx, trading).refunds();
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_refund WHERE channel_id='extra_valid_003'", Integer.class));
        assertEquals("REFUNDED", db.queryForObject("SELECT outcome FROM ux_payment_receipt WHERE channel_id='extra_valid_003'", String.class));
        assertEquals("APPLIED", db.queryForObject("SELECT outcome FROM ux_payment_receipt WHERE channel_id='applied_rogue_001'", String.class));
        assertEquals("PAID", payments.get(1, p1).get("state"));
    }

    @Test
    void c2AmountMismatchBlocksAllClosePathsWithoutBlockingHealthyOrders() {
        String bad = order(1);
        String badPay = (String) payments.create(1, bad).get("id");
        db.update("UPDATE ux_payment SET amount_cents=991 WHERE id=?", badPay);
        String healthy = order(2);
        Timestamp past = Timestamp.from(Instant.now().minusSeconds(5));
        db.update("UPDATE ux_order SET confirm_until=? WHERE request_id IN (?,?)", past, bad, healthy);
        db.update("UPDATE ux_close_task SET due_at=? WHERE request_id IN (?,?)", past, bad, healthy);

        scan();
        assertEquals("PENDING_CONFIRM", trading.order(1, bad).get("state"));
        assertEquals("MANUAL", db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='PAYMENT_AMOUNT_MISMATCH'", String.class, bad));
        assertEquals("EXPIRED", trading.order(2, healthy).get("state"));

        // Re-test direct DelayedClose.reconcile() and message close() on a fresh mismatched order.
        String bad2 = order(3);
        String badPay2 = (String) payments.create(3, bad2).get("id");
        db.update("UPDATE ux_payment SET amount_cents=991 WHERE id=?", badPay2);
        String healthy2 = order(4);
        db.update("UPDATE ux_order SET confirm_until=? WHERE request_id IN (?,?)", past, bad2, healthy2);
        db.update("UPDATE ux_close_task SET due_at=? WHERE request_id IN (?,?)", past, bad2, healthy2);

        OrderMessages noopBus = mock(OrderMessages.class);
        DelayedClose closer = new DelayedClose(db, trading, noopBus);
        closer.reconcile();
        assertEquals("PENDING_CONFIRM", trading.order(3, bad2).get("state"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_reservation_action WHERE request_id=? AND action='RESTORE'", Integer.class, bad2));
        assertThrows(Problem.class, () -> closer.close(bad2));
        assertThrows(Problem.class, () -> trading.transition(3, bad2, "expire"));
        assertEquals("EXPIRED", trading.order(4, healthy2).get("state"));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_reservation_action WHERE request_id=? AND action='RESTORE'", Integer.class, healthy2));
    }

    @Test
    void c3CustomerRequestsListAndDetailSurviveConflictedExpiredOrder() {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V2__customer_sessions_and_storefront.sql")).execute(db.getDataSource());
        CustomerRequests queries = new CustomerRequests(db, trading);

        String conflicted = order(1);
        String p = (String) payments.create(1, conflicted).get("id");
        db.update("UPDATE ux_payment SET state='PAID' WHERE id=?", p);
        String healthyExpired = order(1, 2, "healthy_exp_user1");
        String normal = order(1, 3, "normal_ok_user1");
        Timestamp past = Timestamp.from(Instant.now().minusSeconds(5));
        db.update("UPDATE ux_order SET confirm_until=? WHERE request_id IN (?,?)", past, conflicted, healthyExpired);

        var listing = queries.list(1, 1, "");
        assertEquals(3, listing.total());
        var byId = listing.items().stream().collect(java.util.stream.Collectors.toMap(CustomerRequests.Item::id, x -> x));
        assertEquals("PENDING_CONFIRM", byId.get(conflicted).orderState());
        assertEquals("EXPIRED", byId.get(healthyExpired).orderState());
        assertEquals("PENDING_CONFIRM", byId.get(normal).orderState());
        assertEquals("PENDING_CONFIRM", queries.get(1, normal, false).item().orderState());
        assertEquals("PENDING_CONFIRM", queries.get(1, conflicted, false).item().orderState());
        // Direct write still rejects the conflict.
        assertThrows(Problem.class, () -> trading.transition(1, conflicted, "expire"));
    }

    private String order(long user, long activityId, String key) {
        db.update(
            "INSERT INTO ux_activity VALUES(?,10,10,990,?,?,?)",
            activityId,
            Timestamp.from(Instant.now().minusSeconds(60)),
            Timestamp.from(Instant.now().plusSeconds(600)),
            Timestamp.from(Instant.now().plusSeconds(900))
        );
        var r = trading.accept(user, key, activityId, false);
        var e = db.queryForObject(
            "SELECT * FROM ux_outbox WHERE request_id=?",
            (s, n) -> new Trading.Event(1, s.getString("id"), r.id(), activityId),
            r.id()
        );
        trading.process(e);
        return r.id();
    }

    @Test
    void c4SkippedRefundCheckDueToReceiptAmountMismatchDoesNotResolveRefundIssue() {
        String r = order(1);
        String p = (String) payments.create(1, r).get("id");
        trading.transition(1, r, "cancel");
        payments.received(1, p, "c4_late_ch_001", 990);
        db.update("UPDATE ux_refund SET amount_cents=991 WHERE channel_id='c4_late_ch_001'");

        scan();
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='REFUND_TASK_MISMATCH'", String.class, r)
        );

        // Mutate receipt amount to 992 while keeping bad 991 refund task.
        db.update("UPDATE ux_payment_receipt SET amount_cents=992 WHERE channel_id='c4_late_ch_001'");
        db.update("UPDATE ux_trade_reconcile_cursor SET last_id='' WHERE mode='LEGACY' AND partition_id=0");
        audit.sweep(source, 0, 200);
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='RECEIPT_AMOUNT_MISMATCH'", String.class, r)
        );
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='REFUND_TASK_MISMATCH'", String.class, r)
        );

        // Fix receipt back to 990 only: REFUND_TASK_MISMATCH must still stay MANUAL.
        db.update("UPDATE ux_payment_receipt SET amount_cents=990 WHERE channel_id='c4_late_ch_001'");
        db.update("UPDATE ux_trade_reconcile_cursor SET last_id='' WHERE mode='LEGACY' AND partition_id=0");
        audit.sweep(source, 0, 200);
        assertEquals(
            "RESOLVED",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='RECEIPT_AMOUNT_MISMATCH'", String.class, r)
        );
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='REFUND_TASK_MISMATCH'", String.class, r)
        );

        // Now fix refund task to 990: REFUND_TASK_MISMATCH may resolve and become WAITING.
        db.update("UPDATE ux_refund SET amount_cents=990 WHERE channel_id='c4_late_ch_001'");
        db.update("UPDATE ux_trade_reconcile_cursor SET last_id='' WHERE mode='LEGACY' AND partition_id=0");
        audit.sweep(source, 0, 200);
        assertEquals(
            "RESOLVED",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='REFUND_TASK_MISMATCH'", String.class, r)
        );
        assertEquals(
            "WAITING",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='REFUND_PENDING_c4_late_ch_001'", String.class, r)
        );
    }

    @Test
    void c5PostCommitAuditFailureDoesNotRecordRolledBack() {
        String r = order(1);
        db.update("DELETE FROM ux_close_task WHERE request_id=?", r);
        // Reject ONLY setting CLOSE_TASK_MISSING to REPAIR_PENDING (simulating post-commit audit update failure).
        db.execute(
            "ALTER TABLE ux_trade_reconcile_issue ADD CONSTRAINT chk_reject_c5_pending "
                + "CHECK (NOT (kind='CLOSE_TASK_MISSING' AND status='REPAIR_PENDING'))"
        );

        assertEquals(1, audit.sweep(source, 0, 200));
        // Business repair transaction DID commit.
        assertEquals(1, count("ux_close_task"));
        String errCode = db.queryForObject(
            "SELECT error_code FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='CLOSE_TASK_MISSING'",
            String.class,
            r
        );
        assertNotNull(errCode);
        assertFalse(errCode.startsWith("ROLLED_BACK:"), "Committed repair must not be marked rolled back, got: " + errCode);
        assertEquals(
            "ERROR",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='CLOSE_TASK_MISSING'", String.class, r)
        );
        assertEquals(
            "",
            db.queryForObject("SELECT last_id FROM ux_trade_reconcile_cursor WHERE mode='LEGACY' AND partition_id=0", String.class)
        );

        // Lift audit constraint and re-check: close task stays 1 (not duplicated), issue resolves cleanly.
        db.execute("ALTER TABLE ux_trade_reconcile_issue DROP CONSTRAINT chk_reject_c5_pending");
        audit.sweep(source, 0, 200);
        assertEquals(1, count("ux_close_task"));
        assertEquals(
            "RESOLVED",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='CLOSE_TASK_MISSING'", String.class, r)
        );
    }

    @Test
    void d1PaymentAmountConflictRejectsCallbackInEitherOrder() {
        // Order A: reconcile first, then callback.
        String r1 = order(1);
        String p1 = (String) payments.create(1, r1).get("id");
        db.update("UPDATE ux_payment SET amount_cents=991 WHERE id=?", p1);

        scan();
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='PAYMENT_AMOUNT_MISMATCH'", String.class, r1)
        );
        Problem err1 = assertThrows(Problem.class, () -> payments.received(1, p1, "d1_conflict_001", 991));
        assertEquals("PAYMENT_AMOUNT_MISMATCH", err1.code);
        assertEquals("PENDING_CONFIRM", trading.order(1, r1).get("state"));
        assertEquals("OPEN", payments.get(1, p1).get("state"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_payment_receipt WHERE payment_id=?", Integer.class, p1));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_refund WHERE payment_id=?", Integer.class, p1));
        assertEquals(0, count("ux_sandbox_refund"));

        // Order B: callback first, then reconcile.
        String r2 = order(2);
        String p2 = (String) payments.create(2, r2).get("id");
        db.update("UPDATE ux_payment SET amount_cents=991 WHERE id=?", p2);

        Problem err2 = assertThrows(Problem.class, () -> payments.received(2, p2, "d1_conflict_002", 991));
        assertEquals("PAYMENT_AMOUNT_MISMATCH", err2.code);
        assertEquals("PENDING_CONFIRM", trading.order(2, r2).get("state"));
        assertEquals("OPEN", payments.get(2, p2).get("state"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_payment_receipt WHERE payment_id=?", Integer.class, p2));
        scan();
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='PAYMENT_AMOUNT_MISMATCH'", String.class, r2)
        );

        // Control: normal matching callback and duplicate replay still succeed once.
        String r3 = order(3);
        String p3 = (String) payments.create(3, r3).get("id");
        assertEquals("APPLIED", payments.received(3, p3, "d1_normal_003", 990).get("outcome"));
        assertEquals("APPLIED", payments.received(3, p3, "d1_normal_003", 990).get("outcome"));
        assertEquals("CONFIRMED", trading.order(3, r3).get("state"));
        assertEquals("PAID", payments.get(3, p3).get("state"));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_payment_receipt WHERE payment_id=?", Integer.class, p3));
    }

    @Test
    void d2PaymentOwnerMismatchBlocksRefundInEitherOrderAndConvergesAfterRepair() {
        // Order A: reconcile first, then refunds().
        String r1 = order(2);
        String p1 = (String) payments.create(2, r1).get("id");
        trading.transition(2, r1, "cancel");
        payments.received(2, p1, "d2_owner_bad_001", 990);
        db.update("UPDATE ux_payment SET user_id=222 WHERE id=?", p1);

        scan();
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='PAYMENT_USER_MISMATCH'", String.class, r1)
        );
        assertEquals(
            0,
            db.queryForObject(
                "SELECT COUNT(*) FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='REFUND_PENDING_d2_owner_bad_001' AND status='WAITING'",
                Integer.class,
                r1
            )
        );
        payments.refunds();
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_refund WHERE channel_id='d2_owner_bad_001'", Integer.class));
        assertNull(db.queryForMap("SELECT done_at FROM ux_refund WHERE channel_id='d2_owner_bad_001'").get("done_at"));
        assertEquals("REFUND_PENDING", db.queryForObject("SELECT outcome FROM ux_payment_receipt WHERE channel_id='d2_owner_bad_001'", String.class));

        // Order B: refunds() directly first (without reconciling first), plus direct providerRefund().
        String r2 = order(3);
        String p2 = (String) payments.create(3, r2).get("id");
        trading.transition(3, r2, "cancel");
        payments.received(3, p2, "d2_owner_bad_002", 990);
        db.update("UPDATE ux_payment SET user_id=333 WHERE id=?", p2);

        payments.refunds();
        assertThrows(Problem.class, () -> payments.providerRefund("d2_owner_bad_002", 990));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_refund WHERE channel_id='d2_owner_bad_002'", Integer.class));
        assertNull(db.queryForMap("SELECT done_at FROM ux_refund WHERE channel_id='d2_owner_bad_002'").get("done_at"));
        assertEquals("REFUND_PENDING", db.queryForObject("SELECT outcome FROM ux_payment_receipt WHERE channel_id='d2_owner_bad_002'", String.class));
        scan();
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='PAYMENT_USER_MISMATCH'", String.class, r2)
        );
        assertEquals(
            0,
            db.queryForObject(
                "SELECT COUNT(*) FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='REFUND_PENDING_d2_owner_bad_002' AND status='WAITING'",
                Integer.class,
                r2
            )
        );

        // Repair ownership on p1 and retry original channel: exactly one sandbox refund completes cleanly.
        db.update("UPDATE ux_payment SET user_id=2 WHERE id=?", p1);
        db.update("UPDATE ux_refund SET next_at=CURRENT_TIMESTAMP(3) WHERE channel_id='d2_owner_bad_001'");
        payments.refunds();
        payments.refunds();
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_refund WHERE channel_id='d2_owner_bad_001'", Integer.class));
        assertNotNull(db.queryForMap("SELECT done_at FROM ux_refund WHERE channel_id='d2_owner_bad_001'").get("done_at"));
        assertEquals("REFUNDED", db.queryForObject("SELECT outcome FROM ux_payment_receipt WHERE channel_id='d2_owner_bad_001'", String.class));
        assertEquals("REFUNDED", payments.get(2, p1).get("state"));
    }

    @Test
    void d2OrderOwnerMismatchAloneIsReportedManualAndBlocksWaitingAndConvergesAfterRepair() {
        String r = order(1);
        String p = (String) payments.create(1, r).get("id");
        trading.transition(1, r, "cancel");
        payments.received(1, p, "d2_order_bad_001", 990);
        // Only mutate ux_order.user_id while keeping request and payment user_id = 1.
        db.update("UPDATE ux_order SET user_id=999 WHERE request_id=?", r);

        scan();
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='PAYMENT_USER_MISMATCH'", String.class, r)
        );
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='REFUND_TASK_MISMATCH'", String.class, r)
        );
        assertEquals(
            0,
            db.queryForObject(
                "SELECT COUNT(*) FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='REFUND_PENDING_d2_order_bad_001' AND status='WAITING'",
                Integer.class,
                r
            )
        );
        payments.refunds();
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_refund WHERE channel_id='d2_order_bad_001'", Integer.class));
        assertNull(db.queryForMap("SELECT done_at FROM ux_refund WHERE channel_id='d2_order_bad_001'").get("done_at"));

        // Restore missing-task case too: no refund task may be recreated while order owner mismatches.
        db.update("DELETE FROM ux_refund WHERE channel_id='d2_order_bad_001'");
        db.update("UPDATE ux_trade_reconcile_cursor SET last_id='' WHERE mode='LEGACY' AND partition_id=0");
        audit.sweep(source, 0, 200);
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_refund WHERE channel_id='d2_order_bad_001'", Integer.class));

        // Repair order ownership back to 1 and retry original channel: exactly one sandbox refund.
        db.update("UPDATE ux_order SET user_id=1 WHERE request_id=?", r);
        db.update("UPDATE ux_trade_reconcile_cursor SET last_id='' WHERE mode='LEGACY' AND partition_id=0");
        audit.sweep(source, 0, 200);
        audit.sweep(source, 0, 200);
        payments.refunds();
        payments.refunds();
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_refund WHERE channel_id='d2_order_bad_001'", Integer.class));
        assertEquals("REFUNDED", db.queryForObject("SELECT outcome FROM ux_payment_receipt WHERE channel_id='d2_order_bad_001'", String.class));
    }

    @Test
    void actualProcessCrashAfterOrderCommitIsRecovered(@TempDir Path temp) throws Exception {
        String url = "jdbc:h2:file:" + temp.resolve("crash").toString().replace('\\', '/') + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        connect(url, true);
        seed();
        var r = accept(1);
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        // Sharding profile exceeds Windows command-line limits. Resolve classpath through a manifest JAR.
        var manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue(
            "Class-Path",
            Arrays.stream(cp.split(Pattern.quote(File.pathSeparator)))
                .map(p -> Path.of(p).toUri().toASCIIString())
                .collect(Collectors.joining(" "))
        );
        Path classpathJar = temp.resolve("child-classpath.jar");
        try (var jar = new JarOutputStream(Files.newOutputStream(classpathJar), manifest)) {}
        String javaExecutable = System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java";
        var child = new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", javaExecutable).toString(),
            "-cp",
            classpathJar.toString(),
            CrashAfterCommit.class.getName(),
            url,
            r.id()
        ).redirectErrorStream(true).redirectOutput(temp.resolve("child.log").toFile()).start();
        try {
            assertTrue(child.waitFor(30, TimeUnit.SECONDS));
            assertEquals(91, child.exitValue(), Files.readString(temp.resolve("child.log")));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }
        connect(url, false);
        scan();
        trading.process(event(r));
        assertEquals(1, count("ux_order"));
        assertEquals(9, db.queryForObject("SELECT available FROM ux_activity", Integer.class));
        valid();
    }

    public static class CrashAfterCommit {
        public static void main(String[] args) {
            var ds = data(args[0]);
            var db = new JdbcTemplate(ds);
            var trading = new Trading(db, new Transactions(new DataSourceTransactionManager(ds)));
            ReflectionTestUtils.setField(trading, "closeTasks", new CloseTasks(db));
            var event = db.queryForObject(
                "SELECT * FROM ux_outbox WHERE request_id=?",
                (r, n) -> new Trading.Event(1, r.getString("id"), args[1], 1),
                args[1]
            );
            trading.process(event);
            Runtime.getRuntime().halt(91);
        }
    }
}
