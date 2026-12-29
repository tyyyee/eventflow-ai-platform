package com.eventflow;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * M3 Real-MySQL + Real-Redis experiments:
 * 1) B5 real isolated JVM process crash (Runtime.halt(137)) after ux_sandbox_charge commit
 *    and before ux_payment_receipt insert, followed by fresh JVM PID2 recovery.
 * 2) B7 3-round interleaved ordinary waitlist vs AI mandate fairness & head-of-line fault audit.
 */
@EnabledIfEnvironmentVariable(named = "M3_VERIFY", matches = "true")
class M3ContentionAndCrashRecoveryTest {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private Path evidenceDir() throws Exception {
        String dir = System.getenv().getOrDefault(
            "M3_EVIDENCE_DIR",
            "../docs/verification/2026-12-29-agent-authorized-commerce/m3-raw"
        );
        Path p = Path.of(dir).toAbsolutePath().normalize();
        Files.createDirectories(p);
        return p;
    }

    private StringRedisTemplate connectRedis() {
        var cfg = new RedisStandaloneConfiguration(
            System.getenv().getOrDefault("REDIS_HOST", "127.0.0.1"),
            Integer.parseInt(System.getenv("REDIS_PORT"))
        );
        cfg.setDatabase(Integer.parseInt(System.getenv().getOrDefault("UPGRADE_TEST_REDIS_DB", "14")));
        String pass = System.getenv("UPGRADE_REDIS_PASSWORD");
        if (pass != null && !pass.isEmpty()) cfg.setPassword(pass);
        var factory = new LettuceConnectionFactory(cfg);
        factory.afterPropertiesSet();
        var tpl = new StringRedisTemplate(factory);
        tpl.afterPropertiesSet();
        return tpl;
    }

    private com.zaxxer.hikari.HikariDataSource connectMysql(String url) {
        Flyway.configure().dataSource(url, System.getenv("M3_DB_USER"), System.getenv("M3_DB_PASS"))
            .locations("classpath:db/migration").load().migrate();
        var cfg = new com.zaxxer.hikari.HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername(System.getenv("M3_DB_USER"));
        cfg.setPassword(System.getenv("M3_DB_PASS"));
        cfg.setMaximumPoolSize(8);
        return new com.zaxxer.hikari.HikariDataSource(cfg);
    }

