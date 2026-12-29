package com.eventflow;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Bounded concurrency and per-(client, user) rate isolation for Agent/MCP tool calls and model inference.
 * Keeps Agent traffic isolated from ordinary trading admission and database connections.
 * Metrics tags are strictly bounded to lane + outcome (never userId/orderId/authorizationId).
 */
@Component
public class AgentIsolationGuard {
    public enum Lane {
        TOOL_QUERY,
        TOOL_DRAFT,
        MODEL_INFERENCE
    }

    private record Window(long minuteBucket, AtomicInteger count) {}

    private volatile boolean enabled = true;
    private volatile long acquireTimeoutMs = 100;
    private volatile int queryRatePerMin = 30;
    private volatile int draftRatePerMin = 10;
    private volatile int modelRatePerMin = 15;

    private final EnumMap<Lane, Semaphore> semaphores = new EnumMap<>(Lane.class);
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    @Autowired(required = false)
    private MeterRegistry meters;

    public AgentIsolationGuard(
        @Value("${upgrade.agent-isolation.enabled:true}") boolean enabled,
        @Value("${upgrade.agent-isolation.query-concurrency:8}") int queryConcurrency,
        @Value("${upgrade.agent-isolation.draft-concurrency:4}") int draftConcurrency,
        @Value("${upgrade.agent-isolation.model-concurrency:4}") int modelConcurrency,
        @Value("${upgrade.agent-isolation.acquire-timeout-ms:100}") long acquireTimeoutMs,
        @Value("${upgrade.agent-isolation.query-rate-per-min:30}") int queryRatePerMin,
        @Value("${upgrade.agent-isolation.draft-rate-per-min:10}") int draftRatePerMin,
        @Value("${upgrade.agent-isolation.model-rate-per-min:15}") int modelRatePerMin
    ) {
        this.enabled = enabled;
        this.acquireTimeoutMs = Math.max(1, acquireTimeoutMs);
        this.queryRatePerMin = Math.max(1, queryRatePerMin);
        this.draftRatePerMin = Math.max(1, draftRatePerMin);
        this.modelRatePerMin = Math.max(1, modelRatePerMin);
        semaphores.put(Lane.TOOL_QUERY, new Semaphore(Math.max(1, queryConcurrency), true));
        semaphores.put(Lane.TOOL_DRAFT, new Semaphore(Math.max(1, draftConcurrency), true));
        semaphores.put(Lane.MODEL_INFERENCE, new Semaphore(Math.max(1, modelConcurrency), true));
    }

    public void configure(boolean enabled, int queryConc, int draftConc, int modelConc, long acquireTimeoutMs, int queryRate, int draftRate) {
        this.enabled = enabled;
        this.acquireTimeoutMs = Math.max(1, acquireTimeoutMs);
        this.queryRatePerMin = Math.max(1, queryRate);
        this.draftRatePerMin = Math.max(1, draftRate);
        semaphores.put(Lane.TOOL_QUERY, new Semaphore(Math.max(1, queryConc), true));
        semaphores.put(Lane.TOOL_DRAFT, new Semaphore(Math.max(1, draftConc), true));
        semaphores.put(Lane.MODEL_INFERENCE, new Semaphore(Math.max(1, modelConc), true));
        windows.clear();
    }

    public <T> T execute(Lane lane, String clientId, long userId, Supplier<T> action) {
        long start = System.nanoTime();
        if (!enabled) {
            return record(lane, start, action);
        }
        checkRate(lane, clientId, userId);
        Semaphore sem = semaphores.get(lane);
        boolean acquired;
        try {
            acquired = sem.tryAcquire(acquireTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            count(lane, "interrupted");
            throw new Problem(503, "AGENT_CONCURRENCY_LIMITED");
        }
        if (!acquired) {
            count(lane, "concurrency_rejected");
            throw new Problem(503, "AGENT_CONCURRENCY_LIMITED");
        }
        try {
            return record(lane, start, action);
        } finally {
            sem.release();
        }
    }

    private void checkRate(Lane lane, String clientId, long userId) {
        long minute = System.currentTimeMillis() / 60_000L;
        if (windows.size() > 10_000) {
            windows.entrySet().removeIf(e -> e.getValue().minuteBucket() < minute);
        }
        String key = lane.name() + "|" + (clientId == null ? "web" : clientId) + "|" + userId;
        Window w = windows.compute(key, (k, old) -> old == null || old.minuteBucket() != minute
            ? new Window(minute, new AtomicInteger(0))
            : old);
        int limit = switch (lane) {
            case TOOL_QUERY -> queryRatePerMin;
            case TOOL_DRAFT -> draftRatePerMin;
            case MODEL_INFERENCE -> modelRatePerMin;
        };
        if (w.count().incrementAndGet() > limit) {
            count(lane, "rate_rejected");
            throw new Problem(429, "AGENT_RATE_LIMITED");
        }
    }

    private <T> T record(Lane lane, long startNanos, Supplier<T> action) {
        String outcome = "ok";
        try {
            return action.get();
        } catch (Problem p) {
            outcome = "problem_" + p.status;
            throw p;
        } catch (RuntimeException ex) {
            outcome = "error";
            throw ex;
        } finally {
            count(lane, outcome);
            if (meters != null) {
                Timer.builder("eventflow.agent.latency")
                    .tag("lane", lane.name())
                    .tag("outcome", outcome)
                    .register(meters)
                    .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
            }
        }
    }

    private void count(Lane lane, String outcome) {
        if (meters != null) {
            meters.counter("eventflow.agent.calls", "lane", lane.name(), "outcome", outcome).increment();
        }
    }

    public Map<String, Object> snapshot() {
        return Map.of(
            "enabled", enabled,
            "queryAvailablePermits", semaphores.get(Lane.TOOL_QUERY).availablePermits(),
            "draftAvailablePermits", semaphores.get(Lane.TOOL_DRAFT).availablePermits(),
            "modelAvailablePermits", semaphores.get(Lane.MODEL_INFERENCE).availablePermits()
        );
    }
}
