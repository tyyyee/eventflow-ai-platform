package com.eventflow;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Independent, bounded sweep of business truth, not a scan of the task queues. */
@Component
@ConditionalOnProperty(name = "upgrade.core32.enabled", havingValue = "false", matchIfMissing = true)
public class TradeReconciliation {
    public record Key(long user, String request) {}

    public interface Source {
        String mode();
        int partitions();
        boolean active();
        default List<Key> priority(int partition, int limit) { return List.of(); }
        List<Key> page(int partition, String after, int limit);
        void inspect(Key key, Reporter reporter);
    }

    public interface Reporter {
        void issue(String kind, String detail, boolean manual, Runnable repair);
        default void verifiedScope(String scope) {}
    }

    private final JdbcTemplate db;
    private final List<Source> sources;
    private final TransactionTemplate auditTx;
    private int partition;

    @Value("${upgrade.jobs:true}")
    private boolean jobs = true;
    @Value("${upgrade.reconciliation.enabled:true}")
    private boolean enabled = true;
    @Value("${upgrade.reconciliation.batch:50}")
    private int batch = 50;
    @Value("${upgrade.reconciliation.partitions-per-tick:4}")
    private int partitionsPerTick = 4;

    public final LongAdder scanned = new LongAdder();
    public final LongAdder failures = new LongAdder();

    public TradeReconciliation(JdbcTemplate db, List<Source> sources) {
        this.db = db;
        this.sources = sources;
        this.auditTx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        this.auditTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.auditTx.setTimeout(5);
    }

    private int persist(String sql, Object... args) {
        Integer changed = auditTx.execute(status -> db.update(sql, args));
        return changed == null ? 0 : changed;
    }

    @PostConstruct
    void validate() {
        if (batch < 1 || batch > 200 || partitionsPerTick < 1 || partitionsPerTick > 32) {
            throw new IllegalArgumentException("Invalid reconciliation scan bounds");
        }
    }

    @Scheduled(fixedDelayString = "${upgrade.reconciliation.interval-ms:5000}")
    public void tick() {
        if (!jobs || !enabled) {
            return;
        }
        for (var source : sources) {
            for (int i = 0; i < Math.min(partitionsPerTick, source.partitions()); i++) {
                try {
                    if (source.active()) {
                        sweep(source, Math.floorMod(partition++, source.partitions()), batch);
                    }
                } catch (RuntimeException failure) {
                    failures.increment();
                }
            }
        }
    }

    public int sweep(Source source, int part, int limit) {
        if (part < 0 || part >= source.partitions() || limit < 1 || limit > 200) {
            throw new IllegalArgumentException("Invalid reconciliation page");
        }
        if (!source.active()) {
            return 0;
        }
        db.update(
            "INSERT IGNORE INTO ux_trade_reconcile_cursor(mode,partition_id) VALUES(?,?)",
            source.mode(),
            part
        );
        String owner = UUID.randomUUID().toString();
        if (db.update(
            "UPDATE ux_trade_reconcile_cursor SET owner=?,lease_until=TIMESTAMPADD(SECOND,60,CURRENT_TIMESTAMP(3)) "
                + "WHERE mode=? AND partition_id=? AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP(3))",
            owner,
            source.mode(),
            part
        ) != 1) {
            return 0;
        }
        try {
            var inspectedResults = new java.util.HashMap<Key, Boolean>();
            for (var key : source.priority(part, limit)) {
                if (!renewLease(source.mode(), part, owner)) {
                    return 0;
                }
                inspectedResults.put(key, inspect(source, key));
            }
            String after = db.queryForObject(
                "SELECT last_id FROM ux_trade_reconcile_cursor WHERE mode=? AND partition_id=?",
                String.class,
                source.mode(),
                part
            );
            var rows = source.page(part, after == null ? "" : after, limit);
            boolean pageBlocked = false;
            for (var key : rows) {
                // Renew before every request; lease-owner CAS prevents stale workers advancing the cursor.
                if (!renewLease(source.mode(), part, owner)) {
                    return 0;
                }
                Boolean prior = inspectedResults.get(key);
                boolean ok = prior != null ? prior : inspect(source, key);
                if (!ok) {
                    // Continue checking healthy items in this page, but never advance last_id past failed data.
                    pageBlocked = true;
                } else if (!pageBlocked) {
                    if (db.update(
                        "UPDATE ux_trade_reconcile_cursor SET last_id=?,updated_at=CURRENT_TIMESTAMP(3) "
                            + "WHERE mode=? AND partition_id=? AND owner=? AND lease_until>CURRENT_TIMESTAMP(3)",
                        key.request(),
                        source.mode(),
                        part,
                        owner
                    ) != 1) {
                        return 0;
                    }
                }
            }
            if (rows.isEmpty()) {
                db.update(
                    "UPDATE ux_trade_reconcile_cursor SET last_id='' WHERE mode=? AND partition_id=? AND owner=? AND lease_until>CURRENT_TIMESTAMP(3)",
                    source.mode(),
                    part,
                    owner
                );
            }
            return rows.size();
        } finally {
            try {
                db.update(
                    "UPDATE ux_trade_reconcile_cursor SET owner=NULL,lease_until=NULL WHERE mode=? AND partition_id=? AND owner=?",
                    source.mode(),
                    part,
                    owner
                );
            } catch (RuntimeException ignored) {
                // Lease will naturally expire after 60s if the database is temporarily unreachable.
            }
        }
    }