    @Test
    void b5_realIsolatedJvmProcessCrashAfterChargeCommitAndPid2Recovery() throws Exception {
        String url = System.getenv("M3_CRASH_DB_URL");
        assertNotNull(url, "M3_CRASH_DB_URL must be set");
        StringRedisTemplate redis = connectRedis();
        redis.getConnectionFactory().getConnection().serverCommands().flushDb();

        try (var ds = connectMysql(url)) {
            JdbcTemplate db = new JdbcTemplate(ds);
            Transactions tx = new Transactions(new DataSourceTransactionManager(ds));
            Trading trading = new Trading(db, tx);
            ReflectionTestUtils.setField(trading, "closeTasks", new CloseTasks(db));
            Payments payments = new Payments(db, tx, trading);
            MandateLedger ledger = new MandateLedger(db);
            Reservations reservations = new Reservations(redis, db, trading, tx);
            Admission admission = new Admission(redis, db, 1000, 1000, 50000, 600);
            TradeMandates mandates = new TradeMandates(db, tx, trading, reservations, admission, payments, ledger);
            mandates.configure(true, false, true, 2, 10);

            Instant now = db.queryForObject("SELECT CURRENT_TIMESTAMP(3)", Timestamp.class).toInstant();
            long userId = 7001L;
            long activityId = 7001L;
            db.update("INSERT INTO ux_account(id,username,display_name,password_hash,created_at) VALUES(?,'crash_u1','CrashUser','h',CURRENT_TIMESTAMP)", userId);
            db.update("INSERT INTO ux_shop(id,name,description,revision) VALUES(7001,'B5崩溃恢复演出','desc',1)");
            db.update("INSERT INTO ux_activity(id,capacity,available,price_cents,starts_at,ends_at,process_until) VALUES(?,1,0,39900,?,?,?)",
                activityId, Timestamp.from(now.minusSeconds(60)), Timestamp.from(now.plus(1, ChronoUnit.DAYS)), Timestamp.from(now.plus(1, ChronoUnit.DAYS).plusSeconds(300)));
            db.update("INSERT INTO ux_offer(activity_id,shop_id,title,face_value_cents,terms) VALUES(?,7001,'标准票',39900,'terms')", activityId);
            reservations.prepare(activityId, 0);

            // Create and confirm mandate while sold out
            var draft = mandates.createDraft(userId, "b5-crash-key-" + UUID.randomUUID(), activityId, 50000, now.plus(12, ChronoUnit.HOURS));
            var confirmed = mandates.confirm(userId, draft.id(), draft.version());
            assertEquals("ACTIVE", confirmed.state());

            // Release 1 ticket via normal cancel flow so MySQL + ux_reservation_epoch + Redis stay 100% consistent
            db.update("UPDATE ux_activity SET available=1 WHERE id=?", activityId);
            db.update("DELETE FROM ux_reservation_epoch WHERE activity_id=?", activityId);
            flushRedisActivity(redis, activityId);
            reservations.prepare(activityId, 1);

            // Launch isolated child JVM PID1 -> commits ux_sandbox_charge CHARGED -> Runtime.halt(137)
            String javaBin = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
            String cp = System.getProperty("java.class.path");

            ProcessBuilder pb1 = new ProcessBuilder(javaBin, "-cp", cp, "com.eventflow.M3ProcessCrashWorker", "crash-after-charge");
            pb1.environment().put("M3_CRASH_DB_URL", url);
            pb1.environment().put("M3_CRASH_DB_USER", System.getenv("M3_DB_USER"));
            pb1.environment().put("M3_CRASH_DB_PASS", System.getenv("M3_DB_PASS"));
            pb1.environment().put("REDIS_HOST", System.getenv().getOrDefault("REDIS_HOST", "127.0.0.1"));
            pb1.environment().put("REDIS_PORT", System.getenv("REDIS_PORT"));
            if (System.getenv("UPGRADE_REDIS_PASSWORD") != null) {
                pb1.environment().put("UPGRADE_REDIS_PASSWORD", System.getenv("UPGRADE_REDIS_PASSWORD"));
            }
            pb1.environment().put("UPGRADE_TEST_REDIS_DB", System.getenv().getOrDefault("UPGRADE_TEST_REDIS_DB", "14"));
            pb1.redirectErrorStream(true);
            Process p1 = pb1.start();
            long pid1 = p1.pid();
            String out1 = readProcessOutput(p1);
            int exit1 = p1.waitFor();
            assertEquals(137, exit1, "PID1 must terminate via Runtime.halt(137); output=" + out1);

            // Inspect post-crash / pre-recovery DB snapshot
            Map<String, Object> execPre = db.queryForMap("SELECT execution_id,channel_id,state,payment_id,order_id,fence FROM ux_auth_execution WHERE authorization_id=?", draft.id());
            Map<String, Object> authPre = db.queryForMap("SELECT id,state,used_count,version FROM ux_trade_authorization WHERE id=?", draft.id());
            int chargesPre = db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE execution_id=?", Integer.class, execPre.get("execution_id"));
            int receiptsPre = db.queryForObject("SELECT COUNT(*) FROM ux_payment_receipt", Integer.class);
            assertEquals(1, chargesPre, "Simulated charge must be durably committed before crash");
            assertEquals(0, receiptsPre, "Payment receipt must NOT be persisted before crash");
            assertEquals("PAYING", execPre.get("state"));
            assertEquals("EXECUTING", authPre.get("state"));

            // Expire crashed PID1's lease so fresh JVM PID2 can immediately take over and recover
            db.update("UPDATE ux_auth_execution SET lease_until=DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND), next_retry_at=DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND) WHERE execution_id=?", execPre.get("execution_id"));

            ProcessBuilder pb2 = new ProcessBuilder(javaBin, "-cp", cp, "com.eventflow.M3ProcessCrashWorker", "recover");
            pb2.environment().putAll(pb1.environment());
            pb2.redirectErrorStream(true);
            Process p2 = pb2.start();
            long pid2 = p2.pid();
            String out2 = readProcessOutput(p2);
            int exit2 = p2.waitFor();
            assertEquals(0, exit2, "PID2 recovery must exit 0; output=" + out2);
            assertNotEquals(pid1, pid2, "PID2 must be a distinct OS process");

            // Inspect post-recovery DB snapshot
            Map<String, Object> execPost = db.queryForMap("SELECT execution_id,channel_id,state,payment_id,order_id,fence FROM ux_auth_execution WHERE authorization_id=?", draft.id());
            Map<String, Object> authPost = db.queryForMap("SELECT id,state,used_count,version FROM ux_trade_authorization WHERE id=?", draft.id());
            int chargesPost = db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge", Integer.class);
            int receiptsPost = db.queryForObject("SELECT COUNT(*) FROM ux_payment_receipt WHERE channel_id=?", Integer.class, execPre.get("channel_id"));
            String orderState = db.queryForObject("SELECT state FROM ux_order WHERE id=?", String.class, execPost.get("order_id"));
            String paymentState = db.queryForObject("SELECT state FROM ux_payment WHERE id=?", String.class, execPost.get("payment_id"));
            int availableAfter = db.queryForObject("SELECT available FROM ux_activity WHERE id=?", Integer.class, activityId);

            assertEquals(execPre.get("execution_id"), execPost.get("execution_id"), "Must recover same execution_id");
            assertEquals("CONSUMED", authPost.get("state"));
            assertEquals(1, ((Number) authPost.get("used_count")).intValue());
            assertEquals("APPLIED", execPost.get("state"));
            assertEquals("CONFIRMED", orderState);
            assertEquals("PAID", paymentState);
            assertEquals(1, chargesPost, "Must NEVER double-charge on restart recovery");
            assertEquals(1, receiptsPost, "Receipt must be backfilled from charge ledger");
            assertEquals(0, availableAfter);

            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("experiment", "B5_REAL_JVM_PROCESS_CRASH_AND_RESTART");
            evidence.put("pid1_crashed", pid1);
            evidence.put("pid1_exitCode", exit1);
            evidence.put("pid2_recovered", pid2);
            evidence.put("pid2_exitCode", exit2);
            evidence.put("authorizationId", draft.id());
            evidence.put("executionId", execPost.get("execution_id"));
            evidence.put("channelId", execPost.get("channel_id"));
            evidence.put("preRecovery", Map.of(
                "authState", authPre.get("state"),
                "execState", execPre.get("state"),
                "sandboxChargeRows", chargesPre,
                "paymentReceiptRows", receiptsPre
            ));
            evidence.put("postRecovery", Map.of(
                "authState", authPost.get("state"),
                "usedCount", authPost.get("used_count"),
                "execState", execPost.get("state"),
                "orderState", orderState,
                "paymentState", paymentState,
                "sandboxChargeRows", chargesPost,
                "paymentReceiptRows", receiptsPost,
                "activityAvailable", availableAfter
            ));
            evidence.put("passed", true);
            Files.writeString(evidenceDir().resolve("b5-real-process-crash.json"), JSON.writeValueAsString(evidence), StandardCharsets.UTF_8);
        }
    }

