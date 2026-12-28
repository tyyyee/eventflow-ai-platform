package com.eventflow;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Reproducible real-MySQL + real-Redis M1 acceptance suite covering B1 (V23 migration),
 * B2 (100-thread barrier), B4 (revoke vs charge races), B5 (all 8 crash boundaries),
 * B6 (UNKNOWN/REVIEW/mismatch), B7 (1,000 mandates -> exact 100 normal releases),
 * and B8 (V22 vs V23 normal order SQL count & lock/throughput/P95 comparison).
 * Run via backend/scripts/verify-m1.ps1.
 */
@EnabledIfEnvironmentVariable(named = "M1_VERIFY", matches = "true")
class M1AcceptanceVerificationTest {

    private static Map<String, Integer> checksums(Flyway flyway) {
        var map = new LinkedHashMap<String, Integer>();
        for (MigrationInfo info : flyway.info().applied()) {
            map.put(info.getVersion().getVersion(), info.getChecksum());
        }
        return map;
    }

    private static StringRedisTemplate connectRedis() {
        String host = System.getenv().getOrDefault("REDIS_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv("REDIS_PORT"));
        int dbIndex = Integer.parseInt(System.getenv().getOrDefault("UPGRADE_TEST_REDIS_DB", "13"));
        String pass = System.getenv("UPGRADE_REDIS_PASSWORD");
        var cfg = new RedisStandaloneConfiguration(host, port);
        cfg.setDatabase(dbIndex);
        if (pass != null && !pass.isEmpty()) {
            cfg.setPassword(pass);
        }
        var factory = new LettuceConnectionFactory(cfg);
        factory.afterPropertiesSet();
        var tpl = new StringRedisTemplate(factory);
        tpl.afterPropertiesSet();
        return tpl;
    }

    private static final class Stack implements AutoCloseable {
        final com.zaxxer.hikari.HikariDataSource rawDs;
        final List<String> sqlLog = Collections.synchronizedList(new ArrayList<>());
        final JdbcTemplate db;
        final Transactions tx;
        final Trading trading;
        final Payments payments;
        final MandateLedger ledger;
        final Reservations reservations;
        final Admission admission;
        final TradeMandates mandates;
        final Waitlists waitlists;
        final PipelineMetrics metrics = new PipelineMetrics();

        Stack(String jdbcUrl, String user, String pass, StringRedisTemplate redis, boolean recordSql) {
            var cfg = new com.zaxxer.hikari.HikariConfig();
            cfg.setJdbcUrl(jdbcUrl);
            cfg.setUsername(user);
            cfg.setPassword(pass);
            cfg.setMaximumPoolSize(32);
            cfg.setConnectionTimeout(15000);
            rawDs = new com.zaxxer.hikari.HikariDataSource(cfg);
            var ds = recordSql ? TradeMandatesTest.spyDataSource(rawDs, sqlLog) : rawDs;
            db = new JdbcTemplate(ds);
            tx = new Transactions(new DataSourceTransactionManager(ds));
            trading = new Trading(db, tx);
            ReflectionTestUtils.setField(trading, "closeTasks", new CloseTasks(db));
            ReflectionTestUtils.setField(trading, "telemetry", metrics);
            payments = new Payments(db, tx, trading);
            ledger = new MandateLedger(db);
            reservations = new Reservations(redis, db, trading, tx);
            ReflectionTestUtils.setField(reservations, "telemetry", metrics);
            admission = new Admission(redis, db, 1000, 1000, 50000, 600);
            mandates = new TradeMandates(db, tx, trading, reservations, admission, payments, ledger);
            mandates.configure(true, false, true, 30, 10);
            waitlists = new Waitlists(db, tx, reservations, admission, trading, false);
            ReflectionTestUtils.setField(waitlists, "tradeMandates", mandates);
        }

        @Override
        public void close() {
            rawDs.close();
        }
    }

    private static void flushRedisKeys(StringRedisTemplate redis, long... activityIds) {
        for (long id : activityIds) {
            redis.delete(List.of(
                "ux:reserve:{" + id + "}:stock",
                "ux:reserve:{" + id + "}:users",
                "ux:reserve:{" + id + "}:requests",
                "ux:reserve:{" + id + "}:pending",
                "ux:reserve:{" + id + "}:epoch",
                "ux:sold:{" + id + "}"
            ));
        }
    }

    private static void seedActivity(Stack s, StringRedisTemplate redis, long activityId, int capacity, int priceCents, long durationSeconds) {
        Instant now = Instant.now();
        s.db.update(
            "INSERT INTO ux_activity(id,capacity,available,price_cents,starts_at,ends_at,process_until) VALUES(?,?,?,?,?,?,?)",
            activityId, capacity, capacity, priceCents,
            Timestamp.from(now.minusSeconds(60)),
            Timestamp.from(now.plusSeconds(durationSeconds)),
            Timestamp.from(now.plusSeconds(durationSeconds + 600))
        );
        flushRedisKeys(redis, activityId);
        s.reservations.prepare(activityId, capacity);
    }

    private static void seedAccounts(JdbcTemplate db, long fromId, int count) {
        Instant now = Timestamp.from(Instant.now()).toInstant();
        List<Object[]> batch = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            long id = fromId + i;
            batch.add(new Object[]{id, "m1u" + id, "M1U" + id, "hash", Timestamp.from(now)});
        }
        db.batchUpdate("INSERT IGNORE INTO ux_account(id,username,display_name,password_hash,created_at) VALUES(?,?,?,?,?)", batch);
    }

