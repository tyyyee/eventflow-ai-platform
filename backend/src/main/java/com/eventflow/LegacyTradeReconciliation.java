package com.eventflow;

import java.util.LinkedHashSet;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "upgrade.core32.enabled", havingValue = "false", matchIfMissing = true)
public class LegacyTradeReconciliation implements TradeReconciliation.Source {
    private final JdbcTemplate db;
    private final Transactions tx;
    private final Trading trading;
    private final CoreModeGate gate;

    public LegacyTradeReconciliation(JdbcTemplate db, Transactions tx, Trading trading, CoreModeGate gate) {
        this.db = db;
        this.tx = tx;
        this.trading = trading;
        this.gate = gate;
    }

    @Override
    public String mode() {
        return "LEGACY";
    }

    @Override
    public int partitions() {
        return 1;
    }

    @Override
    public boolean active() {
        try {
            if (gate != null) {
                gate.legacy();
            }
            return true;
        } catch (Problem paused) {
            return false;
        }
    }

    @Override
    public List<TradeReconciliation.Key> page(int part, String after, int limit) {
        return db.query(
            "SELECT user_id,id FROM ux_request WHERE id>? ORDER BY id LIMIT ?",
            (r, n) -> new TradeReconciliation.Key(r.getLong(1), r.getString(2)),
            after,
            limit
        );
    }

    @Override
    public List<TradeReconciliation.Key> priority(int part, int limit) {
        var keys = new LinkedHashSet<TradeReconciliation.Key>();
        keys.addAll(db.query(
            "SELECT user_id,id FROM ux_request WHERE state='ACCEPTED' AND created_at<TIMESTAMPADD(SECOND,-30,CURRENT_TIMESTAMP(3)) ORDER BY deadline,id LIMIT ?",
            (r, n) -> new TradeReconciliation.Key(r.getLong(1), r.getString(2)),
            limit
        ));
        keys.addAll(db.query(
            "SELECT user_id,request_id FROM ux_order WHERE state='PENDING_CONFIRM' AND confirm_until<=CURRENT_TIMESTAMP(3) ORDER BY confirm_until,id LIMIT ?",
            (r, n) -> new TradeReconciliation.Key(r.getLong(1), r.getString(2)),
            limit
        ));
        return keys.stream().limit(limit).toList();
    }

    @Override
    public void inspect(TradeReconciliation.Key key, TradeReconciliation.Reporter report) {
        tx.run(() -> {
            if (gate != null) {
                gate.legacy();
            }
            var initial = trading.result(key.user(), key.request());
            db.queryForList("SELECT id FROM ux_activity WHERE id=? FOR UPDATE", initial.activityId());
            var rows = db.queryForList("SELECT * FROM ux_request WHERE id=? AND user_id=? FOR UPDATE", key.request(), key.user());
            if (rows.isEmpty()) {
                return null;
            }
            var request = rows.get(0);
            TradeChecks.inspect(
                db,
                db,
                false,
                key.user(),
                request,
                report,
                () -> trading.expireAccepted(key.user(), key.request()),
                () -> trading.transition(key.user(), key.request(), "expire")
            );
            var a = db.queryForMap(
                "SELECT capacity,available,(SELECT COUNT(*) FROM ux_order WHERE activity_id=? AND state IN ('PENDING_CONFIRM','CONFIRMED')) held FROM ux_activity WHERE id=?",
                initial.activityId(),
                initial.activityId()
            );
            if (((Number) a.get("available")).longValue() + ((Number) a.get("held")).longValue() != ((Number) a.get("capacity")).longValue()) {
                report.issue("STOCK_TOTAL_MISMATCH", "Database inventory invariant failed; automatic stock overwrite forbidden", true, () -> {});
            }
            report.verifiedScope("STOCK_INVARIANT");
            return null;
        });
    }
}