    private boolean renewLease(String mode, int part, String owner) {
        return db.update(
            "UPDATE ux_trade_reconcile_cursor SET lease_until=TIMESTAMPADD(SECOND,60,CURRENT_TIMESTAMP(3)) "
                + "WHERE mode=? AND partition_id=? AND owner=? AND lease_until>CURRENT_TIMESTAMP(3)",
            mode,
            part,
            owner
        ) == 1;
    }

    private static String truncateCode(String value) {
        return value.length() <= 120 ? value : value.substring(0, 120);
    }

    private static String scopeOf(String kind) {
        if ("INSPECTION_FAILED".equals(kind)) {
            return "INSPECTION";
        }
        if ("REQUEST_ORDER_MISMATCH".equals(kind) || "UNKNOWN_ORDER_STATE".equals(kind) || "UNKNOWN_REQUEST_STATE".equals(kind)) {
            return "STRUCTURE";
        }
        if ("ACCEPTED_OVERDUE".equals(kind) || "OUTBOX_MISSING".equals(kind) || "OUTBOX_NO_RESULT".equals(kind) || "OUTBOX_PENDING".equals(kind)) {
            return "ACCEPTED";
        }
        if ("CLOSE_TASK_MISSING".equals(kind) || "CLOSE_MARKED_DONE".equals(kind) || "ORDER_OVERDUE".equals(kind)) {
            return "CLOSE_TASK";
        }
        if (kind.startsWith("ACTION_MISSING_") || kind.startsWith("ACTION_PENDING_")) {
            return "INVENTORY_ACTION";
        }
        if ("STOCK_TOTAL_MISMATCH".equals(kind)) {
            return "STOCK_INVARIANT";
        }
        if (kind.startsWith("PAYMENT_") || kind.startsWith("RECEIPT_") || "APPLIED_PAYMENT_MISMATCH".equals(kind)
            || "MULTIPLE_APPLIED_RECEIPTS".equals(kind) || "PAID_WITHOUT_RECEIPT".equals(kind)
            || kind.startsWith("REFUND_") || "UNKNOWN_RECEIPT_OUTCOME".equals(kind) || kind.startsWith("CHANNEL_")) {
            return "PAYMENT";
        }
        return "UNKNOWN";
    }

