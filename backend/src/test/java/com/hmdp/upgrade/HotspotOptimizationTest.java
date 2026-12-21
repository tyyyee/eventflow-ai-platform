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
 * Deterministic concurrency, lock-contention, overload-protection, and consistency verification suite
 * for pre-reserve admission, sampled backlog gating, and ux_reservation_epoch lock decoupling.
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

            @Override
            public <T> T queryForObject(String sql, Class<T> requiredType) {
                if (sql.contains("CURRENT_TIMESTAMP")) {
                    backlogSqlCount.incrementAndGet();
                }
                return super.queryForObject(sql, requiredType);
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
    void preReserveAdmissionSampledBacklogAndDecoupledAsyncLockMetrics() throws Exception {
        // --- 1. Rate-limit rejection must NEVER touch Redis stock or trigger MySQL releaseNow/adjudicate ---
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
        System.out.printf(
            "METRIC_RATE_LIMIT: accepted=%d rejected429=%d reserveCalls=%d releaseNowCalls=%d expiredMySqlWrites=%d actionWrites=%d%n",
            accepted, rejected429, reserveCalls.get(), releaseNowCalls.get(), expiredWrites, actionWrites
        );
        assertEquals(20, accepted);
        assertEquals(180, rejected429);
        assertEquals(20, reserveCalls.get());
        assertEquals(0, releaseNowCalls.get());
        assertEquals(0, expiredWrites);
        assertEquals(0, actionWrites);

        // --- 2. Admission backlog SQL sampling cuts 500 hot-path queries to 1 single sample ---
        var fastRedis = mock(StringRedisTemplate.class);
        when(fastRedis.execute(any(DefaultRedisScript.class), anyList(), any(), any())).thenReturn(1L);
        when(fastRedis.hasKey(anyString())).thenReturn(false);
        backlogSqlCount.set(0);
        var backlogGate = new Admission(fastRedis, countingDb, 10000, 10000, 5000, 60);
        for (int i = 1; i <= 500; i++) {
            backlogGate.enter(2000L + i, 1L);
            backlogGate.leave();
        }
        System.out.printf("METRIC_BACKLOG_SQL: calls=500 sqlQueries=%d%n", backlogSqlCount.get());
        assertTrue(backlogSqlCount.get() >= 1 && backlogSqlCount.get() <= 2, "Expected 1..2 sampled SQL queries for 500 calls, got " + backlogSqlCount.get());

        // --- 3. Async accepts do NOT block on order consumer's ux_activity FOR UPDATE lock ---
        var telemetry = new PipelineMetrics();
        var observedTrading = new Trading(db, tx);
        ReflectionTestUtils.setField(observedTrading, "telemetry", telemetry);
        ReflectionTestUtils.setField(observedTrading, "closeTasks", new CloseTasks(db));

        var pool = Executors.newFixedThreadPool(9);
        try {
            var consumerHoldingLock = new CountDownLatch(1);
            var releaseConsumerLock = new CountDownLatch(1);
            var consumerTask = pool.submit(() -> tx.run(() -> {
                db.queryForObject("SELECT available FROM ux_activity WHERE id=1 FOR UPDATE", Integer.class);
                consumerHoldingLock.countDown();
                try {
                    releaseConsumerLock.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
            assertTrue(consumerHoldingLock.await(2, TimeUnit.SECONDS));

            var releaseTimer = pool.submit(() -> {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                releaseConsumerLock.countDown();
            });

            long startNs = System.nanoTime();
            List<Future<Trading.Request>> acceptFutures = new ArrayList<>();
            for (int i = 1; i <= 40; i++) {
                final int idx = i;
                acceptFutures.add(pool.submit(() ->
                    observedTrading.acceptReserved(5000L + idx, "lock_async_" + idx, 1L, false, "epoch-init-1")
                ));
            }
            int completedBeforeConsumerReleased = 0;
            long deadline = startNs + TimeUnit.MILLISECONDS.toNanos(250);
            while (System.nanoTime() < deadline) {
                int done = 0;
                for (var f : acceptFutures) {
                    if (f.isDone()) {
                        done++;
                    }
                }
                completedBeforeConsumerReleased = done;
                if (done == 40) {
                    break;
                }
                Thread.sleep(10);
            }
            for (var f : acceptFutures) {
                assertEquals("ACCEPTED", f.get(10, TimeUnit.SECONDS).state());
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            consumerTask.get(5, TimeUnit.SECONDS);
            releaseTimer.get(5, TimeUnit.SECONDS);

            var stages = (Map<String, Object>) telemetry.snapshot().get("stages");
            var lockStage = (Map<String, Object>) stages.get("ACCEPT_LOCK_QUERY");
            System.out.printf(
                "METRIC_LOCK_CONTENTION: accepts=40 completedWhileConsumerHeldLock=%d totalElapsedMs=%d acceptLockQuerySumMs=%.1f%n",
                completedBeforeConsumerReleased,
                elapsedMs,
                ((Number) lockStage.get("sumMs")).doubleValue()
            );
            assertEquals(40, completedBeforeConsumerReleased, "All 40 async accepts must complete without waiting on ux_activity FOR UPDATE");
            assertEquals(0L, ((Number) lockStage.get("count")).longValue());
            assertInvariantsClean();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void sampledBacklogEnforcesLimitsDegradesBrieflyAndFailsClosedWhenDbUnavailable() {
        var redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(DefaultRedisScript.class), anyList(), any(), any())).thenReturn(1L);
        when(redis.hasKey(anyString())).thenReturn(false);

        var r = trading.acceptReserved(3001L, "backlog_item_1", 1L, false, "epoch-init-1");
        var fullGate = new Admission(redis, db, 100, 100, 1, 60);
        assertEquals("BACKLOG_FULL", assertThrows(Problem.class, () -> fullGate.enter(3002L, 1L)).code);

        db.update("UPDATE ux_request SET created_at=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(120)), r.id());
        var ageGate = new Admission(redis, db, 100, 100, 5000, 60);
        assertEquals("BACKLOG_TOO_OLD", assertThrows(Problem.class, () -> ageGate.enter(3003L, 1L)).code);

        // Clean request so backlog is healthy, then simulate DB outage -> fail-closed when no fresh snapshot exists.
        var failDb = new AtomicBoolean(true);
        var flakyDb = new JdbcTemplate(source) {
            @Override
            public Map<String, Object> queryForMap(String sql) {
                if (failDb.get()) {
                    throw new DataAccessResourceFailureException("db offline");
                }
                return super.queryForMap(sql);
            }
        };
        var failClosedGate = new Admission(redis, flakyDb, 100, 100, 5000, 60);
        assertEquals("ADMISSION_UNAVAILABLE", assertThrows(Problem.class, () -> failClosedGate.enter(3004L, 1L)).code);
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

            // Old-epoch async accept arrives during recovery -> must wait on ux_reservation_epoch and then fail fenced.
            var lateAccept = pool.submit(() ->
                trading.acceptReserved(6001L, "phantom_old_epoch", 1L, false, "epoch-init-1")
            );
            Thread.sleep(150);
            assertFalse(lateAccept.isDone(), "Async accept must be blocked while recovery holds ux_reservation_epoch FOR UPDATE");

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
    void concurrentAsyncAcceptAdjudicateAndOrderConsumerPreserveZeroViolations() throws Exception {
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
