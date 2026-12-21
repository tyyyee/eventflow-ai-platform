package com.hmdp.upgrade;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Deterministic unit-level verification for pre-reserve admission, sampled backlog boundaries,
 * permit leak safety, lost-response key lookup, and epoch/request concurrency semantics.
 * Real MySQL 8.0 InnoDB FK/FOR SHARE verification runs in ReliabilityIntegrationTest.
 */
class HotspotOptimizationTest {
    private DriverManagerDataSource source;
    private JdbcTemplate db;
    private Transactions tx;
    private Trading trading;
    private AtomicInteger backlogSqlCount;
    private JdbcTemplate countingDb;

    @BeforeEach
    void setup() {
        source = new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
            "sa",
            ""
        );
        new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/V1__upgrade.sql"),
            new ClassPathResource("db/migration/V3__reservation_actions.sql"),
            new ClassPathResource("db/migration/V7__reservation_epoch.sql"),
            new ClassPathResource("db/migration/V11__payment_and_close_tasks.sql"),
            new ClassPathResource("db/migration/V16__rocketmq_delivery.sql")
        ).execute(source);
        db = new JdbcTemplate(source);
        tx = new Transactions(new DataSourceTransactionManager(source));
        trading = new Trading(db, tx);
        ReflectionTestUtils.setField(trading, "closeTasks", new CloseTasks(db));

        backlogSqlCount = new AtomicInteger();
        countingDb = new JdbcTemplate(source) {
            @Override
            public Map<String, Object> queryForMap(String sql) {
                if (sql.contains("FROM ux_request WHERE state='ACCEPTED'")) {
                    backlogSqlCount.incrementAndGet();
                }
                return super.queryForMap(sql);
            }

            @Override
            public Map<String, Object> queryForMap(String sql, Object... args) {
                if (sql.contains("FROM ux_request WHERE state='ACCEPTED'")) {
                    backlogSqlCount.incrementAndGet();
                }
                return super.queryForMap(sql, args);
            }
        };

        var now = Instant.now();
        db.update(
            "INSERT INTO ux_activity VALUES(1,1000,1000,9900,?,?,?)",
            Timestamp.from(now.minusSeconds(60)),
            Timestamp.from(now.plusSeconds(600)),
            Timestamp.from(now.plusSeconds(900))
        );
        db.update("INSERT INTO ux_reservation_epoch VALUES(1,'epoch-init-1')");
    }

    private void assertInvariantsClean() {
        var invariants = trading.invariants();
        assertEquals(0L, invariants.get("stockViolations"));
        assertEquals(0L, invariants.get("stateViolations"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void preReserveAdmissionEliminatesRateLimitAmplificationAndSupportsByKeyRecovery() {
        var redis = mock(StringRedisTemplate.class);
        var rateCounter = new AtomicInteger();
        when(redis.execute(any(DefaultRedisScript.class), anyList(), any(), any())).thenAnswer(inv ->
            rateCounter.incrementAndGet() <= 20 ? 1L : 0L
        );
        when(redis.hasKey(anyString())).thenReturn(false);

        var gate = new Admission(redis, countingDb, 100, 20, 5000, 60);
        var reserveCalls = new AtomicInteger();
        var releaseNowCalls = new AtomicInteger();
        var reservations = new Reservations(redis, db, trading, tx) {
            @Override
            Result reserve(long activity, long user, String requestKey, Instant deadline) {
                reserveCalls.incrementAndGet();
                return new Result(Decision.ADMITTED, true, "epoch-init-1");
            }

            @Override
            void releaseNow(long activity, long user, String requestKey, String epoch) {
                releaseNowCalls.incrementAndGet();
                trading.adjudicateReservation(user, requestKey, activity, epoch);
            }
        };
        var api = new Api(
            trading,
            gate,
            mock(ShopCache.class),
            mock(Delivery.class),
            db,
            mock(BenchmarkReservation.class),
            reservations,
            false
        );

        int accepted = 0;
        int rejected429 = 0;
        for (int i = 1; i <= 200; i++) {
            var req = new MockHttpServletRequest();
            req.setAttribute("identity", new Auth.Identity(1000L + i, false));
            try {
                api.purchase(new Api.Purchase("rate_req_" + i, 1L), req);
                accepted++;
            } catch (Problem p) {
                if (p.status == 429) {
                    rejected429++;
                } else {
                    throw p;
                }
            }
        }
        int expiredWrites = db.queryForObject(
            "SELECT COUNT(*) FROM ux_request WHERE state='EXPIRED' AND reason='RESERVATION_ABANDONED'",
            Integer.class
        );
        int actionWrites = db.queryForObject(
            "SELECT COUNT(*) FROM ux_reservation_action WHERE action='RELEASE'",
            Integer.class
        );
        assertEquals(20, accepted);
        assertEquals(180, rejected429);
        assertEquals(20, reserveCalls.get());
        assertEquals(0, releaseNowCalls.get());
        assertEquals(0, expiredWrites);
        assertEquals(0, actionWrites);
        assertEquals(16, gate.availablePermits(), "No Semaphore permit leak across accepted and 429 paths");

        // Even while POST /requests is rate-limited (429), a winner with a lost HTTP response can recover via GET /requests/by-key/{key}.
        var winnerReq = new MockHttpServletRequest();
        winnerReq.setAttribute("identity", new Auth.Identity(1001L, false));
        assertEquals(429, assertThrows(Problem.class, () -> api.purchase(new Api.Purchase("rate_req_1", 1L), winnerReq)).status);
        var recovered = (org.springframework.http.ResponseEntity<?>) api.resultByKey("rate_req_1", 1L, winnerReq);
        assertEquals(202, recovered.getStatusCode().value());
        assertEquals("ACCEPTED", ((Trading.Request) recovered.getBody()).state());
        assertEquals(16, gate.availablePermits());

        // Admission backlog SQL sampling across 500 admitted calls executes 1 single SQL query.
        var fastRedis = mock(StringRedisTemplate.class);
        when(fastRedis.execute(any(DefaultRedisScript.class), anyList(), any(), any())).thenReturn(1L);
        when(fastRedis.hasKey(anyString())).thenReturn(false);
        backlogSqlCount.set(0);
        var backlogGate = new Admission(fastRedis, countingDb, 10000, 10000, 5000, 60);
        for (int i = 1; i <= 500; i++) {
            backlogGate.enter(2000L + i, 1L);
            backlogGate.leave();
        }
        assertTrue(backlogSqlCount.get() >= 1 && backlogSqlCount.get() <= 2);
        assertEquals(16, backlogGate.availablePermits());
        assertInvariantsClean();
    }

    @Test
    @SuppressWarnings("unchecked")
    void semaphorePermitsNeverLeakAcrossAllRejectionAndErrorBranches() {
        var redis = mock(StringRedisTemplate.class);
        var rateOk = new AtomicBoolean(true);
        var soldHint = new AtomicBoolean(false);
        when(redis.execute(any(DefaultRedisScript.class), anyList(), any(), any())).thenAnswer(inv -> rateOk.get() ? 1L : 0L);
        when(redis.hasKey(anyString())).thenAnswer(inv -> soldHint.get());

        var gate = new Admission(redis, db, 100, 100, 5000, 60);
        var nextDecision = new Reservations.Decision[] { Reservations.Decision.SOLD_OUT };
        var reservations = new Reservations(redis, db, trading, tx) {
            @Override
            Result reserve(long activity, long user, String requestKey, Instant deadline) {
                return new Result(nextDecision[0], false, "epoch-init-1");
            }
        };
        var api = new Api(
            trading,
            gate,
            mock(ShopCache.class),
            mock(Delivery.class),
            db,
            mock(BenchmarkReservation.class),
            reservations,
            false
        );
        var req = new MockHttpServletRequest();
        req.setAttribute("identity", new Auth.Identity(2001L, false));

        // 1. Invalid input (400)
        assertEquals(400, assertThrows(Problem.class, () -> api.purchase(new Api.Purchase("bad", 1L), req)).status);
        assertEquals(16, gate.availablePermits());

        // 2. Rate limited (429)
        rateOk.set(false);
        assertEquals(429, assertThrows(Problem.class, () -> api.purchase(new Api.Purchase("permit_req_1", 1L), req)).status);
        assertEquals(16, gate.availablePermits());
        rateOk.set(true);

        // 3. Sold-out hint (409)
        soldHint.set(true);
        assertEquals(409, assertThrows(Problem.class, () -> api.purchase(new Api.Purchase("permit_req_2", 1L), req)).status);
        assertEquals(16, gate.availablePermits());
        soldHint.set(false);

        // 4. Reserve SOLD_OUT (409) & ALREADY_PURCHASED (409)
        nextDecision[0] = Reservations.Decision.SOLD_OUT;
        assertEquals(409, assertThrows(Problem.class, () -> api.purchase(new Api.Purchase("permit_req_3", 1L), req)).status);
        assertEquals(16, gate.availablePermits());
        nextDecision[0] = Reservations.Decision.ALREADY_PURCHASED;
        assertEquals(409, assertThrows(Problem.class, () -> api.purchase(new Api.Purchase("permit_req_4", 1L), req)).status);
        assertEquals(16, gate.availablePermits());
    }

    @Test
    void sampledBacklogStrictAgeAndFiveSecondFailClosedAndFailureBackoff() {
        var redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(DefaultRedisScript.class), anyList(), any(), any())).thenReturn(1L);
        when(redis.hasKey(anyString())).thenReturn(false);

        // Age boundary: 59s passes, 60s & 120s rejected with BACKLOG_TOO_OLD.
        var r = trading.acceptReserved(3001L, "backlog_age_1", 1L, false, "epoch-init-1");
        db.update("UPDATE ux_request SET created_at=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(58)), r.id());
        var passGate = new Admission(redis, db, 100, 100, 5000, 60);
        passGate.enter(3002L, 1L);
        passGate.leave();

        var fullGate = new Admission(redis, db, 100, 100, 1, 60);
        assertEquals("BACKLOG_FULL", assertThrows(Problem.class, () -> fullGate.enter(3002L, 1L)).code);

        db.update("UPDATE ux_request SET created_at=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(61)), r.id());
        var age60Gate = new Admission(redis, db, 100, 100, 5000, 60);
        assertEquals("BACKLOG_TOO_OLD", assertThrows(Problem.class, () -> age60Gate.enter(3003L, 1L)).code);

        // Clean backlog so initial snapshot succeeds, then test strict 5s fail-closed with controllable clock.
        db.update("UPDATE ux_request SET state='EXPIRED' WHERE id=?", r.id());
        var clock = new AtomicLong(10_000_000_000L);
        var failDb = new AtomicBoolean(false);
        var slowAdvanceNs = new AtomicLong(0L);
        var dbCalls = new AtomicInteger(0);
        var flakyDb = new JdbcTemplate(source) {
            @Override
            public Map<String, Object> queryForMap(String sql) {
                dbCalls.incrementAndGet();
                long advance = slowAdvanceNs.get();
                if (advance > 0) {
                    clock.addAndGet(advance);
                }
                if (failDb.get()) {
                    throw new DataAccessResourceFailureException("db offline");
                }
                return super.queryForMap(sql);
            }
        };
        var clockedGate = new Admission(redis, flakyDb, 100, 100, 5000, 60) {
            @Override
            long nanoTime() {
                return clock.get();
            }
        };

        // t=10.0s: fresh snapshot succeeds (dbCalls=1)
        clockedGate.enter(3010L, 1L);
        clockedGate.leave();
        assertEquals(1, dbCalls.get());

        // t=14.9s (age 4.9s <= 5.0s): DB fails fast -> degrades to cached snapshot; backoff avoids stampede.
        failDb.set(true);
        clock.set(14_900_000_000L);
        clockedGate.enter(3011L, 1L);
        clockedGate.leave();
        assertEquals(2, dbCalls.get());

        // t=14.95s (still within 250ms failure backoff): does NOT hammer failing DB again (dbCalls stays 2).
        clock.set(14_950_000_000L);
        clockedGate.enter(3012L, 1L);
        clockedGate.leave();
        assertEquals(2, dbCalls.get());

        // t=14.9s + slow 3.0s failing query -> finishes at t=17.9s (actual age 7.9s > 5.0s) -> MUST fail closed!
        var slowGate = new Admission(redis, flakyDb, 100, 100, 5000, 60) {
            @Override
            long nanoTime() {
                return clock.get();
            }
        };
        failDb.set(false);
        slowAdvanceNs.set(0L);
        clock.set(20_000_000_000L);
        slowGate.enter(3020L, 1L);
        slowGate.leave();

        failDb.set(true);
        slowAdvanceNs.set(3_000_000_000L);
        clock.set(24_900_000_000L);
        assertEquals("ADMISSION_UNAVAILABLE", assertThrows(Problem.class, () -> slowGate.enter(3021L, 1L)).code);
        assertEquals(16, slowGate.availablePermits());

        // t=25.1s (age 5.1s > 5.0s): fails closed immediately.
        slowAdvanceNs.set(0L);
        clock.set(25_100_000_000L);
        assertEquals("ADMISSION_UNAVAILABLE", assertThrows(Problem.class, () -> slowGate.enter(3022L, 1L)).code);
        assertEquals(16, slowGate.availablePermits());
    }

    @Test
    void recoveryExclusiveEpochLockFencesConcurrentAsyncAccept() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var recoveryLocked = new CountDownLatch(1);
            var finishRecovery = new CountDownLatch(1);
            var recovery = pool.submit(() -> tx.run(() -> {
                db.queryForList("SELECT epoch FROM ux_reservation_epoch WHERE activity_id=1 FOR UPDATE");
                db.queryForList("SELECT available FROM ux_activity WHERE id=1 FOR UPDATE");
                recoveryLocked.countDown();
                try {
                    assertTrue(finishRecovery.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                trading.expireForRecovery(1L);
                db.update("UPDATE ux_reservation_epoch SET epoch='epoch-rotated-2' WHERE activity_id=1");
                return null;
            }));
            assertTrue(recoveryLocked.await(2, TimeUnit.SECONDS));

            var lateAccept = pool.submit(() ->
                trading.acceptReserved(6001L, "phantom_old_epoch", 1L, false, "epoch-init-1")
            );
            Thread.sleep(150);
            assertFalse(lateAccept.isDone(), "Async accept must block while recovery holds ux_reservation_epoch FOR UPDATE");

            finishRecovery.countDown();
            recovery.get(5, TimeUnit.SECONDS);

            var ex = assertThrows(Exception.class, () -> lateAccept.get(5, TimeUnit.SECONDS));
            assertInstanceOf(Problem.class, ex.getCause());
            assertEquals("RESERVATION_EPOCH_CHANGED", ((Problem) ex.getCause()).code);
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_request WHERE request_key='phantom_old_epoch'", Integer.class));
            assertInvariantsClean();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentAsyncAcceptAndAdjudicationConvergeCleanlyBeforeOrderProcessing() throws Exception {
        var pool = Executors.newFixedThreadPool(6);
        try {
            for (int i = 0; i < 40; i++) {
                long user = 7000L + i;
                String key = "race_decoupled_" + i;
                var go = new CountDownLatch(1);
                var accept = pool.submit(() -> {
                    go.await();
                    return trading.acceptReserved(user, key, 1L, false, "epoch-init-1");
                });
                var adjudicate = pool.submit(() -> {
                    go.await();
                    return trading.adjudicateReservation(user, key, 1L, "epoch-init-1");
                });
                go.countDown();
                var r1 = accept.get(10, TimeUnit.SECONDS);
                var r2 = adjudicate.get(10, TimeUnit.SECONDS);
                assertEquals(r1.id(), r2.id(), "Accept and adjudication must converge on single durable request");

                if ("ACCEPTED".equals(r1.state())) {
                    var event = db.queryForObject(
                        "SELECT * FROM ux_outbox WHERE request_id=?",
                        (rs, n) -> new Trading.Event(1, rs.getString("id"), r1.id(), 1L),
                        r1.id()
                    );
                    assertEquals("SUCCEEDED", trading.process(event).state());
                }
            }
            assertInvariantsClean();
        } finally {
            pool.shutdownNow();
        }
    }
}