    private static void sellOutViaNormalOrders(Stack s, long activityId, long firstUser, int count) {
        List<String> reqIds = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            long u = firstUser + i;
            String key = "sell_" + activityId + "_" + i;
            var res = s.reservations.reserve(activityId, u, key, Instant.now().plusSeconds(10));
            assertEquals(Reservations.Decision.ADMITTED, res.decision(), "reserve " + i);
            var req = s.trading.acceptReserved(u, key, activityId, false, res.epoch());
            reqIds.add(req.id());
        }
        for (String reqId : reqIds) {
            consumeOutbox(s, reqId);
        }
        drainAllActions(s);
    }

    private static void drainAllActions(Stack s) {
        while (s.reservations.drainActions() > 0) {
            // Drain all ready reservation actions regardless of batch size (100).
        }
    }

    private static void consumeOutbox(Stack s, String reqId) {
        var ev = s.db.queryForMap("SELECT id,activity_id FROM ux_outbox WHERE request_id=?", reqId);
        s.trading.process(new Trading.Event(1, ev.get("id").toString(), reqId, ((Number) ev.get("activity_id")).longValue()));
    }

    private static void releaseViaNormalCancel(Stack s, long activityId, long firstUser, int count) {
        for (int i = 0; i < count; i++) {
            long u = firstUser + i;
            String key = "sell_" + activityId + "_" + i;
            String reqId = s.db.queryForObject("SELECT id FROM ux_request WHERE user_id=? AND request_key=?", String.class, u, key);
            var o = s.trading.transition(u, reqId, "cancel");
            assertEquals("CANCELLED", o.get("state"));
        }
        drainAllActions(s);
    }

    private static void expireDueExec(JdbcTemplate db, String execId) {
        db.update(
            "UPDATE ux_auth_execution SET next_retry_at=DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND),lease_until=NULL,lease_owner=NULL WHERE execution_id=?",
            execId
        );
    }

    private static double percentile(List<Double> values, double p) {
        var sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int idx = Math.min(sorted.size() - 1, Math.max(0, (int) Math.ceil(sorted.size() * p) - 1));
        return sorted.get(idx);
    }

    private static void assertStockInvariant(JdbcTemplate db, long activityId, String label) {
        var row = db.queryForMap("SELECT capacity,available FROM ux_activity WHERE id=?", activityId);
        int capacity = ((Number) row.get("capacity")).intValue();
        int available = ((Number) row.get("available")).intValue();
        int activeOrders = db.queryForObject(
            "SELECT COUNT(*) FROM ux_order WHERE activity_id=? AND state IN ('PENDING_CONFIRM','CONFIRMED')",
            Integer.class, activityId
        );
        assertEquals(capacity, available + activeOrders, label + " stock invariant violated");
        assertTrue(available >= 0 && available <= capacity, label + " available out of range");
    }

    @Test
    void m1RealMiddlewareB1ThroughB8Acceptance() throws Exception {
        String emptyUrl = System.getenv("M1_EMPTY_URL");
        String v22Url = System.getenv("M1_V22_URL");
        String v23Url = System.getenv("M1_V23_URL");
        String user = System.getenv("M1_DB_USER");
        String pass = System.getenv("M1_DB_PASS");
        assertNotNull(emptyUrl);
        assertNotNull(v22Url);
        assertNotNull(v23Url);
        var redis = connectRedis();
        try {
            // === B1: Empty -> V23, V22 snapshot -> V23, checksums & constraints ===
            var emptyDs = new DriverManagerDataSource(emptyUrl, user, pass);
            var emptyFw = Flyway.configure().dataSource(emptyDs).load();
            assertEquals(23, emptyFw.migrate().migrationsExecuted);
            var emptyChecksums = checksums(emptyFw);

            var v22Ds = new DriverManagerDataSource(v22Url, user, pass);
            var v22Fw = Flyway.configure().dataSource(v22Ds).target("22").load();
            assertEquals(22, v22Fw.migrate().migrationsExecuted);
            var v22Checksums = checksums(v22Fw);
            assertEquals(87914795, v22Checksums.get("22"), "V22 checksum intact");

            // Populate realistic V22 history before upgrading copy (v23Url starts at V22, benchmarks V22, then upgrades to V23!).
            var v23Ds = new DriverManagerDataSource(v23Url, user, pass);
            var preV23Fw = Flyway.configure().dataSource(v23Ds).target("22").load();
            assertEquals(22, preV23Fw.migrate().migrationsExecuted);

            // B8 baseline on real MySQL V22 BEFORE applying V23 (warm up JVM + InnoDB pool first).
            long b8WarmV22 = 8800;
            long b8ActV22 = 8801;
            int warmOrders = 40;
            int b8Orders = 120;
            int v22ConsumerSql;
            double v22Tps, v22P95, v22LockWaitMs, v22LockHoldMs;
            try (var v22Stack = new Stack(v23Url, user, pass, redis, true)) {
                seedActivity(v22Stack, redis, b8WarmV22, warmOrders, 15000, 3600);
                seedAccounts(v22Stack.db, 879000, warmOrders);
                sellOutViaNormalOrders(v22Stack, b8WarmV22, 879000, warmOrders);

                seedActivity(v22Stack, redis, b8ActV22, b8Orders, 15000, 3600);
                seedAccounts(v22Stack.db, 880000, b8Orders);
                List<String> v22Reqs = new ArrayList<>(b8Orders);
                for (int i = 0; i < b8Orders; i++) {
                    long u = 880000 + i;
                    String k = "b8_v22_" + i;
                    var res = v22Stack.reservations.reserve(b8ActV22, u, k, Instant.now().plusSeconds(10));
                    assertEquals(Reservations.Decision.ADMITTED, res.decision());
                    v22Reqs.add(v22Stack.trading.acceptReserved(u, k, b8ActV22, false, res.epoch()).id());
                }
                // Measure exact SQL count on 1 ordinary consumer execution.
                v22Stack.sqlLog.clear();
                consumeOutbox(v22Stack, v22Reqs.get(0));
                v22ConsumerSql = v22Stack.sqlLog.size();
                v22Stack.sqlLog.clear();

                // Measure concurrent throughput & P95 on remaining orders (V22).
                List<Double> v22Lat = Collections.synchronizedList(new ArrayList<>());
                long v22Start = System.nanoTime();
                runConcurrentConsume(v22Stack, v22Reqs.subList(1, b8Orders), 16, v22Lat);
                double v22ElapsedMs = (System.nanoTime() - v22Start) / 1_000_000.0;
                v22Tps = (b8Orders - 1) / (v22ElapsedMs / 1000.0);
                v22P95 = percentile(v22Lat, 0.95);
                v22LockWaitMs = stageSumMs(v22Stack.metrics, PipelineMetrics.Stage.ORDER_LOCK_QUERY);
                v22LockHoldMs = stageSumMs(v22Stack.metrics, PipelineMetrics.Stage.ORDER_LOCK_HELD);
                drainAllActions(v22Stack);

                // Pre-upgrade reserved-prefix conflict audit (should be 0).
                assertEquals(0, v22Stack.db.queryForObject("SELECT COUNT(*) FROM ux_request WHERE LOWER(request_key) LIKE 'agt_r_%'", Integer.class));
                assertEquals(0, v22Stack.db.queryForObject("SELECT COUNT(*) FROM ux_payment_receipt WHERE LOWER(channel_id) LIKE 'agt_c_%'", Integer.class));
                assertEquals(0, v22Stack.db.queryForObject("SELECT COUNT(*) FROM ux_waitlist WHERE LOWER(request_key) LIKE 'agt_w_%'", Integer.class));
            }

            // Upgrade v23Url from V22 -> V23!
            var v23Fw = Flyway.configure().dataSource(v23Ds).load();
            assertEquals(1, v23Fw.migrate().migrationsExecuted);
            var v23Checksums = checksums(v23Fw);
            for (var e : v22Checksums.entrySet()) {
                assertEquals(e.getValue(), v23Checksums.get(e.getKey()), "V" + e.getKey() + " checksum changed");
                assertEquals(e.getValue(), emptyChecksums.get(e.getKey()), "V" + e.getKey() + " differs from empty DB");
            }
            System.out.println("V23_CHECKSUM=" + v23Checksums.get("23"));

            // Verify FK invariants & B8 comparison on real MySQL 8.0.31 V23.
            long b8WarmV23 = 8803;
            long b8ActV23 = 8802;
            try (var stack = new Stack(v23Url, user, pass, redis, true)) {
                assertEquals(0, stack.db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='ux_request' AND COLUMN_NAME='activity_id' AND REFERENCED_TABLE_NAME='ux_activity'",
                    Integer.class
                ));
                assertEquals(0, stack.db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='ux_trade_authorization' AND COLUMN_NAME='activity_id' AND REFERENCED_TABLE_NAME='ux_activity'",
                    Integer.class
                ));

                // B8 comparison on real MySQL V23 (warmed symmetrically, mandates enabled, same workload).
                seedActivity(stack, redis, b8WarmV23, warmOrders, 15000, 3600);
                seedAccounts(stack.db, 879500, warmOrders);
                sellOutViaNormalOrders(stack, b8WarmV23, 879500, warmOrders);

                seedActivity(stack, redis, b8ActV23, b8Orders, 15000, 3600);
                seedAccounts(stack.db, 881000, b8Orders);
                List<String> v23Reqs = new ArrayList<>(b8Orders);
                for (int i = 0; i < b8Orders; i++) {
                    long u = 881000 + i;
                    String k = "b8_v23_" + i;
                    var res = stack.reservations.reserve(b8ActV23, u, k, Instant.now().plusSeconds(10));
                    assertEquals(Reservations.Decision.ADMITTED, res.decision());
                    v23Reqs.add(stack.trading.acceptReserved(u, k, b8ActV23, false, res.epoch()).id());
                }
                stack.sqlLog.clear();
                consumeOutbox(stack, v23Reqs.get(0));
                int v23ConsumerSql = stack.sqlLog.size();
                assertEquals(v22ConsumerSql, v23ConsumerSql, "Ordinary order consumer SQL count must not increase on V23");
                assertTrue(stack.sqlLog.stream().noneMatch(sql ->
                    sql.toLowerCase().contains("ux_trade_authorization")
                        || sql.toLowerCase().contains("ux_auth_execution")
                        || sql.toLowerCase().contains("ux_sandbox_charge")
                ));
                stack.sqlLog.clear();

                List<Double> v23Lat = Collections.synchronizedList(new ArrayList<>());
                long v23Start = System.nanoTime();
                runConcurrentConsume(stack, v23Reqs.subList(1, b8Orders), 16, v23Lat);
                double v23ElapsedMs = (System.nanoTime() - v23Start) / 1_000_000.0;
                double v23Tps = (b8Orders - 1) / (v23ElapsedMs / 1000.0);
                double v23P95 = percentile(v23Lat, 0.95);
                double v23LockWaitMs = stageSumMs(stack.metrics, PipelineMetrics.Stage.ORDER_LOCK_QUERY);
                double v23LockHoldMs = stageSumMs(stack.metrics, PipelineMetrics.Stage.ORDER_LOCK_HELD);
                drainAllActions(stack);
                System.out.printf(
                    "B8_METRICS v22_sql=%d v23_sql=%d v22_tps=%.2f v23_tps=%.2f v22_p95_ms=%.2f v23_p95_ms=%.2f v22_lock_query_ms=%.2f v23_lock_query_ms=%.2f v22_lock_hold_ms=%.2f v23_lock_hold_ms=%.2f%n",
                    v22ConsumerSql, v23ConsumerSql, v22Tps, v23Tps, v22P95, v23P95, v22LockWaitMs, v23LockWaitMs, v22LockHoldMs, v23LockHoldMs
                );
            }

            // Disable SQL recording for high-volume B2/B4/B5/B6/B7 checks (pooled HikariCP).
            try (var run = new Stack(v23Url, user, pass, redis, false)) {

            // === B2: 100-thread barrier on 1 mandate after 100 tickets released ===
            long b2Act = 9201;
            seedActivity(run, redis, b2Act, 100, 18000, 3600);
            seedAccounts(run.db, 920000, 101);
            sellOutViaNormalOrders(run, b2Act, 920000, 100);
            var b2Draft = run.mandates.createDraft(920100, "b2_real_0001", b2Act, 20000, Instant.now().plusSeconds(1200));
            run.mandates.confirm(920100, b2Draft.id(), b2Draft.version());
            releaseViaNormalCancel(run, b2Act, 920000, 100);
            assertEquals(100, run.reservations.remaining(b2Act));

            ExecutorService b2Pool = Executors.newFixedThreadPool(100);
            CyclicBarrier b2Barrier = new CyclicBarrier(100);
            List<Future<TradeMandates.Claimed>> b2Claims = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                final String owner = "b2-w-" + i;
                b2Claims.add(b2Pool.submit(() -> {
                    b2Barrier.await(15, TimeUnit.SECONDS);
                    return run.mandates.claim(b2Draft.id(), owner);
                }));
            }
            b2Pool.shutdown();
            assertTrue(b2Pool.awaitTermination(30, TimeUnit.SECONDS));
            List<TradeMandates.Claimed> b2Won = new ArrayList<>();
            for (var f : b2Claims) {
                var c = f.get();
                if (c != null) {
                    b2Won.add(c);
                }
            }
            assertEquals(1, b2Won.size());
            var b2Win = b2Won.get(0);
            run.mandates.drive(b2Win.executionId(), b2Win.leaseOwner(), b2Win.fence());
            String b2Req = run.db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, b2Win.executionId());
            consumeOutbox(run, b2Req);
            consumeOutbox(run, b2Req);
            run.reservations.drainActions();
            expireDueExec(run.db, b2Win.executionId());
            run.mandates.sweepExpiriesAndRecover();
            String b2Pay = run.db.queryForObject("SELECT payment_id FROM ux_auth_execution WHERE execution_id=?", String.class, b2Win.executionId());
            run.payments.receivedFromMandateLedger(920100, b2Pay, b2Win.channelId(), 18000, b2Req, b2Act);
            assertEquals("CONSUMED", run.mandates.get(920100, b2Draft.id()).state());
            assertEquals(1, run.db.queryForObject("SELECT COUNT(*) FROM ux_auth_execution WHERE authorization_id=?", Integer.class, b2Draft.id()));
            assertEquals(1, run.db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE outcome='CHARGED' AND execution_id=?", Integer.class, b2Win.executionId()));
            assertEquals(1, run.db.queryForObject("SELECT COUNT(*) FROM ux_payment_receipt WHERE outcome='APPLIED' AND channel_id=?", Integer.class, b2Win.channelId()));
            assertEquals(99, run.db.queryForObject("SELECT available FROM ux_activity WHERE id=?", Integer.class, b2Act));
            assertStockInvariant(run.db, b2Act, "B2");

            // === B4: Real MySQL revoke vs charge barriers (100 + 100 iterations) ===
            ExecutorService b4Pool = Executors.newFixedThreadPool(2);
            try {
                for (int i = 0; i < 100; i++) {
                    long act = 9400 + i;
                    seedActivity(run, redis, act, 1, 10000, 1200);
                    seedAccounts(run.db, 940000, 2);
                    sellOutViaNormalOrders(run, act, 940000, 1);
                    var m = run.mandates.createDraft(940001, "b4r_" + String.format("%04d", i), act, 15000, Instant.now().plusSeconds(600));
                    m = run.mandates.confirm(940001, m.id(), m.version());
                    releaseViaNormalCancel(run, act, 940000, 1);
                    var c = run.mandates.claim(m.id(), "b4r-w-" + i);
                    run.mandates.drive(c.executionId(), c.leaseOwner(), c.fence());
                    String req = run.db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, c.executionId());
                    consumeOutbox(run, req);
                    CountDownLatch revDone = new CountDownLatch(1);
                    run.mandates.setFaultInjector(new TradeMandates.FaultInjector() {
                        @Override
                        public void beforeChargeDecision(String executionId) {
                            try { revDone.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        }
                    });
                    final int revIdx = i;
                    expireDueExec(run.db, c.executionId());
                    long fRev = run.mandates.takeOverLease(m.id(), c.executionId(), "b4r-run-" + revIdx);
                    Future<?> fc = b4Pool.submit(() -> run.mandates.drive(c.executionId(), "b4r-run-" + revIdx, fRev));
                    run.mandates.revoke(940001, m.id(), run.mandates.get(940001, m.id()).version());
                    revDone.countDown();
                    fc.get(10, TimeUnit.SECONDS);
                    run.mandates.setFaultInjector(null);
                    run.reservations.drainActions();
                    expireDueExec(run.db, c.executionId());
                    run.mandates.sweepExpiriesAndRecover();
                    assertEquals(0, run.db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=?", Integer.class, c.channelId()));
                    assertEquals("REVOKED", run.mandates.get(940001, m.id()).state());
                }
                for (int i = 0; i < 100; i++) {
                    long act = 9600 + i;
                    seedActivity(run, redis, act, 1, 10000, 1200);
                    seedAccounts(run.db, 960000, 2);
                    sellOutViaNormalOrders(run, act, 960000, 1);
                    var m = run.mandates.createDraft(960001, "b4c_" + String.format("%04d", i), act, 15000, Instant.now().plusSeconds(600));
                    m = run.mandates.confirm(960001, m.id(), m.version());
                    releaseViaNormalCancel(run, act, 960000, 1);
                    var c = run.mandates.claim(m.id(), "b4c-w-" + i);
                    run.mandates.drive(c.executionId(), c.leaseOwner(), c.fence());
                    String req = run.db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, c.executionId());
                    consumeOutbox(run, req);
                    CountDownLatch chgDone = new CountDownLatch(1);
                    CountDownLatch revokeCommitted = new CountDownLatch(1);
                    run.ledger.setFaultInjector(new MandateLedger.FaultInjector() {
                        @Override
                        public void afterCommit(MandateLedger.ChargeRecord record) {
                            chgDone.countDown();
                            try { revokeCommitted.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        }
                    });
                    final int chgIdx = i;
                    expireDueExec(run.db, c.executionId());
                    long fChg = run.mandates.takeOverLease(m.id(), c.executionId(), "b4c-run-" + chgIdx);
                    Future<?> fc = b4Pool.submit(() -> run.mandates.drive(c.executionId(), "b4c-run-" + chgIdx, fChg));
                    assertTrue(chgDone.await(5, TimeUnit.SECONDS));
                    run.mandates.revoke(960001, m.id(), run.mandates.get(960001, m.id()).version());
                    revokeCommitted.countDown();
                    fc.get(10, TimeUnit.SECONDS);
                    run.ledger.setFaultInjector(null);
                    expireDueExec(run.db, c.executionId());
                    run.mandates.sweepExpiriesAndRecover();
                    assertEquals(1, run.db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=? AND outcome='CHARGED'", Integer.class, c.channelId()));
                    var finalView = run.mandates.get(960001, m.id());
                    assertEquals("CONSUMED", finalView.state());
                    assertTrue(finalView.cancelRequested());
                    assertEquals("CHARGED_BEFORE_REVOKE", finalView.reason());
                }
            } finally {
                run.mandates.setFaultInjector(null);
                run.ledger.setFaultInjector(null);
                b4Pool.shutdownNow();
            }
            System.out.println("B4_DONE revoke_first=100 charge_first=100");

            // === B5: All 8 crash/restart boundaries converge on SAME execution_id ===
            long b5Base = 9800;
            seedAccounts(run.db, 980000, 10);
            String[] boundaries = {"afterClaim", "afterReserve", "afterAccept", "afterOrder", "afterPayment", "afterChargeLost", "afterReceipt", "afterRefundCommit"};
            for (int i = 0; i < boundaries.length; i++) {
                String b = boundaries[i];
                long act = b5Base + i;
                long uid = 980001 + i;
                seedActivity(run, redis, act, 1, 12000, 1200);
                sellOutViaNormalOrders(run, act, 980000, 1);
                var m = run.mandates.createDraft(uid, "b5_" + i + "_000000", act, 15000, Instant.now().plusSeconds(600));
                m = run.mandates.confirm(uid, m.id(), m.version());
                releaseViaNormalCancel(run, act, 980000, 1);
                var c = run.mandates.claim(m.id(), "b5-w-" + i);
                AtomicBoolean tripped = new AtomicBoolean(false);
                if (!"afterClaim".equals(b)) {
                    run.mandates.setFaultInjector(new TradeMandates.FaultInjector() {
                        @Override public void afterReserve(String id) { if ("afterReserve".equals(b) && tripped.compareAndSet(false, true)) throw new RuntimeException("crash"); }
                        @Override public void afterAccept(String id, String rq) { if ("afterAccept".equals(b) && tripped.compareAndSet(false, true)) throw new RuntimeException("crash"); }
                        @Override public void afterOrderLinked(String id, String oid) { if ("afterOrder".equals(b) && tripped.compareAndSet(false, true)) throw new RuntimeException("crash"); }
                        @Override public void afterPaymentCreate(String id, String pid) { if ("afterPayment".equals(b) && tripped.compareAndSet(false, true)) throw new RuntimeException("crash"); }
                        @Override public void afterReceiptCommit(String id, String ch) { if ("afterReceipt".equals(b) && tripped.compareAndSet(false, true)) throw new RuntimeException("crash"); }
                    });
                    if ("afterChargeLost".equals(b) || "afterRefundCommit".equals(b)) {
                        run.ledger.setFaultInjector(new MandateLedger.FaultInjector() {
                            @Override public void afterCommit(MandateLedger.ChargeRecord rec) {
                                if (tripped.compareAndSet(false, true)) {
                                    if ("afterRefundCommit".equals(b)) {
                                        String rq = run.db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, c.executionId());
                                        run.trading.transition(uid, rq, "cancel");
                                    }
                                    throw new MandateLedger.ChargeResponseLostException(rec);
                                }
                            }
                        });
                    }
                    run.mandates.drive(c.executionId(), c.leaseOwner(), c.fence());
                    String rqMid = run.db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, c.executionId());
                    if (rqMid != null && !tripped.get()) {
                        consumeOutbox(run, rqMid);
                        run.reservations.drainActions();
                        expireDueExec(run.db, c.executionId());
                        long fMid = run.mandates.takeOverLease(m.id(), c.executionId(), "b5-mid-" + i);
                        run.mandates.drive(c.executionId(), "b5-mid-" + i, fMid);
                    }
                    assertTrue(tripped.get(), "B5 fault hook must fire for boundary " + b);
                    run.mandates.setFaultInjector(null);
                    run.ledger.setFaultInjector(null);
                }
                // Simulate fresh instance taking over lease & recovering until terminal.
                for (int r = 0; r < 6; r++) {
                    expireDueExec(run.db, c.executionId());
                    String rq = run.db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, c.executionId());
                    if (rq != null) {
                        consumeOutbox(run, rq);
                    }
                    if ("afterRefundCommit".equals(b)) {
                        run.payments.refunds();
                        run.payments.refunds();
                    }
                    run.reservations.drainActions();
                    run.mandates.sweepExpiriesAndRecover();
                    String st = run.mandates.get(uid, m.id()).state();
                    if ("CONSUMED".equals(st) || "REFUNDED".equals(st)) {
                        break;
                    }
                }
                String expected = "afterRefundCommit".equals(b) ? "REFUNDED" : "CONSUMED";
                assertEquals(expected, run.mandates.get(uid, m.id()).state(), "B5 boundary " + b);
                assertEquals(1, run.db.queryForObject("SELECT COUNT(*) FROM ux_auth_execution WHERE authorization_id=?", Integer.class, m.id()), "B5 single execution " + b);
                assertEquals(1, run.db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=?", Integer.class, c.channelId()), "B5 single charge " + b);
                if ("afterRefundCommit".equals(b)) {
                    assertEquals(1, run.db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_refund WHERE channel_id=?", Integer.class, c.channelId()));
                }
                assertStockInvariant(run.db, act, "B5-" + b);
            }
            System.out.println("B5_DONE boundaries=8");

            // === B6: Real MySQL UNKNOWN + revoke + 10 unreadable -> REVIEW & channel amount mismatch ===
            long b6Act1 = 9851;
            long b6Act2 = 9852;
            seedAccounts(run.db, 985000, 4);
            seedActivity(run, redis, b6Act1, 1, 15000, 1200);
            sellOutViaNormalOrders(run, b6Act1, 985000, 1);
            var b6m = run.mandates.createDraft(985001, "b6_real_0001", b6Act1, 20000, Instant.now().plusSeconds(600));
            b6m = run.mandates.confirm(985001, b6m.id(), b6m.version());
            releaseViaNormalCancel(run, b6Act1, 985000, 1);
            var b6c = run.mandates.claim(b6m.id(), "b6-w1");
            run.mandates.drive(b6c.executionId(), b6c.leaseOwner(), b6c.fence());
            String b6r = run.db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, b6c.executionId());
            consumeOutbox(run, b6r);
            drainAllActions(run);
            run.mandates.setFaultInjector(new TradeMandates.FaultInjector() {
                @Override public void beforeChargeDecision(String id) { throw new RuntimeException("interrupt before charge"); }
            });
            expireDueExec(run.db, b6c.executionId());
            long b6f = run.mandates.takeOverLease(b6m.id(), b6c.executionId(), "b6-pay");
            run.mandates.drive(b6c.executionId(), "b6-pay", b6f);
            run.mandates.setFaultInjector(null);
            run.ledger.setFaultInjector(new MandateLedger.FaultInjector() {
                @Override public void beforeLookup(String ch) { throw new MandateLedger.ChargeUnreadableException("timeout"); }
            });
            expireDueExec(run.db, b6c.executionId());
            run.mandates.sweepExpiriesAndRecover();
            var b6Rev = run.mandates.revoke(985001, b6m.id(), run.mandates.get(985001, b6m.id()).version());
            assertEquals("EXECUTING", b6Rev.state());
            assertTrue(b6Rev.cancelRequested());
            assertEquals("VERIFYING", b6Rev.paymentState());
            for (int k = 2; k <= 10; k++) {
                expireDueExec(run.db, b6c.executionId());
                run.mandates.sweepExpiriesAndRecover();
            }
            run.ledger.setFaultInjector(null);
            assertEquals("REVIEW", run.mandates.get(985001, b6m.id()).state());
            assertEquals("MANDATE_EXISTS", assertThrows(Problem.class,
                () -> run.mandates.createDraft(985001, "b6_real_blk", b6Act1, 21000, Instant.now().plusSeconds(600))).code);

            seedActivity(run, redis, b6Act2, 1, 15000, 1200);
            sellOutViaNormalOrders(run, b6Act2, 985002, 1);
            var b6m2 = run.mandates.createDraft(985003, "b6_real_0002", b6Act2, 20000, Instant.now().plusSeconds(600));
            b6m2 = run.mandates.confirm(985003, b6m2.id(), b6m2.version());
            releaseViaNormalCancel(run, b6Act2, 985002, 1);
            var b6c2 = run.mandates.claim(b6m2.id(), "b6-w2");
            run.mandates.drive(b6c2.executionId(), b6c2.leaseOwner(), b6c2.fence());
            String b6r2 = run.db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, b6c2.executionId());
            consumeOutbox(run, b6r2);
            drainAllActions(run);
            String b6p2 = run.payments.createForMandate(985003, b6r2).get("id").toString();
            run.db.update("INSERT INTO ux_sandbox_charge(channel_id,execution_id,payment_id,amount_cents,outcome,created_at) VALUES(?,?,?,14999,'CHARGED',CURRENT_TIMESTAMP(3))",
                b6c2.channelId(), b6c2.executionId(), b6p2);
            run.db.update("UPDATE ux_auth_execution SET payment_id=?,state='PAYING',next_retry_at=DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND),lease_until=NULL,lease_owner=NULL WHERE execution_id=?", b6p2, b6c2.executionId());
            run.mandates.sweepExpiriesAndRecover();
            assertEquals("REVIEW", run.mandates.get(985003, b6m2.id()).state());
            assertEquals("CHANNEL_LEDGER_MISMATCH", run.mandates.get(985003, b6m2.id()).reason());
            System.out.println("B6_DONE unknown_exhausted=REVIEW mismatch=REVIEW");

            // === B7: 1,000 distinct mandates, sold out, release EXACTLY 100 via normal cancel ===
            long b7Act = 9901;
            int totalMandates = 1000;
            int releaseCount = 100;
            seedActivity(run, redis, b7Act, releaseCount, 18000, 3600);
            seedAccounts(run.db, 990000, releaseCount);
            seedAccounts(run.db, 991000, totalMandates);
            sellOutViaNormalOrders(run, b7Act, 990000, releaseCount);
            for (int i = 0; i < totalMandates; i++) {
                long uid = 991000 + i;
                var m = run.mandates.createDraft(uid, "b7_m_" + String.format("%04d", i), b7Act, 20000, Instant.now().plusSeconds(1800));
                run.mandates.confirm(uid, m.id(), m.version());
            }
            assertEquals(1000, run.db.queryForObject("SELECT COUNT(*) FROM ux_waitlist WHERE activity_id=? AND state='WAITING'", Integer.class, b7Act));
            releaseViaNormalCancel(run, b7Act, 990000, releaseCount);
            assertEquals(100, run.db.queryForObject("SELECT available FROM ux_activity WHERE id=?", Integer.class, b7Act));

            long b7Start = System.nanoTime();
            int b7Rounds = 0;
            int b7Promoted = 0;
            while (b7Rounds < 30) {
                b7Rounds++;
                int n = run.waitlists.promoteSharedBatch(20);
                b7Promoted += n;
                var pendingReqs = run.db.queryForList(
                    "SELECT id FROM ux_request WHERE activity_id=? AND state='ACCEPTED'",
                    String.class, b7Act
                );
                for (String rq : pendingReqs) {
                    consumeOutbox(run, rq);
                }
                drainAllActions(run);
                run.db.update(
                    "UPDATE ux_auth_execution SET next_retry_at=DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND),lease_until=NULL,lease_owner=NULL "
                        + "WHERE authorization_id IN (SELECT id FROM ux_trade_authorization WHERE activity_id=?) "
                        + "AND state NOT IN ('NO_TRADE','CONFLICT','CLOSED','APPLIED','REFUNDED','REVIEW')",
                    b7Act
                );
                run.mandates.sweepExpiriesAndRecover();
                int consumedNow = run.db.queryForObject(
                    "SELECT COUNT(*) FROM ux_trade_authorization WHERE activity_id=? AND state='CONSUMED'",
                    Integer.class, b7Act
                );
                if (consumedNow == releaseCount && n == 0) {
                    break;
                }
            }
            double b7ElapsedMs = (System.nanoTime() - b7Start) / 1_000_000.0;
            int consumed = run.db.queryForObject("SELECT COUNT(*) FROM ux_trade_authorization WHERE activity_id=? AND state='CONSUMED'", Integer.class, b7Act);
            int waiting = run.db.queryForObject("SELECT COUNT(*) FROM ux_waitlist WHERE activity_id=? AND state='WAITING'", Integer.class, b7Act);
            int active = run.db.queryForObject("SELECT COUNT(*) FROM ux_trade_authorization WHERE activity_id=? AND state='ACTIVE'", Integer.class, b7Act);
            int expired = run.db.queryForObject("SELECT COUNT(*) FROM ux_trade_authorization WHERE activity_id=? AND state='EXPIRED'", Integer.class, b7Act);
            int charges = run.db.queryForObject(
                "SELECT COUNT(*) FROM ux_sandbox_charge c JOIN ux_auth_execution e ON e.execution_id=c.execution_id JOIN ux_trade_authorization m ON m.id=e.authorization_id WHERE m.activity_id=? AND c.outcome='CHARGED'",
                Integer.class, b7Act
            );
            assertEquals(100, consumed, "B7 exact 100 consumed orders");
            assertEquals(100, charges, "B7 exact 100 charges");
            assertEquals(900, active, "B7 remaining 900 active");
            assertEquals(900, waiting, "B7 remaining 900 waiting");
            assertEquals(0, expired, "B7 0 expired");
            assertEquals(0, run.db.queryForObject("SELECT available FROM ux_activity WHERE id=?", Integer.class, b7Act));
            assertStockInvariant(run.db, b7Act, "B7");
            System.out.printf("B7_METRICS mandates=%d released=%d consumed=%d active=%d waiting=%d expired=%d rounds=%d promoted=%d elapsed_ms=%.2f%n",
                totalMandates, releaseCount, consumed, active, waiting, expired, b7Rounds, b7Promoted, b7ElapsedMs);

            // === B7 mixed ordinary + delegated small sample (over-budget head never blocks subsequent) ===
            long b7MixAct = 9902;
            seedActivity(run, redis, b7MixAct, 2, 18000, 1200);
            seedAccounts(run.db, 995000, 5);
            sellOutViaNormalOrders(run, b7MixAct, 995000, 2);
            var mixHead = run.mandates.createDraft(995002, "b7_mix_over_1", b7MixAct, 10000, Instant.now().plusSeconds(600));
            mixHead = run.mandates.confirm(995002, mixHead.id(), mixHead.version());
            var mixOrd = run.waitlists.join(995003, b7MixAct);
            var mixOk = run.mandates.createDraft(995004, "b7_mix_ok_001", b7MixAct, 20000, Instant.now().plusSeconds(600));
            mixOk = run.mandates.confirm(995004, mixOk.id(), mixOk.version());
            releaseViaNormalCancel(run, b7MixAct, 995000, 2);
            assertEquals(2, run.waitlists.promoteSharedBatch(20));
            assertEquals("WAITING", run.mandates.get(995002, mixHead.id()).waitlistState());
            assertEquals("PROMOTED", run.waitlists.get(995003, mixOrd.id()).state());
            assertEquals("PROMOTED", run.mandates.get(995004, mixOk.id()).waitlistState());
            System.out.println("B7_MIXED_DONE over_budget_skipped=1 ordinary_promoted=1 mandate_promoted=1");

            // Cleanup Redis keys we created.
            flushRedisKeys(redis, b8WarmV22, b8WarmV23, b8ActV22, b8ActV23, b2Act, b6Act1, b6Act2, b7Act, b7MixAct);
            for (long id = 9400; id < 9500; id++) flushRedisKeys(redis, id);
            for (long id = 9600; id < 9700; id++) flushRedisKeys(redis, id);
            for (long id = 9800; id < 9808; id++) flushRedisKeys(redis, id);
            }
        } finally {
            var factory = redis.getConnectionFactory();
            if (factory instanceof LettuceConnectionFactory lcf) {
                lcf.destroy();
            }
        }
    }

    private static void runConcurrentConsume(Stack s, List<String> reqIds, int threads, List<Double> latenciesMs) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> futures = new ArrayList<>(reqIds.size());
        for (String reqId : reqIds) {
            futures.add(pool.submit(() -> {
                long t0 = System.nanoTime();
                consumeOutbox(s, reqId);
                latenciesMs.add((System.nanoTime() - t0) / 1_000_000.0);
            }));
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS));
        for (var f : futures) {
            f.get();
        }
    }

    @SuppressWarnings("unchecked")
    private static double stageSumMs(PipelineMetrics metrics, PipelineMetrics.Stage stage) {
        var stages = (Map<String, Map<String, Object>>) metrics.snapshot().get("stages");
        return ((Number) stages.get(stage.name()).get("sumMs")).doubleValue();
    }
}
