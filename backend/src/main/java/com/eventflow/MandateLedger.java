package com.eventflow;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Append-only simulated provider charge ledger (ux_sandbox_charge).
 * Models provider-side charge commit independently from merchant receipt delivery
 * so lost responses and UNKNOWN outcomes can be reproduced and recovered by channel_id.
 */
@Component
public class MandateLedger {
    public record ChargeRecord(
        String channelId,
        String executionId,
        String paymentId,
        int amountCents,
        String outcome,
        Instant createdAt
    ) {}

    public static final class ChargeUnreadableException extends RuntimeException {
        public ChargeUnreadableException(String message) {
            super(message);
        }
    }

    public static final class ChargeResponseLostException extends RuntimeException {
        public final ChargeRecord committed;

        public ChargeResponseLostException(ChargeRecord committed) {
            super("Simulated charge committed but response was lost: " + committed.channelId());
            this.committed = committed;
        }
    }

    /** Controlled test-only hook for deterministic fault injection (B4/B5/B6). */
    public interface FaultInjector {
        /** Return non-null to override default CHARGED outcome with DECLINED. */
        default String decideOutcome(String channelId, String executionId, String paymentId, int amountCents) {
            return "CHARGED";
        }

        default void beforeLookup(String channelId) {}

        default void beforeInsert(String channelId) {}

        default void afterInsertBeforeCommit(String channelId) {}

        /** Called strictly after the charge transaction commits. Throw to simulate lost response. */
        default void afterCommit(ChargeRecord record) {}
    }

    private final JdbcTemplate db;
    private volatile FaultInjector faultInjector = new FaultInjector() {};

    public MandateLedger(JdbcTemplate db) {
        this.db = db;
    }

    void setFaultInjector(FaultInjector injector) {
        this.faultInjector = injector == null ? new FaultInjector() {} : injector;
    }

    public Optional<ChargeRecord> lookup(String channelId) {
        faultInjector.beforeLookup(channelId);
        var rows = db.queryForList("SELECT * FROM ux_sandbox_charge WHERE channel_id=?", channelId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(map(rows.get(0)));
    }

    /**
     * Must be invoked inside the mandate charge decision transaction (holding ux_trade_authorization lock)
     * so revoke-first vs charge-first is strictly linearizable with zero gap.
     */
    ChargeRecord recordChargeInTx(String channelId, String executionId, String paymentId, int amountCents) {
        if (amountCents < 0) {
            throw new Problem(400, "INVALID_AMOUNT");
        }
        var existing = db.queryForList("SELECT * FROM ux_sandbox_charge WHERE channel_id=? FOR UPDATE", channelId);
        if (!existing.isEmpty()) {
            ChargeRecord prior = map(existing.get(0));
            if (!Objects.equals(prior.executionId(), executionId)
                || !Objects.equals(prior.paymentId(), paymentId)
                || prior.amountCents() != amountCents) {
                throw new Problem(409, "CHANNEL_LEDGER_MISMATCH");
            }
            return prior;
        }
        faultInjector.beforeInsert(channelId);
        String outcome = faultInjector.decideOutcome(channelId, executionId, paymentId, amountCents);
        if (!"CHARGED".equals(outcome) && !"DECLINED".equals(outcome)) {
            throw new Problem(500, "INVALID_CHARGE_OUTCOME");
        }
        db.update(
            "INSERT INTO ux_sandbox_charge(channel_id,execution_id,payment_id,amount_cents,outcome,created_at) VALUES(?,?,?,?,?,CURRENT_TIMESTAMP(3))",
            channelId, executionId, paymentId, amountCents, outcome
        );
        faultInjector.afterInsertBeforeCommit(channelId);
        return map(db.queryForMap("SELECT * FROM ux_sandbox_charge WHERE channel_id=?", channelId));
    }

    void notifyCommitted(ChargeRecord record) {
        faultInjector.afterCommit(record);
    }

    private static ChargeRecord map(java.util.Map<String, Object> row) {
        return new ChargeRecord(
            row.get("channel_id").toString(),
            row.get("execution_id").toString(),
            row.get("payment_id").toString(),
            ((Number) row.get("amount_cents")).intValue(),
            row.get("outcome").toString(),
            ((Timestamp) row.get("created_at")).toInstant()
        );
    }
}