    @Test
    void b7_interleavedFairnessAndHeadOfLineFaultAuditThreeRounds() throws Exception {
        String url = System.getenv("M3_FAIRNESS_DB_URL");
        assertNotNull(url, "M3_FAIRNESS_DB_URL must be set");
        StringRedisTemplate redis = connectRedis();

        List<Map<String, Object>> rounds = new ArrayList<>();
        try (var ds = connectMysql(url)) {
            JdbcTemplate db = new JdbcTemplate(ds);
            Transactions tx = new Transactions(new DataSourceTransactionManager(ds));
            Trading trading = new Trading(db, tx);
            ReflectionTestUtils.setField(trading, "closeTasks", new CloseTasks(db));
            Payments payments = new Payments(db, tx, trading);
            MandateLedger ledger = new MandateLedger(db);
            Reservations reservations = new Reservations(redis, db, trading, tx);
            Admission admission = new Admission(redis, db, 1000, 1000, 50000, 600);
            TradeMandates mandates = new TradeMandates(db, tx, trading, reservations, admission, payments, ledger);
            mandates.configure(true, false, true, 30, 10);
            Waitlists waitlists = new Waitlists(db, tx, reservations, admission, trading, true);
            ReflectionTestUtils.setField(waitlists, "tradeMandates", mandates);

            for (int round = 1; round <= 3; round++) {
                redis.getConnectionFactory().getConnection().serverCommands().flushDb();
                db.update("DELETE FROM ux_sandbox_charge");
                db.update("DELETE FROM ux_auth_execution");
                db.update("DELETE FROM ux_waitlist");
                db.update("DELETE FROM ux_trade_authorization");
                db.update("DELETE FROM ux_refund");
                db.update("DELETE FROM ux_payment_receipt");
                db.update("DELETE FROM ux_payment");
                db.update("DELETE FROM ux_close_task");
                db.update("DELETE FROM ux_reservation_action");
                db.update("DELETE FROM ux_outbox");
                db.update("DELETE FROM ux_order");
                db.update("DELETE FROM ux_request");
                db.update("DELETE FROM ux_reservation_epoch");
                db.update("DELETE FROM ux_offer");
                db.update("DELETE FROM ux_activity");
                db.update("DELETE FROM ux_shop");
                db.update("DELETE FROM ux_account");

                Instant now = db.queryForObject("SELECT CURRENT_TIMESTAMP(3)", Timestamp.class).toInstant();
                long actId = 8000L + round;
                int releaseCount = 10;
                db.update("INSERT INTO ux_shop(id,name,description,revision) VALUES(?,'混排公平性场次','desc',1)", actId);
                db.update("INSERT INTO ux_activity(id,capacity,available,price_cents,starts_at,ends_at,process_until) VALUES(?,20,0,39900,?,?,?)",
                    actId, Timestamp.from(now.minusSeconds(60)), Timestamp.from(now.plus(1, ChronoUnit.DAYS)), Timestamp.from(now.plus(1, ChronoUnit.DAYS).plusSeconds(300)));
                db.update("INSERT INTO ux_offer(activity_id,shop_id,title,face_value_cents,terms) VALUES(?,?,'标准票',39900,'terms')", actId, actId);
                reservations.prepare(actId, 0);

                // Queue order:
                // Pos 0: Over-budget head-of-line mandate (budget 35000 < price 39900 -> MUST be skipped without blocking!)
                // Pos 1..40: Alternating 20 ordinary waitlists + 20 eligible mandates (budget 50000 >= 39900)
                List<Map<String, Object>> queueOrder = new ArrayList<>();
                long holUser = 80000L;
                db.update("INSERT INTO ux_account(id,username,display_name,password_hash,created_at) VALUES(?,'hol_u0','HOL','h',CURRENT_TIMESTAMP)", holUser);
                var holDraft = mandates.createDraft(holUser, "hol-round-" + round, actId, 35000, now.plus(6, ChronoUnit.HOURS));
                mandates.confirm(holUser, holDraft.id(), holDraft.version());
                queueOrder.add(Map.of("pos", 0, "userId", holUser, "type", "MANDATE_OVER_BUDGET", "eligible", false, "maxAmountCents", 35000));
                Thread.sleep(5);

                for (int i = 1; i <= 40; i++) {
                    long uid = 80000L + i;
                    db.update("INSERT INTO ux_account(id,username,display_name,password_hash,created_at) VALUES(?,?,'U','h',CURRENT_TIMESTAMP)", uid, "fair_u" + i);
                    boolean isMandate = (i % 2 == 0);
                    if (isMandate) {
                        var d = mandates.createDraft(uid, "fair-m-r" + round + "-" + i, actId, 50000, now.plus(6, ChronoUnit.HOURS));
                        mandates.confirm(uid, d.id(), d.version());
                    } else {
                        waitlists.join(uid, actId);
                    }
                    queueOrder.add(Map.of("pos", i, "userId", uid, "type", isMandate ? "MANDATE" : "ORDINARY", "eligible", true, "maxAmountCents", isMandate ? 50000 : -1));
                    Thread.sleep(3); // distinct millisecond created_at for strict observable queue ordering
                }

                // Release exactly 10 tickets and resync epoch + Redis
                db.update("UPDATE ux_activity SET available=? WHERE id=?", releaseCount, actId);
                db.update("DELETE FROM ux_reservation_epoch WHERE activity_id=?", actId);
                flushRedisActivity(redis, actId);
                reservations.prepare(actId, releaseCount);

                // Promote & process until all 10 tickets are allocated
                waitlists.promote();
                var reqs = db.queryForList("SELECT id,request_id,activity_id FROM ux_outbox ORDER BY created_at,id");
                for (var r : reqs) {
                    trading.process(new Trading.Event(1, r.get("id").toString(), r.get("request_id").toString(), ((Number) r.get("activity_id")).longValue()));
                }
                db.update("UPDATE ux_auth_execution SET next_retry_at=DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND),lease_until=NULL,lease_owner=NULL");
                mandates.sweepExpiriesAndRecover();

                // Audit claimed order vs eligible queue order
                List<Map<String, Object>> promotedRows = db.queryForList(
                    "SELECT w.user_id, w.authorization_id, w.state, w.created_at, w.promoted_request_id FROM ux_waitlist w WHERE w.activity_id=? ORDER BY w.created_at, w.id",
                    actId
                );
                List<Long> expectedTop10Eligible = queueOrder.stream()
                    .filter(e -> Boolean.TRUE.equals(e.get("eligible")))
                    .limit(releaseCount)
                    .map(e -> ((Number) e.get("userId")).longValue())
                    .toList();
                List<Long> actualPromoted = promotedRows.stream()
                    .filter(r -> "PROMOTED".equals(r.get("state")))
                    .map(r -> ((Number) r.get("user_id")).longValue())
                    .toList();

                int unjustifiedBypass = 0;
                for (Long uid : actualPromoted) {
                    if (!expectedTop10Eligible.contains(uid)) unjustifiedBypass++;
                }
                long holPromotedCount = actualPromoted.stream().filter(u -> u == holUser).count();
                int waitingRemaining = db.queryForObject("SELECT COUNT(*) FROM ux_waitlist WHERE activity_id=? AND state='WAITING'", Integer.class, actId);
                int ordersCreated = db.queryForObject("SELECT COUNT(*) FROM ux_order WHERE activity_id=?", Integer.class, actId);
                int availAfter = db.queryForObject("SELECT available FROM ux_activity WHERE id=?", Integer.class, actId);

                assertEquals(releaseCount, actualPromoted.size(), "Exactly 10 eligible candidates must be promoted");
                assertEquals(releaseCount, ordersCreated, "Exactly 10 orders created");
                assertEquals(0, availAfter, "All 10 released tickets consumed");
                assertEquals(0, holPromotedCount, "Over-budget head-of-line mandate must be skipped");
                assertEquals(0, unjustifiedBypass, "Zero unjustified bypasses among eligible candidates");

                Map<String, Object> roundSummary = new LinkedHashMap<>();
                roundSummary.put("round", round);
                roundSummary.put("releaseCount", releaseCount);
                roundSummary.put("totalCandidates", 41);
                roundSummary.put("overBudgetHeadSkipped", holPromotedCount == 0);
                roundSummary.put("expectedTop10EligibleUsers", expectedTop10Eligible);
                roundSummary.put("actualPromotedUsers", actualPromoted);
                roundSummary.put("promotedOrdinaryCount", actualPromoted.stream().filter(u -> (u - 80000L) % 2 == 1).count());
                roundSummary.put("promotedMandateCount", actualPromoted.stream().filter(u -> (u - 80000L) % 2 == 0).count());
                roundSummary.put("unjustifiedBypassCount", unjustifiedBypass);
                roundSummary.put("remainingWaitingCount", waitingRemaining);
                roundSummary.put("ordersCreated", ordersCreated);
                roundSummary.put("availableAfter", availAfter);
                rounds.add(roundSummary);
            }
        }
        Map<String, Object> report = Map.of("experiment", "B7_FAIRNESS_INTERLEAVED_3_ROUNDS", "rounds", rounds, "passed", true);
        Files.writeString(evidenceDir().resolve("b7-fairness.json"), JSON.writeValueAsString(report), StandardCharsets.UTF_8);
    }

    private static void flushRedisActivity(StringRedisTemplate redis, long id) {
        redis.delete(List.of(
            "ux:reserve:{" + id + "}:stock",
            "ux:reserve:{" + id + "}:users",
            "ux:reserve:{" + id + "}:requests",
            "ux:reserve:{" + id + "}:pending",
            "ux:reserve:{" + id + "}:epoch",
            "ux:sold:{" + id + "}"
        ));
    }

    private static String readProcessOutput(Process p) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (var br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        }
        return sb.toString();
    }
}
