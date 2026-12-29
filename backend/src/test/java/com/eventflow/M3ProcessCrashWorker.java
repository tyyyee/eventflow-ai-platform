package com.eventflow;

import java.time.Instant;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Isolated child JVM worker for M3 B5 real-process crash & restart verification.
 * Mode "crash-after-charge": executes mandate waitlist -> order -> payment -> ux_sandbox_charge COMMIT,
 * then immediately invokes Runtime.getRuntime().halt(137) BEFORE writing ux_payment_receipt or updating execution state.
 * Mode "recover": boots a fresh JVM process and runs TradeMandates.sweepExpiriesAndRecover() to converge the crashed execution.
 */
public final class M3ProcessCrashWorker {
    public static void main(String[] args) throws Exception {
        String mode = args[0];
        String jdbcUrl = System.getenv("M3_CRASH_DB_URL");
        String dbUser = System.getenv("M3_CRASH_DB_USER");
        String dbPass = System.getenv("M3_CRASH_DB_PASS");
        String redisHost = System.getenv().getOrDefault("REDIS_HOST", "127.0.0.1");
        int redisPort = Integer.parseInt(System.getenv("REDIS_PORT"));
        String redisPass = System.getenv("UPGRADE_REDIS_PASSWORD");
        int redisDb = Integer.parseInt(System.getenv().getOrDefault("UPGRADE_TEST_REDIS_DB", "14"));
        long pid = ProcessHandle.current().pid();

        var hCfg = new com.zaxxer.hikari.HikariConfig();
        hCfg.setJdbcUrl(jdbcUrl);
        hCfg.setUsername(dbUser);
        hCfg.setPassword(dbPass);
        hCfg.setMaximumPoolSize(4);
        var ds = new com.zaxxer.hikari.HikariDataSource(hCfg);

        var rCfg = new RedisStandaloneConfiguration(redisHost, redisPort);
        rCfg.setDatabase(redisDb);
        if (redisPass != null && !redisPass.isEmpty()) rCfg.setPassword(redisPass);
        var rFactory = new LettuceConnectionFactory(rCfg);
        rFactory.afterPropertiesSet();
        var redis = new StringRedisTemplate(rFactory);
        redis.afterPropertiesSet();

        JdbcTemplate db = new JdbcTemplate(ds);
        Transactions tx = new Transactions(new DataSourceTransactionManager(ds));
        Trading trading = new Trading(db, tx);
        ReflectionTestUtils.setField(trading, "closeTasks", new CloseTasks(db));
        Payments payments = new Payments(db, tx, trading);
        MandateLedger ledger = new MandateLedger(db);
        Reservations reservations = new Reservations(redis, db, trading, tx);
        Admission admission = new Admission(redis, db, 1000, 1000, 50000, 600);
        TradeMandates mandates = new TradeMandates(db, tx, trading, reservations, admission, payments, ledger);
        mandates.configure(true, false, true, 15, 10);
        Waitlists waitlists = new Waitlists(db, tx, reservations, admission, trading, true);
        ReflectionTestUtils.setField(waitlists, "tradeMandates", mandates);

        if ("crash-after-charge".equals(mode)) {
            ledger.setFaultInjector(new MandateLedger.FaultInjector() {
                @Override
                public void afterCommit(MandateLedger.ChargeRecord record) {
                    System.out.println("CRASH_WORKER_PID=" + pid + " HALTING_AFTER_CHARGE_COMMIT channelId=" + record.channelId());
                    System.out.flush();
                    Runtime.getRuntime().halt(137);
                }
            });

            // Step 1: promote waitlist entry (claims mandate -> accepts request)
            waitlists.promote();
            // Step 2: synchronously process accepted request into PENDING_CONFIRM order
            var reqs = db.queryForList("SELECT id,request_id,activity_id FROM ux_outbox");
            for (var r : reqs) {
                trading.process(new Trading.Event(1, r.get("id").toString(), r.get("request_id").toString(), ((Number) r.get("activity_id")).longValue()));
            }
            reservations.drainActions();
            // Step 3: drive mandate execution -> commits ux_sandbox_charge CHARGED -> HALTS JVM with exit code 137!
            var exec = db.queryForMap("SELECT authorization_id,execution_id FROM ux_auth_execution LIMIT 1");
            String authId = exec.get("authorization_id").toString();
            String execId = exec.get("execution_id").toString();
            db.update("UPDATE ux_auth_execution SET next_retry_at=DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND),lease_until=NULL,lease_owner=NULL WHERE execution_id=?", execId);
            long fence = mandates.takeOverLease(authId, execId, "crash-pid-" + pid);
            mandates.drive(execId, "crash-pid-" + pid, fence);
            System.out.println("CRASH_WORKER_ERROR=DID_NOT_HALT");
            System.exit(2);
        } else if ("recover".equals(mode)) {
            System.out.println("RECOVER_WORKER_PID=" + pid + " STARTING_RECOVERY");
            mandates.sweepExpiriesAndRecover();
            System.out.println("RECOVER_WORKER_PID=" + pid + " DONE AT=" + Instant.now());
            ds.close();
            rFactory.destroy();
            System.exit(0);
        } else {
            throw new IllegalArgumentException("Unknown mode: " + mode);
        }
    }
}