    private boolean inspect(Source source, Key key) {
        var seen = new HashSet<String>();
        var verifiedScopes = new HashSet<String>();
        var attemptedRepairs = new java.util.ArrayList<String>();
        var reporter = new Reporter() {
            @Override
            public void issue(String kind, String detail, boolean manual, Runnable repair) {
                seen.add(kind);
                boolean waiting = kind.equals("OUTBOX_PENDING")
                    || kind.startsWith("ACTION_PENDING_")
                    || kind.startsWith("REFUND_PENDING_");
                if (manual) {
                    persist(
                        "INSERT INTO ux_trade_reconcile_issue(mode,user_id,request_id,kind,status,detail,first_seen,last_seen) "
                            + "VALUES(?,?,?,?,?,?,CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3)) "
                            + "ON DUPLICATE KEY UPDATE status=VALUES(status),detail=VALUES(detail),last_seen=CURRENT_TIMESTAMP(3),resolved_at=NULL,error_code=NULL",
                        source.mode(),
                        key.user(),
                        key.request(),
                        kind,
                        waiting ? "WAITING" : "MANUAL",
                        detail
                    );
                    return;
                }
                // Record as uncommitted ERROR before running repair inside outer tx.
                // Promote to REPAIR_PENDING only after source.inspect() returns (outer tx committed).
                persist(
                    "INSERT INTO ux_trade_reconcile_issue(mode,user_id,request_id,kind,status,detail,attempts,error_code,first_seen,last_seen) "
                        + "VALUES(?,?,?,?,'ERROR',?,1,'REPAIR_UNCOMMITTED',CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3)) "
                        + "ON DUPLICATE KEY UPDATE status='ERROR',detail=VALUES(detail),attempts=attempts+1,error_code='REPAIR_UNCOMMITTED',last_seen=CURRENT_TIMESTAMP(3),resolved_at=NULL",
                    source.mode(),
                    key.user(),
                    key.request(),
                    kind,
                    detail
                );
                attemptedRepairs.add(kind);
                repair.run();
            }

            @Override
            public void verifiedScope(String scope) {
                verifiedScopes.add(scope);
            }
        };
        try {
            source.inspect(key, reporter);
        } catch (RuntimeException failure) {
            failures.increment();
            String rolledBackCode = truncateCode("ROLLED_BACK:" + failure.getClass().getSimpleName());
            for (String kind : attemptedRepairs) {
                try {
                    persist(
                        "UPDATE ux_trade_reconcile_issue SET status='ERROR',error_code=?,last_seen=CURRENT_TIMESTAMP(3),resolved_at=NULL "
                            + "WHERE mode=? AND user_id=? AND request_id=? AND kind=?",
                        rolledBackCode,
                        source.mode(),
                        key.user(),
                        key.request(),
                        kind
                    );
                } catch (RuntimeException secondary) {
                    failures.increment();
                }
            }
            try {
                persist(
                    "INSERT INTO ux_trade_reconcile_issue(mode,user_id,request_id,kind,status,detail,error_code,first_seen,last_seen) "
                        + "VALUES(?,?,?,'INSPECTION_FAILED','ERROR','Inspection incomplete; no resolution inferred',?,CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3)) "
                        + "ON DUPLICATE KEY UPDATE status='ERROR',error_code=VALUES(error_code),last_seen=CURRENT_TIMESTAMP(3),resolved_at=NULL",
                    source.mode(),
                    key.user(),
                    key.request(),
                    truncateCode(failure.getClass().getSimpleName())
                );
            } catch (RuntimeException secondary) {
                failures.increment();
            }
            return false;
        }

        // Phase 2: outer business transaction already committed. Never record post-commit audit failures as ROLLED_BACK.
        boolean auditOk = true;
        for (String kind : attemptedRepairs) {
            try {
                persist(
                    "UPDATE ux_trade_reconcile_issue SET status='REPAIR_PENDING',error_code=NULL "
                        + "WHERE mode=? AND user_id=? AND request_id=? AND kind=?",
                    source.mode(),
                    key.user(),
                    key.request(),
                    kind
                );
            } catch (RuntimeException auditFailure) {
                auditOk = false;
                failures.increment();
                String auditCode = truncateCode("AUDIT_FAILED:" + auditFailure.getClass().getSimpleName());
                try {
                    persist(
                        "UPDATE ux_trade_reconcile_issue SET status='ERROR',error_code=?,last_seen=CURRENT_TIMESTAMP(3),resolved_at=NULL "
                            + "WHERE mode=? AND user_id=? AND request_id=? AND kind=?",
                        auditCode,
                        source.mode(),
                        key.user(),
                        key.request(),
                        kind
                    );
                } catch (RuntimeException secondary) {
                    failures.increment();
                }
            }
        }
        if (!auditOk) {
            try {
                persist(
                    "INSERT INTO ux_trade_reconcile_issue(mode,user_id,request_id,kind,status,detail,error_code,first_seen,last_seen) "
                        + "VALUES(?,?,?,'INSPECTION_FAILED','ERROR','Business committed; post-commit audit update failed','AUDIT_FAILED',CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3)) "
                        + "ON DUPLICATE KEY UPDATE status='ERROR',detail=VALUES(detail),error_code=VALUES(error_code),last_seen=CURRENT_TIMESTAMP(3),resolved_at=NULL",
                    source.mode(),
                    key.user(),
                    key.request()
                );
            } catch (RuntimeException secondary) {
                failures.increment();
            }
            return false;
        }
        // Repair submission is not resolution. Only a later successful check of that scope can resolve it.
        try {
            boolean scoped = !verifiedScopes.isEmpty();
            for (String kind : db.queryForList(
                "SELECT kind FROM ux_trade_reconcile_issue WHERE mode=? AND user_id=? AND request_id=? AND status<>'RESOLVED'",
                String.class,
                source.mode(),
                key.user(),
                key.request()
            )) {
                if (seen.contains(kind)) {
                    continue;
                }
                boolean canResolve = "INSPECTION_FAILED".equals(kind) || !scoped || verifiedScopes.contains(scopeOf(kind));
                if (canResolve) {
                    persist(
                        "UPDATE ux_trade_reconcile_issue SET status='RESOLVED',resolved_at=CURRENT_TIMESTAMP(3),error_code=NULL "
                            + "WHERE mode=? AND user_id=? AND request_id=? AND kind=?",
                        source.mode(),
                        key.user(),
                        key.request(),
                        kind
                    );
                }
            }
            scanned.increment();
            return true;
        } catch (RuntimeException auditFailure) {
            failures.increment();
            try {
                persist(
                    "INSERT INTO ux_trade_reconcile_issue(mode,user_id,request_id,kind,status,detail,error_code,first_seen,last_seen) "
                        + "VALUES(?,?,?,'INSPECTION_FAILED','ERROR','Business committed; post-commit audit resolution failed',?,CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3)) "
                        + "ON DUPLICATE KEY UPDATE status='ERROR',detail=VALUES(detail),error_code=VALUES(error_code),last_seen=CURRENT_TIMESTAMP(3),resolved_at=NULL",
                    source.mode(),
                    key.user(),
                    key.request(),
                    truncateCode("AUDIT_FAILED:" + auditFailure.getClass().getSimpleName())
                );
            } catch (RuntimeException secondary) {
                failures.increment();
            }
            return false;
        }
    }

