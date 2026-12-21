package com.hmdp.upgrade;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class Admission {
    static final DefaultRedisScript<Long> WINDOW = new DefaultRedisScript<>("""
        local u=tonumber(redis.call('GET',KEYS[1]) or '0')
        local a=tonumber(redis.call('GET',KEYS[2]) or '0')
        if u>=tonumber(ARGV[1]) or a>=tonumber(ARGV[2]) then return 0 end
        if redis.call('INCR',KEYS[1])==1 then redis.call('PEXPIRE',KEYS[1],1000) end
        if redis.call('INCR',KEYS[2])==1 then redis.call('PEXPIRE',KEYS[2],1000) end
        return 1
        """, Long.class);

    record BacklogSnapshot(long total, long oldestAgeSeconds, long sampledAtNanos) {}

    static final long STALE_FAIL_CLOSED_NANOS = 5_000_000_000L;
    private static final long FAILURE_BACKOFF_NANOS = 250_000_000L;

    private final StringRedisTemplate redis;
    private final JdbcTemplate db;
    private final int userRate;
    private final int activityRate;
    private final int limit;
    private final int oldest;
    private final Semaphore slots = new Semaphore(16);
    private final Object sampleLock = new Object();

    @Value("${upgrade.backlog-sample-ms:250}")
    private long backlogSampleMs = 250L;

    @Value("${upgrade.jobs:true}")
    private boolean jobs = true;

    private volatile BacklogSnapshot backlogSnapshot;
    private volatile long nextFailureRetryAtNanos;

    public Admission(
        StringRedisTemplate redis,
        JdbcTemplate db,
        @Value("${upgrade.rate-user:5}") int userRate,
        @Value("${upgrade.rate-activity:200}") int activityRate,
        @Value("${upgrade.backlog-limit:5000}") int limit,
        @Value("${upgrade.oldest-seconds:60}") int oldest
    ) {
        this.redis = redis;
        this.db = db;
        this.userRate = userRate;
        this.activityRate = activityRate;
        this.limit = limit;
        this.oldest = oldest;
    }

    public void enter(long user, long activity) {
        if (!slots.tryAcquire()) {
            throw new Problem(503, "ADMISSION_BUSY");
        }
        try {
            String base = "ux:rate:{" + activity + "}";
            Long ok = redis.execute(
                WINDOW,
                List.of(base + ":user:" + user, base + ":activity"),
                "" + userRate,
                "" + activityRate
            );
            if (!Long.valueOf(1).equals(ok)) {
                throw new Problem(429, "RATE_LIMITED");
            }
            if (Boolean.TRUE.equals(redis.hasKey("ux:sold:{" + activity + "}"))) {
                throw new Problem(409, "SOLD_OUT_HINT");
            }
            BacklogSnapshot snapshot = currentBacklog();
            if (snapshot.total() >= limit) {
                throw new Problem(503, "BACKLOG_FULL");
            }
            if (snapshot.oldestAgeSeconds() >= oldest) {
                throw new Problem(503, "BACKLOG_TOO_OLD");
            }
        } catch (Exception e) {
            slots.release();
            if (e instanceof Problem p) {
                throw p;
            }
            throw new Problem(503, "ADMISSION_UNAVAILABLE");
        }
    }

    long nanoTime() {
        return System.nanoTime();
    }

    int availablePermits() {
        return slots.availablePermits();
    }

    private BacklogSnapshot currentBacklog() {
        long nowNanos = nanoTime();
        long refreshNanos = Math.min(Math.max(1L, backlogSampleMs) * 1_000_000L, STALE_FAIL_CLOSED_NANOS);
        BacklogSnapshot current = backlogSnapshot;
        if (current != null && nowNanos - current.sampledAtNanos() < refreshNanos) {
            return current;
        }
        synchronized (sampleLock) {
            current = backlogSnapshot;
            nowNanos = nanoTime();
            if (current != null && nowNanos - current.sampledAtNanos() < refreshNanos) {
                return current;
            }
            // During brief failure backoff, do not stampede DB serially; return snapshot only if strictly within 5s.
            if (nowNanos < nextFailureRetryAtNanos) {
                if (current != null && nowNanos - current.sampledAtNanos() <= STALE_FAIL_CLOSED_NANOS) {
                    return current;
                }
                throw new Problem(503, "ADMISSION_UNAVAILABLE");
            }
            try {
                BacklogSnapshot fresh = queryBacklog();
                backlogSnapshot = fresh;
                nextFailureRetryAtNanos = 0L;
                return fresh;
            } catch (RuntimeException unavailable) {
                long failedAtNanos = nanoTime();
                nextFailureRetryAtNanos = failedAtNanos + FAILURE_BACKOFF_NANOS;
                if (current != null && failedAtNanos - current.sampledAtNanos() <= STALE_FAIL_CLOSED_NANOS) {
                    return current;
                }
                throw unavailable;
            }
        }
    }

    /**
     * Computes backlog age entirely inside the database session timezone (UTC in MySQL) so JVM
     * timezone differences (e.g., GMT+08:00 vs UTC) never skew oldestAgeSeconds.
     */
    private BacklogSnapshot queryBacklog() {
        var row = db.queryForMap(
            "SELECT COUNT(*) AS total, "
                + "COALESCE(TIMESTAMPDIFF(SECOND, MIN(created_at), CURRENT_TIMESTAMP(3)), 0) AS oldest_age_seconds "
                + "FROM ux_request WHERE state='ACCEPTED'"
        );
        long total = ((Number) row.get("total")).longValue();
        long oldestAgeSeconds = Math.max(0L, ((Number) row.get("oldest_age_seconds")).longValue());
        return new BacklogSnapshot(total, oldestAgeSeconds, nanoTime());
    }

    @Scheduled(fixedDelayString = "${upgrade.backlog-sample-ms:250}")
    public void sampleBacklog() {
        if (!jobs || db == null) {
            return;
        }
        synchronized (sampleLock) {
            try {
                backlogSnapshot = queryBacklog();
                nextFailureRetryAtNanos = 0L;
            } catch (RuntimeException ignored) {
                nextFailureRetryAtNanos = nanoTime() + FAILURE_BACKOFF_NANOS;
            }
        }
    }

    public void leave() {
        slots.release();
    }

    public void soldOut(long activity) {
        try {
            redis.opsForValue().set("ux:sold:{" + activity + "}", "1", Duration.ofSeconds(2));
        } catch (Exception ignored) {
            // A hint failure must not roll back a committed order.
        }
    }
}
