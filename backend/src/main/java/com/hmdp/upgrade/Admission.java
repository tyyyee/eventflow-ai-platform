package com.hmdp.upgrade;

import java.sql.Timestamp;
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

    private record BacklogSnapshot(long total, long oldestAgeSeconds, long sampledAtNanos) {}

    private static final long STALE_FAIL_CLOSED_NANOS = TimeUnitNanos.seconds(5);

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

    private BacklogSnapshot currentBacklog() {
        long nowNanos = System.nanoTime();
        long refreshNanos = Math.max(1L, backlogSampleMs) * 1_000_000L;
        BacklogSnapshot current = backlogSnapshot;
        if (current != null && nowNanos - current.sampledAtNanos() < refreshNanos) {
            return current;
        }
        synchronized (sampleLock) {
            current = backlogSnapshot;
            nowNanos = System.nanoTime();
            if (current != null && nowNanos - current.sampledAtNanos() < refreshNanos) {
                return current;
            }
            try {
                BacklogSnapshot fresh = queryBacklog(nowNanos);
                backlogSnapshot = fresh;
                return fresh;
            } catch (RuntimeException unavailable) {
                if (current != null && nowNanos - current.sampledAtNanos() <= STALE_FAIL_CLOSED_NANOS) {
                    return current;
                }
                throw unavailable;
            }
        }
    }

    private BacklogSnapshot queryBacklog(long sampledAtNanos) {
        var row = db.queryForMap(
            "SELECT COUNT(*) AS total, MIN(created_at) AS oldest, CURRENT_TIMESTAMP(3) AS now_ts "
                + "FROM ux_request WHERE state='ACCEPTED'"
        );
        long total = ((Number) row.get("total")).longValue();
        long oldestAgeSeconds = 0L;
        if (row.get("oldest") != null) {
            var oldestTime = toInstant(row.get("oldest"));
            var nowTime = toInstant(row.get("now_ts"));
            oldestAgeSeconds = Math.max(0L, Duration.between(oldestTime, nowTime).getSeconds());
        }
        return new BacklogSnapshot(total, oldestAgeSeconds, sampledAtNanos);
    }

    private static java.time.Instant toInstant(Object value) {
        if (value instanceof Timestamp ts) {
            return ts.toInstant();
        }
        if (value instanceof java.time.OffsetDateTime odt) {
            return odt.toInstant();
        }
        if (value instanceof java.time.LocalDateTime ldt) {
            return ldt.atZone(java.time.ZoneId.systemDefault()).toInstant();
        }
        if (value instanceof java.time.Instant instant) {
            return instant;
        }
        return Timestamp.valueOf(value.toString()).toInstant();
    }

    @Scheduled(fixedDelayString = "${upgrade.backlog-sample-ms:250}")
    public void sampleBacklog() {
        if (!jobs || db == null) {
            return;
        }
        synchronized (sampleLock) {
            try {
                backlogSnapshot = queryBacklog(System.nanoTime());
            } catch (RuntimeException ignored) {
                // Keep previous snapshot until stale fail-closed window expires.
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

    private static final class TimeUnitNanos {
        private static long seconds(long s) {
            return s * 1_000_000_000L;
        }
    }
}