    public Object summary() {
        return Map.of(
            "scanned", scanned.sum(),
            "failures", failures.sum(),
            "issues", db.queryForList("SELECT mode,status,COUNT(*) total FROM ux_trade_reconcile_issue GROUP BY mode,status"),
            "cursors", db.queryForList("SELECT mode,partition_id,last_id,updated_at FROM ux_trade_reconcile_cursor")
        );
    }

    public Object issues(String status, int page) {
        if (!List.of("MANUAL", "ERROR", "WAITING", "REPAIR_PENDING", "RESOLVED").contains(status) || page < 1 || page > 500) {
            throw new Problem(400, "INVALID_FILTER");
        }
        return db.queryForList(
            "SELECT * FROM ux_trade_reconcile_issue WHERE status=? ORDER BY last_seen DESC,mode,user_id,request_id,kind LIMIT 50 OFFSET ?",
            status,
            (page - 1) * 50
        );
    }
}

@RestController
@ConditionalOnProperty(name = "upgrade.core32.enabled", havingValue = "false", matchIfMissing = true)
@RequestMapping("/v2/admin/reconciliation")
class TradeReconciliationApi {
    private final TradeReconciliation audit;

    TradeReconciliationApi(TradeReconciliation audit) {
        this.audit = audit;
    }

    @GetMapping
    Object summary() {
        return audit.summary();
    }

    @GetMapping("/issues")
    Object issues(@RequestParam(defaultValue = "MANUAL") String status, @RequestParam(defaultValue = "1") int page) {
        return audit.issues(status, page);
    }
}
