package com.eventflow;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * M1: Single-DB LEGACY delegated waitlist trading engine.
 * Lock DAG (never inverted):
 *   ux_trade_authorization -> ux_auth_execution -> ux_waitlist -> ux_reservation_epoch (S)
 *   Charge decision tx: ux_trade_authorization -> ux_auth_execution -> ux_activity -> ux_payment -> ux_sandbox_charge
 */
@Service
@ConditionalOnProperty(name = "upgrade.core32.enabled", havingValue = "false", matchIfMissing = true)
public class TradeMandates {
    private static final Logger LOG = LoggerFactory.getLogger(TradeMandates.class);
    static final Set<String> OPEN_STATES = Set.of("PENDING_CONFIRM", "ACTIVE", "EXECUTING", "REVIEW");
    static final Set<String> TERMINAL_STATES = Set.of("CONSUMED", "REVOKED", "EXPIRED", "CONFLICT", "CLOSED", "REFUNDED");
    static final Set<String> EXEC_TERMINAL_STATES = Set.of("NO_TRADE", "CONFLICT", "CLOSED", "APPLIED", "REFUNDED");

    public record MandateView(
        String id,
        long userId,
        long activityId,
        int quantity,
        String currency,
        int maxAmountCents,
        String state,
        String reason,
        int usedCount,
        int attemptCount,
        long version,
        String activeExecutionId,
        boolean cancelRequested,
        Instant confirmedAt,
        Instant cancelRequestedAt,
        Instant finishedAt,
        Instant expiresAt,
        Instant nextRetryAt,
        Instant updatedAt,
        String waitlistState,
        String requestState,
        String orderId,
        String orderState,
        Integer amountCents,
        String paymentId,
        String paymentState,
        String refundState,
        String notice,
        String activityTitle,
        Integer currentPriceCents,
        Instant saleEndsAt
    ) {}

    public record Claimed(
        String authorizationId,
        String executionId,
        long userId,
        long activityId,
        int maxAmountCents,
        String requestKey,
        String channelId,
        String leaseOwner,
        long fence,
        Instant expiresAt,
        Instant leaseUntil
    ) {}

    /** Controlled test-only hook for deterministic fault injection (B3-B6). */
    public interface FaultInjector {
        default void afterReserve(String executionId) {}

        default void beforeAccept(String executionId) {}

        default void afterAccept(String executionId, String requestId) {}

        default void afterOrderLinked(String executionId, String orderId) {}

        default void afterPaymentCreate(String executionId, String paymentId) {}

        default void beforeChargeDecision(String executionId) {}

        default void afterReceiptCommit(String executionId, String channelId) {}

        default void afterRefundVerified(String executionId, String channelId) {}
    }

    private final JdbcTemplate db;
    private final Transactions tx;
    private final Trading trading;
    private final Reservations reservations;
    private final Admission admission;
    private final Payments payments;
    private final MandateLedger ledger;

    @Autowired(required = false)
    private CoreModeGate coreModeGate;

    @Value("${upgrade.mandates.enabled:false}")
    private boolean enabled;

    @Value("${upgrade.mandates.drain-enabled:false}")
    private boolean drainEnabled;

    @Value("${upgrade.sandbox-payments:false}")
    private boolean sandboxPayments;

    @Value("${upgrade.core32.enabled:false}")
    private boolean core32;

    @Value("${upgrade.mandates.batch:20}")
    private int batch = 20;

    @Value("${upgrade.mandates.lease-seconds:30}")
    private int leaseSeconds = 30;

    @Value("${upgrade.mandates.max-unknown-checks:10}")
    private int maxUnknownChecks = 10;

    private volatile FaultInjector faultInjector = new FaultInjector() {};

    public TradeMandates(
        JdbcTemplate db,
        Transactions tx,
        Trading trading,
        Reservations reservations,
        Admission admission,
        Payments payments,
        MandateLedger ledger
    ) {
        this.db = db;
        this.tx = tx;
        this.trading = trading;
        this.reservations = reservations;
        this.admission = admission;
        this.payments = payments;
        this.ledger = ledger;
    }

    void setFaultInjector(FaultInjector injector) {
        this.faultInjector = injector == null ? new FaultInjector() {} : injector;
    }

    void configure(boolean enabled, boolean drainEnabled, boolean sandboxPayments, int leaseSeconds, int maxUnknownChecks) {
        this.enabled = enabled;
        this.drainEnabled = drainEnabled;
        this.sandboxPayments = sandboxPayments;
        this.leaseSeconds = leaseSeconds;
        this.maxUnknownChecks = maxUnknownChecks;
    }

    boolean isAcceptingNew() {
        return enabled && !core32 && sandboxPayments;
    }

    boolean shouldSweep() {
        return !core32 && (enabled || drainEnabled);
    }

    private void requireAcceptingNew() {
        if (!isAcceptingNew()) {
            throw new Problem(404, "MANDATES_DISABLED");
        }
        if (coreModeGate != null) {
            coreModeGate.legacy();
        }
    }

    private void requireSingleDb() {
        if (core32) {
            throw new Problem(404, "MANDATES_DISABLED");
        }
    }

    private Instant now() {
        return db.queryForObject("SELECT CURRENT_TIMESTAMP(3)", Timestamp.class).toInstant();
    }

    private static Instant ts(Map<String, Object> row, String col) {
        Object v = row.get(col);
        return v == null ? null : ((Timestamp) v).toInstant();
    }

    static String canonicalHash(long activityId, int maxAmountCents, Instant expiresAtUtcMillis) {
        String canonical = "v1|activity=" + activityId
            + "|qty=1|currency=CNY|max=" + maxAmountCents
            + "|expMs=" + expiresAtUtcMillis.toEpochMilli();
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8))
            );
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void validateCreateKey(String key) {
        if (key == null || !key.matches("[a-z0-9_-]{8,64}") || Trading.isReservedMandateKey(key)) {
            throw new Problem(400, "INVALID_CREATE_KEY");
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    public MandateView createDraft(long user, String createKey, long activityId, int maxAmountCents, Instant rawExpiresAt) {
        requireAcceptingNew();
        if (user <= 0 || activityId <= 0 || maxAmountCents <= 0 || rawExpiresAt == null) {
            throw new Problem(400, "INVALID_REQUEST");
        }
        validateCreateKey(createKey);
        Instant expiresAt = Instant.ofEpochMilli(rawExpiresAt.toEpochMilli());
        String payloadHash = canonicalHash(activityId, maxAmountCents, expiresAt);

        // 1. Replay check by (user_id, create_key) before mutability checks.
        var byKey = db.queryForList("SELECT * FROM ux_trade_authorization WHERE user_id=? AND create_key=?", user, createKey);
        if (!byKey.isEmpty()) {
            var existing = byKey.get(0);
            if (!payloadHash.equals(existing.get("payload_hash"))) {
                throw new Problem(409, "IDEMPOTENCY_CONFLICT");
            }
            return view(user, existing.get("id").toString());
        }

        // 2. Expire overdue PENDING_CONFIRM / ACTIVE open slot before checking conflicts.
        expireOpenForUserActivity(user, activityId);

        // 3. Open slot check for (user_id, activity_id).
        var open = db.queryForList(
            "SELECT * FROM ux_trade_authorization WHERE user_id=? AND activity_id=? AND state IN ('PENDING_CONFIRM','ACTIVE','EXECUTING','REVIEW')",
            user, activityId
        );
        if (!open.isEmpty()) {
            var existing = open.get(0);
            if (payloadHash.equals(existing.get("payload_hash"))) {
                return view(user, existing.get("id").toString());
            }
            throw new Problem(409, "MANDATE_EXISTS");
        }

        // 4. Activity & deadline & sold-out checks.
        Instant current = now();
        if (!expiresAt.isAfter(current)) {
            throw new Problem(400, "MANDATE_EXPIRED_TIME");
        }
        var activities = db.queryForList("SELECT available,starts_at,ends_at FROM ux_activity WHERE id=?", activityId);
        if (activities.isEmpty()) {
            throw new Problem(404, "ACTIVITY_NOT_FOUND");
        }
        var a = activities.get(0);
        Instant startsAt = ts(a, "starts_at");
        Instant endsAt = ts(a, "ends_at");
        if (current.isBefore(startsAt) || !current.isBefore(endsAt)) {
            throw new Problem(409, "ACTIVITY_CLOSED");
        }
        if (expiresAt.isAfter(endsAt)) {
            throw new Problem(400, "EXPIRES_AFTER_SALE_END");
        }
        if (reservations != null) {
            int remaining = reservations.remaining(activityId);
            if (remaining > 0 || (remaining < 0 && ((Number) a.get("available")).intValue() > 0)) {
                throw new Problem(409, "STILL_AVAILABLE");
            }
        } else if (((Number) a.get("available")).intValue() > 0) {
            throw new Problem(409, "STILL_AVAILABLE");
        }

        // 5. Historical fact check (design 4.3 step 1 & B8).
        verifyHistoricalEligibility(user, activityId);

        // 6. Insert draft (no waitlist enqueue, no reservation).
        String id = Trading.uuid();
        try {
            db.update(
                """
                    INSERT INTO ux_trade_authorization(
                        id,user_id,activity_id,create_key,payload_hash,quantity,currency,
                        max_amount_cents,state,used_count,attempt_count,version,expires_at,created_at,updated_at
                    ) VALUES(?,?,?,?,?,1,'CNY',?,'PENDING_CONFIRM',0,0,0,?,?,?)
                    """,
                id, user, activityId, createKey, payloadHash, maxAmountCents,
                Timestamp.from(expiresAt), Timestamp.from(current), Timestamp.from(current)
            );
            return view(user, id);
        } catch (DuplicateKeyException collision) {
            var wonKey = db.queryForList("SELECT * FROM ux_trade_authorization WHERE user_id=? AND create_key=?", user, createKey);
            if (!wonKey.isEmpty()) {
                if (!payloadHash.equals(wonKey.get(0).get("payload_hash"))) {
                    throw new Problem(409, "IDEMPOTENCY_CONFLICT");
                }
                return view(user, wonKey.get(0).get("id").toString());
            }
            var wonOpen = db.queryForList(
                "SELECT * FROM ux_trade_authorization WHERE user_id=? AND activity_id=? AND state IN ('PENDING_CONFIRM','ACTIVE','EXECUTING','REVIEW')",
                user, activityId
            );
            if (!wonOpen.isEmpty()) {
                if (payloadHash.equals(wonOpen.get(0).get("payload_hash"))) {
                    return view(user, wonOpen.get(0).get("id").toString());
                }
                throw new Problem(409, "MANDATE_EXISTS");
            }
            throw collision;
        }
    }

    private void verifyHistoricalEligibility(long user, long activityId) {
        Integer orders = db.queryForObject(
            "SELECT COUNT(*) FROM ux_order WHERE activity_id=? AND user_id=?",
            Integer.class, activityId, user
        );
        if (orders != null && orders > 0) {
            throw new Problem(409, "ALREADY_PURCHASED");
        }
        var priorRequests = db.queryForList(
            "SELECT id,request_key,state FROM ux_request WHERE user_id=? AND activity_id=?",
            user, activityId
        );
        for (var req : priorRequests) {
            String state = req.get("state").toString();
            String reqId = req.get("id").toString();
            String reqKey = req.get("request_key").toString();
            if ("SUCCEEDED".equals(state)) {
                throw new Problem(409, "ALREADY_PURCHASED");
            }
            if ("ACCEPTED".equals(state)) {
                throw new Problem(409, "REQUEST_IN_FLIGHT");
            }
            Integer pendingActions = db.queryForObject(
                "SELECT COUNT(*) FROM ux_reservation_action WHERE request_id=? AND applied_at IS NULL",
                Integer.class, reqId
            );
            if (pendingActions != null && pendingActions > 0) {
                throw new Problem(409, "REQUEST_VERIFYING");
            }
            Integer paymentsOnReq = db.queryForObject(
                "SELECT COUNT(*) FROM ux_payment_receipt rc JOIN ux_payment p ON p.id=rc.payment_id WHERE p.request_id=? AND rc.outcome IN ('APPLIED','REFUND_PENDING')",
                Integer.class, reqId
            );
            if (paymentsOnReq != null && paymentsOnReq > 0) {
                throw new Problem(409, "REQUEST_VERIFYING");
            }
            if (reservations != null) {
                String rs = reservations.state(activityId, user, reqKey);
                if ("1".equals(rs) || "2".equals(rs)) {
                    throw new Problem(409, "REQUEST_VERIFYING");
                }
            }
        }
        Integer activeCharges = db.queryForObject(
            """
                SELECT COUNT(*) FROM ux_sandbox_charge c
                JOIN ux_auth_execution e ON e.execution_id=c.execution_id
                JOIN ux_trade_authorization m ON m.id=e.authorization_id
                WHERE m.user_id=? AND m.activity_id=? AND c.outcome='CHARGED'
                """,
            Integer.class, user, activityId
        );
        if (activeCharges != null && activeCharges > 0) {
            throw new Problem(409, "REQUEST_VERIFYING");
        }
    }

    private void expireOpenForUserActivity(long user, long activityId) {
        tx.run(() -> {
            var rows = db.queryForList(
                "SELECT id,state,expires_at FROM ux_trade_authorization WHERE user_id=? AND activity_id=? AND state IN ('PENDING_CONFIRM','ACTIVE') FOR UPDATE",
                user, activityId
            );
            if (rows.isEmpty()) {
                return null;
            }
            var row = rows.get(0);
            Instant current = now();
            if (current.isBefore(ts(row, "expires_at"))) {
                return null;
            }
            String authId = row.get("id").toString();
            String state = row.get("state").toString();
            if ("ACTIVE".equals(state)) {
                db.update(
                    "UPDATE ux_waitlist SET state='EXPIRED',updated_at=? WHERE authorization_id=? AND state='WAITING'",
                    Timestamp.from(current), authId
                );
            }
            db.update(
                "UPDATE ux_trade_authorization SET state='EXPIRED',reason='MANDATE_EXPIRED',finished_at=?,version=version+1,updated_at=? WHERE id=? AND state IN ('PENDING_CONFIRM','ACTIVE')",
                Timestamp.from(current), Timestamp.from(current), authId
            );
            return null;
        });
    }

    public MandateView confirm(long user, String id, long expectedVersion) {
        requireAcceptingNew();
        tx.run(() -> {
            var rows = db.queryForList("SELECT * FROM ux_trade_authorization WHERE id=? AND user_id=? FOR UPDATE", id, user);
            if (rows.isEmpty()) {
                throw new Problem(404, "MANDATE_NOT_FOUND");
            }
            var auth = rows.get(0);
            String state = auth.get("state").toString();
            if (!"PENDING_CONFIRM".equals(state)) {
                // Idempotent replay: return current state, never re-enqueue.
                return null;
            }
            long version = ((Number) auth.get("version")).longValue();
            if (version != expectedVersion) {
                throw new Problem(409, "VERSION_CONFLICT");
            }
            Instant current = now();
            Instant expiresAt = ts(auth, "expires_at");
            if (!current.isBefore(expiresAt)) {
                db.update(
                    "UPDATE ux_trade_authorization SET state='EXPIRED',reason='MANDATE_EXPIRED',finished_at=?,version=version+1,updated_at=? WHERE id=?",
                    Timestamp.from(current), Timestamp.from(current), id
                );
                return null;
            }
            long activityId = ((Number) auth.get("activity_id")).longValue();
            var activities = db.queryForList("SELECT starts_at,ends_at FROM ux_activity WHERE id=?", activityId);
            if (activities.isEmpty()) {
                throw new Problem(404, "ACTIVITY_NOT_FOUND");
            }
            Instant startsAt = ts(activities.get(0), "starts_at");
            Instant endsAt = ts(activities.get(0), "ends_at");
            if (current.isBefore(startsAt) || !current.isBefore(endsAt) || expiresAt.isAfter(endsAt)) {
                throw new Problem(409, "ACTIVITY_CLOSED");
            }
            Integer existingOrders = db.queryForObject(
                "SELECT COUNT(*) FROM ux_order WHERE activity_id=? AND user_id=?",
                Integer.class, activityId, user
            );
            if (existingOrders != null && existingOrders > 0) {
                db.update(
                    "UPDATE ux_trade_authorization SET state='CONFLICT',reason='EXISTING_ORDER',finished_at=?,version=version+1,updated_at=? WHERE id=?",
                    Timestamp.from(current), Timestamp.from(current), id
                );
                return null;
            }
            Integer inFlight = db.queryForObject(
                "SELECT COUNT(*) FROM ux_request WHERE activity_id=? AND user_id=? AND state='ACCEPTED'",
                Integer.class, activityId, user
            );
            if (inFlight != null && inFlight > 0) {
                throw new Problem(409, "REQUEST_IN_FLIGHT");
            }

            // Enqueue in the shared waitlist table inside the same tx.
            String wlKey = Trading.MANDATE_WAITLIST_PREFIX + id.replace("-", "").toLowerCase(Locale.ROOT);
            var existingWl = db.queryForList(
                "SELECT id,state,authorization_id,promoted_request_id FROM ux_waitlist WHERE activity_id=? AND user_id=? FOR UPDATE",
                activityId, user
            );
            if (existingWl.isEmpty()) {
                db.update(
                    "INSERT INTO ux_waitlist(id,activity_id,user_id,state,request_key,authorization_id,created_at,updated_at) VALUES(?,?,?,'WAITING',?,?,?,?)",
                    Trading.uuid(), activityId, user, wlKey, id, Timestamp.from(current), Timestamp.from(current)
                );
            } else {
                var wl = existingWl.get(0);
                String wlState = wl.get("state").toString();
                if ("WAITING".equals(wlState) || "PROMOTING".equals(wlState)) {
                    throw new Problem(409, "WAITLIST_EXISTS");
                }
                if ("PROMOTED".equals(wlState)) {
                    throw new Problem(409, "WAITLIST_EXISTS");
                }
                String oldAuthId = (String) wl.get("authorization_id");
                if (oldAuthId != null && !oldAuthId.equals(id)) {
                    var oldAuth = db.queryForList("SELECT state FROM ux_trade_authorization WHERE id=?", oldAuthId);
                    if (!oldAuth.isEmpty() && OPEN_STATES.contains(oldAuth.get(0).get("state").toString())) {
                        throw new Problem(409, "MANDATE_EXISTS");
                    }
                }
                String oldReqId = (String) wl.get("promoted_request_id");
                if (oldReqId != null) {
                    Integer activeOld = db.queryForObject(
                        "SELECT COUNT(*) FROM ux_request r LEFT JOIN ux_order o ON o.request_id=r.id WHERE r.id=? AND (r.state='ACCEPTED' OR o.id IS NOT NULL)",
                        Integer.class, oldReqId
                    );
                    if (activeOld != null && activeOld > 0) {
                        throw new Problem(409, "REQUEST_VERIFYING");
                    }
                }
                db.update(
                    "UPDATE ux_waitlist SET state='WAITING',authorization_id=?,promoted_request_id=NULL,request_key=?,created_at=?,updated_at=? WHERE id=?",
                    id, wlKey, Timestamp.from(current), Timestamp.from(current), wl.get("id")
                );
            }
            db.update(
                "UPDATE ux_trade_authorization SET state='ACTIVE',reason=NULL,confirmed_at=?,version=version+1,updated_at=? WHERE id=?",
                Timestamp.from(current), Timestamp.from(current), id
            );
            return null;
        });
        return view(user, id);
    }

    public MandateView revoke(long user, String id, long expectedVersion) {
        requireSingleDb();
        tx.run(() -> {
            var rows = db.queryForList("SELECT * FROM ux_trade_authorization WHERE id=? AND user_id=? FOR UPDATE", id, user);
            if (rows.isEmpty()) {
                throw new Problem(404, "MANDATE_NOT_FOUND");
            }
            var auth = rows.get(0);
            String state = auth.get("state").toString();
            if (TERMINAL_STATES.contains(state)) {
                return null;
            }
            long version = ((Number) auth.get("version")).longValue();
            if (version != expectedVersion) {
                throw new Problem(409, "VERSION_CONFLICT");
            }
            Instant current = now();
            if ("PENDING_CONFIRM".equals(state)) {
                db.update(
                    "UPDATE ux_trade_authorization SET state='REVOKED',reason='USER_REVOKED',cancel_requested_at=?,finished_at=?,version=version+1,updated_at=? WHERE id=?",
                    Timestamp.from(current), Timestamp.from(current), Timestamp.from(current), id
                );
            } else if ("ACTIVE".equals(state)) {
                db.update(
                    "UPDATE ux_waitlist SET state='CANCELLED',updated_at=? WHERE authorization_id=? AND state='WAITING'",
                    Timestamp.from(current), id
                );
                db.update(
                    "UPDATE ux_trade_authorization SET state='REVOKED',reason='USER_REVOKED',cancel_requested_at=?,finished_at=?,active_execution_id=NULL,version=version+1,updated_at=? WHERE id=?",
                    Timestamp.from(current), Timestamp.from(current), Timestamp.from(current), id
                );
            } else {
                // EXECUTING or REVIEW: record cancel request under the same lock used by charge decision point.
                db.update(
                    """
                        UPDATE ux_trade_authorization
                        SET cancel_requested_at=COALESCE(cancel_requested_at,?),
                            reason=CASE WHEN state='EXECUTING' THEN COALESCE(reason,'USER_REVOKE_PENDING') ELSE reason END,
                            version=version+1,
                            updated_at=?
                        WHERE id=?
                        """,
                    Timestamp.from(current), Timestamp.from(current), id
                );
            }
            return null;
        });
        return view(user, id);
    }

    public MandateView get(long user, String id) {
        requireSingleDb();
        return view(user, id);
    }

    public List<MandateView> list(long user) {
        requireSingleDb();
        var ids = db.queryForList(
            "SELECT id FROM ux_trade_authorization WHERE user_id=? ORDER BY created_at DESC,id DESC LIMIT 50",
            String.class, user
        );
        return ids.stream().map(id -> view(user, id)).toList();
    }

    private MandateView view(long user, String id) {
        var rows = db.queryForList("SELECT * FROM ux_trade_authorization WHERE id=? AND user_id=?", id, user);
        if (rows.isEmpty()) {
            throw new Problem(404, "MANDATE_NOT_FOUND");
        }
        var a = rows.get(0);
        String state = a.get("state").toString();
        String activeExecId = (String) a.get("active_execution_id");
        boolean cancelRequested = a.get("cancel_requested_at") != null;

        var wlRows = db.queryForList("SELECT state FROM ux_waitlist WHERE authorization_id=?", id);
        String waitlistState = wlRows.isEmpty() ? null : wlRows.get(0).get("state").toString();

        Map<String, Object> exec = null;
        if (activeExecId != null) {
            var eRows = db.queryForList("SELECT * FROM ux_auth_execution WHERE execution_id=?", activeExecId);
            if (!eRows.isEmpty()) {
                exec = eRows.get(0);
            }
        } else {
            var eRows = db.queryForList(
                "SELECT * FROM ux_auth_execution WHERE authorization_id=? ORDER BY attempt_no DESC LIMIT 1",
                id
            );
            if (!eRows.isEmpty()) {
                exec = eRows.get(0);
            }
        }

        String requestState = null;
        String orderId = null;
        String orderState = null;
        Integer amountCents = null;
        String paymentId = null;
        String paymentState = null;
        String refundState = null;
        String notice = null;

        if (exec != null) {
            String execState = exec.get("state").toString();
            String reqId = (String) exec.get("request_id");
            if (reqId != null) {
                var rRows = db.queryForList("SELECT state FROM ux_request WHERE id=? AND user_id=?", reqId, user);
                if (!rRows.isEmpty()) {
                    requestState = rRows.get(0).get("state").toString();
                }
                var oRows = db.queryForList("SELECT id,state,price_cents FROM ux_order WHERE request_id=? AND user_id=?", reqId, user);
                if (!oRows.isEmpty()) {
                    orderId = oRows.get(0).get("id").toString();
                    orderState = oRows.get(0).get("state").toString();
                    amountCents = ((Number) oRows.get(0).get("price_cents")).intValue();
                }
                var pRows = db.queryForList("SELECT id,state FROM ux_payment WHERE request_id=? AND user_id=?", reqId, user);
                if (!pRows.isEmpty()) {
                    paymentId = pRows.get(0).get("id").toString();
                    paymentState = pRows.get(0).get("state").toString();
                    var rcRows = db.queryForList(
                        "SELECT outcome FROM ux_payment_receipt WHERE payment_id=? ORDER BY created_at DESC LIMIT 1",
                        paymentId
                    );
                    if (!rcRows.isEmpty()) {
                        String rcOutcome = rcRows.get(0).get("outcome").toString();
                        if ("REFUND_PENDING".equals(rcOutcome) || "REFUNDED".equals(rcOutcome)) {
                            refundState = rcOutcome;
                        }
                    }
                }
            }
            if ("UNKNOWN".equals(execState) || "REVIEW".equals(execState)) {
                if (paymentId != null || "UNKNOWN".equals(execState)) {
                    paymentState = "VERIFYING";
                }
                notice = "支付结果核实中";
            }
        }
        if (cancelRequested && OPEN_STATES.contains(state) && notice == null) {
            notice = "已申请，正在核实";
        }
        if ("CONSUMED".equals(state) && amountCents == null && exec != null && exec.get("amount_cents") != null) {
            amountCents = ((Number) exec.get("amount_cents")).intValue();
        }
        long activityId = ((Number) a.get("activity_id")).longValue();
        String activityTitle = "活动 #" + activityId;
        Integer currentPriceCents = null;
        Instant saleEndsAt = null;
        var actRows = db.queryForList(
            "SELECT a.price_cents,a.ends_at,o.title AS offer_title,s.name AS shop_name FROM ux_activity a LEFT JOIN ux_offer o ON o.activity_id=a.id LEFT JOIN ux_shop s ON s.id=o.shop_id WHERE a.id=?",
            activityId
        );
        if (!actRows.isEmpty()) {
            var act = actRows.get(0);
            currentPriceCents = ((Number) act.get("price_cents")).intValue();
            saleEndsAt = ts(act, "ends_at");
            Object sn = act.get("shop_name"), ot = act.get("offer_title");
            if (sn != null && ot != null) {
                activityTitle = sn + " · " + ot;
            } else if (ot != null) {
                activityTitle = ot.toString();
            } else if (sn != null) {
                activityTitle = sn.toString();
            }
        }
        return new MandateView(
            a.get("id").toString(),
            ((Number) a.get("user_id")).longValue(),
            activityId,
            ((Number) a.get("quantity")).intValue(),
            a.get("currency").toString(),
            ((Number) a.get("max_amount_cents")).intValue(),
            state,
            (String) a.get("reason"),
            ((Number) a.get("used_count")).intValue(),
            ((Number) a.get("attempt_count")).intValue(),
            ((Number) a.get("version")).longValue(),
            activeExecId,
            cancelRequested,
            ts(a, "confirmed_at"),
            ts(a, "cancel_requested_at"),
            ts(a, "finished_at"),
            ts(a, "expires_at"),
            ts(a, "next_retry_at"),
            ts(a, "updated_at"),
            waitlistState,
            requestState,
            orderId,
            orderState,
            amountCents,
            paymentId,
            paymentState,
            refundState,
            notice,
            activityTitle,
            currentPriceCents,
            saleEndsAt
        );
    }

    /** Atomically claims an ACTIVE mandate in strict lock order: auth -> execution -> waitlist. */
    Claimed claim(String authorizationId, String owner) {
        if (!isAcceptingNew()) {
            return null;
        }
        if (coreModeGate != null) {
            coreModeGate.legacy();
        }
        return tx.run(() -> {
            var rows = db.queryForList("SELECT * FROM ux_trade_authorization WHERE id=? FOR UPDATE", authorizationId);
            if (rows.isEmpty()) {
                return null;
            }
            var auth = rows.get(0);
            Instant current = now();
            String state = auth.get("state").toString();
            if (!"ACTIVE".equals(state) || auth.get("active_execution_id") != null
                || ((Number) auth.get("used_count")).intValue() != 0 || auth.get("cancel_requested_at") != null) {
                return null;
            }
            Instant expiresAt = ts(auth, "expires_at");
            if (!current.isBefore(expiresAt)) {
                expireActiveLocked(authorizationId, current, "MANDATE_EXPIRED");
                return null;
            }
            Instant nextRetry = ts(auth, "next_retry_at");
            if (nextRetry != null && current.isBefore(nextRetry)) {
                return null;
            }
            long userId = ((Number) auth.get("user_id")).longValue();
            long activityId = ((Number) auth.get("activity_id")).longValue();
            int maxAmount = ((Number) auth.get("max_amount_cents")).intValue();

            // Snapshot read ux_activity WITHOUT locking it.
            var activities = db.queryForList("SELECT available,price_cents,ends_at FROM ux_activity WHERE id=?", activityId);
            if (activities.isEmpty()) {
                return null;
            }
            var act = activities.get(0);
            if (!current.isBefore(ts(act, "ends_at"))) {
                expireActiveLocked(authorizationId, current, "ACTIVITY_CLOSED");
                return null;
            }
            // Manual purchase conflict check before available<=0 so buying the last ticket still transitions to CONFLICT.
            Integer existingOrders = db.queryForObject(
                "SELECT COUNT(*) FROM ux_order WHERE activity_id=? AND user_id=?",
                Integer.class, activityId, userId
            );
            if (existingOrders != null && existingOrders > 0) {
                db.update("UPDATE ux_waitlist SET state='CANCELLED',updated_at=? WHERE authorization_id=? AND state='WAITING'", Timestamp.from(current), authorizationId);
                db.update(
                    "UPDATE ux_trade_authorization SET state='CONFLICT',reason='EXISTING_ORDER',active_execution_id=NULL,finished_at=?,version=version+1,updated_at=? WHERE id=?",
                    Timestamp.from(current), Timestamp.from(current), authorizationId
                );
                return null;
            }
            if (((Number) act.get("available")).intValue() <= 0 || ((Number) act.get("price_cents")).intValue() > maxAmount) {
                return null;
            }

            // Lock waitlist row after auth.
            var wlRows = db.queryForList(
                "SELECT id,state FROM ux_waitlist WHERE authorization_id=? FOR UPDATE",
                authorizationId
            );
            if (wlRows.isEmpty() || !"WAITING".equals(wlRows.get(0).get("state").toString())) {
                return null;
            }
            String wlId = wlRows.get(0).get("id").toString();

            Integer inFlight = db.queryForObject(
                "SELECT COUNT(*) FROM ux_request WHERE activity_id=? AND user_id=? AND state='ACCEPTED'",
                Integer.class, activityId, userId
            );
            if (inFlight != null && inFlight > 0) {
                return null;
            }

            int attemptNo = ((Number) auth.get("attempt_count")).intValue() + 1;
            String executionId = Trading.uuid();
            String hex = executionId.replace("-", "").toLowerCase(Locale.ROOT);
            String requestKey = Trading.MANDATE_REQUEST_PREFIX + hex;
            String channelId = Trading.MANDATE_CHANNEL_PREFIX + hex;
            Instant leaseUntil = current.plusSeconds(leaseSeconds);

            db.update(
                """
                    INSERT INTO ux_auth_execution(
                        execution_id,authorization_id,attempt_no,request_key,channel_id,
                        state,lease_owner,lease_until,fence,retry_count,created_at,updated_at
                    ) VALUES(?,?,?,?,?,'CLAIMED',?,?,1,0,?,?)
                    """,
                executionId, authorizationId, attemptNo, requestKey, channelId,
                owner, Timestamp.from(leaseUntil), Timestamp.from(current), Timestamp.from(current)
            );
            db.update(
                "UPDATE ux_waitlist SET state='PROMOTING',request_key=?,promoted_request_id=NULL,updated_at=? WHERE id=? AND authorization_id=? AND state='WAITING'",
                requestKey, Timestamp.from(current), wlId, authorizationId
            );
            db.update(
                "UPDATE ux_trade_authorization SET state='EXECUTING',attempt_count=?,active_execution_id=?,next_retry_at=NULL,version=version+1,updated_at=? WHERE id=?",
                attemptNo, executionId, Timestamp.from(current), authorizationId
            );
            return new Claimed(authorizationId, executionId, userId, activityId, maxAmount, requestKey, channelId, owner, 1L, expiresAt, leaseUntil);
        });
    }

    private void expireActiveLocked(String authorizationId, Instant current, String reason) {
        db.update(
            "UPDATE ux_waitlist SET state='EXPIRED',updated_at=? WHERE authorization_id=? AND state='WAITING'",
            Timestamp.from(current), authorizationId
        );
        db.update(
            "UPDATE ux_trade_authorization SET state='EXPIRED',reason=?,active_execution_id=NULL,finished_at=?,version=version+1,updated_at=? WHERE id=? AND state='ACTIVE'",
            reason, Timestamp.from(current), Timestamp.from(current), authorizationId
        );
    }

    /** Used by the shared Waitlists scheduler. Returns true if claimed and driven (even if later retried). */
    public boolean tryClaimAndExecute(String authorizationId) {
        String owner = Trading.uuid();
        Claimed claimed = claim(authorizationId, owner);
        if (claimed == null) {
            return false;
        }
        drive(claimed.executionId(), owner, claimed.fence());
        return true;
    }

    /** Drives an owned execution attempt through CLAIMED -> ACCEPTED -> ORDERED -> PAYING -> terminal. */
    void drive(String executionId, String owner, long fence) {
        try {
            // Loop safely across synchronous state advances (capped to prevent runaway loops).
            for (int step = 0; step < 8; step++) {
                var snapshot = loadOwned(executionId, owner, fence);
                if (snapshot == null) {
                    return;
                }
                String execState = snapshot.exec().get("state").toString();
                if (EXEC_TERMINAL_STATES.contains(execState) || "REVIEW".equals(execState)) {
                    return;
                }
                boolean progress = switch (execState) {
                    case "CLAIMED" -> stepClaimed(snapshot);
                    case "ACCEPTED" -> stepAccepted(snapshot);
                    case "ORDERED" -> stepOrdered(snapshot);
                    case "PAYING", "UNKNOWN" -> stepPayingOrUnknown(snapshot, "UNKNOWN".equals(execState));
                    case "REFUND_PENDING" -> stepRefundPending(snapshot);
                    default -> false;
                };
                if (!progress) {
                    return;
                }
            }
        } catch (RuntimeException failure) {
            LOG.warn("Mandate execution {} interrupted (owner={}, fence={}): {}", executionId, owner, fence, failure.getMessage());
            // Keep durable state untouched on uncertain failures; release lease with short retry backoff if still owned.
            scheduleRetryIfOwned(executionId, owner, fence, 1, null, false);
        }
    }

    private record Owned(
        Map<String, Object> auth,
        Map<String, Object> exec,
        String authId,
        String execId,
        long userId,
        long activityId,
        int maxAmountCents,
        String requestKey,
        String channelId,
        String owner,
        long fence,
        int attemptNo
    ) {}

    private Owned loadOwned(String executionId, String owner, long fence) {
        var eRows = db.queryForList("SELECT * FROM ux_auth_execution WHERE execution_id=?", executionId);
        if (eRows.isEmpty()) {
            return null;
        }
        var exec = eRows.get(0);
        if (!Objects.equals(exec.get("lease_owner"), owner)
            || ((Number) exec.get("fence")).longValue() != fence) {
            return null;
        }
        Instant leaseUntil = ts(exec, "lease_until");
        if (leaseUntil == null || !now().isBefore(leaseUntil)) {
            return null;
        }
        String authId = exec.get("authorization_id").toString();
        var aRows = db.queryForList("SELECT * FROM ux_trade_authorization WHERE id=?", authId);
        if (aRows.isEmpty()) {
            return null;
        }
        var auth = aRows.get(0);
        if (!Objects.equals(auth.get("active_execution_id"), executionId)) {
            return null;
        }
        return new Owned(
            auth, exec, authId, executionId,
            ((Number) auth.get("user_id")).longValue(),
            ((Number) auth.get("activity_id")).longValue(),
            ((Number) auth.get("max_amount_cents")).intValue(),
            exec.get("request_key").toString(),
            exec.get("channel_id").toString(),
            owner, fence,
            ((Number) exec.get("attempt_no")).intValue()
        );
    }

    private boolean stepClaimed(Owned s) {
        // Authoritative check first: maybe a previous crash happened after accept committed!
        Trading.Request existingReq = findRequestByKey(s.userId(), s.requestKey());
        if (existingReq != null) {
            linkAcceptedRequest(s, existingReq);
            return true;
        }
        // Check if revoked/expired or feature turned off before reserving in Redis.
        Instant current = now();
        Instant expiresAt = ts(s.auth(), "expires_at");
        if (!isAcceptingNew() || s.auth().get("cancel_requested_at") != null || !current.isBefore(expiresAt)) {
            if (reservations != null) {
                String rs = reservations.state(s.activityId(), s.userId(), s.requestKey());
                if ("1".equals(rs) || "2".equals(rs)) {
                    // Wait for Redis pending reservation adjudication before declaring NO_TRADE.
                    scheduleRetryIfOwned(s.execId(), s.owner(), s.fence(), 1, "WAIT_RESERVATION_RELEASE", false);
                    return false;
                }
            }
            return tryFinishNoTrade(s, s.auth().get("cancel_requested_at") != null ? "USER_REVOKED" : !current.isBefore(expiresAt) ? "MANDATE_EXPIRED" : "MANDATES_DISABLED");
        }

        // Reserve in Redis strictly outside any DB transaction.
        Reservations.Result reservation;
        try {
            reservation = reservations.reserve(s.activityId(), s.userId(), s.requestKey(), Instant.now().plusSeconds(5));
        } catch (RuntimeException redisErr) {
            // Redis timeout / error does NOT prove no reservation happened. Wait & recover.
            scheduleRetryIfOwned(s.execId(), s.owner(), s.fence(), 1, "REDIS_UNAVAILABLE", false);
            return false;
        }
        faultInjector.afterReserve(s.execId());

        if (reservation.decision() == Reservations.Decision.SOLD_OUT) {
            return tryFinishNoTrade(s, "SOLD_OUT");
        }
        if (reservation.decision() == Reservations.Decision.ALREADY_PURCHASED) {
            Integer orders = db.queryForObject(
                "SELECT COUNT(*) FROM ux_order WHERE activity_id=? AND user_id=?",
                Integer.class, s.activityId(), s.userId()
            );
            if (orders != null && orders > 0) {
                return tryFinishConflict(s, "EXISTING_ORDER");
            }
            scheduleRetryIfOwned(s.execId(), s.owner(), s.fence(), 1, "WAIT_CONFLICT_CHECK", false);
            return false;
        }
        if (reservation.decision() == Reservations.Decision.REPLAY_RELEASED
            || reservation.decision() == Reservations.Decision.REPLAY_RESTORED) {
            Trading.Request prior = findRequestByKey(s.userId(), s.requestKey());
            if (prior != null) {
                linkAcceptedRequest(s, prior);
                return true;
            }
            return tryFinishNoTrade(s, "RESERVATION_RELEASED");
        }

        boolean entered = false;
        try {
            try {
                admission.enter(s.userId(), s.activityId());
                entered = true;
            } catch (RuntimeException rejected) {
                if (reservation.newReservation()) {
                    try {
                        reservations.releaseNow(s.activityId(), s.userId(), s.requestKey(), reservation.epoch());
                    } catch (RuntimeException ignored) {
                        scheduleRetryIfOwned(s.execId(), s.owner(), s.fence(), 1, "WAIT_ADMISSION_RELEASE", false);
                        return false;
                    }
                }
                return tryFinishNoTrade(s, "ADMISSION_REJECTED");
            }

            faultInjector.beforeAccept(s.execId());
            Trading.Request accepted;
            try {
                accepted = trading.acceptReservedMandate(
                    s.userId(), s.requestKey(), s.activityId(), reservation.epoch(), s.maxAmountCents(),
                    ignored -> verifyIntakeFenceInTx(s),
                    req -> linkAcceptedInTx(s, req)
                );
            } catch (Problem definiteReject) {
                if (reservation.newReservation()) {
                    try {
                        reservations.releaseNow(s.activityId(), s.userId(), s.requestKey(), reservation.epoch());
                    } catch (RuntimeException releaseErr) {
                        scheduleRetryIfOwned(s.execId(), s.owner(), s.fence(), 1, "WAIT_RELEASE_AFTER_REJECT", false);
                        return false;
                    }
                }
                if ("FENCE_LOST".equals(definiteReject.code)) {
                    return false;
                }
                if ("CONFLICT_EXISTING_ORDER".equals(definiteReject.code)) {
                    return tryFinishConflict(s, "EXISTING_ORDER");
                }
                if ("RESERVATION_EPOCH_CHANGED".equals(definiteReject.code)) {
                    scheduleRetryIfOwned(s.execId(), s.owner(), s.fence(), 1, "EPOCH_CHANGED", false);
                    return false;
                }
                return tryFinishNoTrade(s, definiteReject.code);
            }
            faultInjector.afterAccept(s.execId(), accepted.id());
            return true;
        } finally {
            if (entered) {
                admission.leave();
            }
        }
    }

    private void verifyIntakeFenceInTx(Owned s) {
        var authRows = db.queryForList("SELECT * FROM ux_trade_authorization WHERE id=? FOR UPDATE", s.authId());
        if (authRows.isEmpty()) {
            throw new Problem(409, "FENCE_LOST");
        }
        var auth = authRows.get(0);
        Instant current = now();
        if (!"EXECUTING".equals(auth.get("state").toString())
            || !Objects.equals(auth.get("active_execution_id"), s.execId())
            || ((Number) auth.get("used_count")).intValue() != 0) {
            throw new Problem(409, "FENCE_LOST");
        }
        var execRows = db.queryForList("SELECT * FROM ux_auth_execution WHERE execution_id=? FOR UPDATE", s.execId());
        if (execRows.isEmpty()) {
            throw new Problem(409, "FENCE_LOST");
        }
        var exec = execRows.get(0);
        Instant leaseUntil = ts(exec, "lease_until");
        if (!"CLAIMED".equals(exec.get("state").toString())
            || !Objects.equals(exec.get("lease_owner"), s.owner())
            || ((Number) exec.get("fence")).longValue() != s.fence()
            || leaseUntil == null || !current.isBefore(leaseUntil)) {
            throw new Problem(409, "FENCE_LOST");
        }
        if (auth.get("cancel_requested_at") != null) {
            throw new Problem(409, "USER_REVOKED");
        }
        if (!current.isBefore(ts(auth, "expires_at"))) {
            throw new Problem(409, "MANDATE_EXPIRED");
        }
        if (!isAcceptingNew()) {
            throw new Problem(409, "MANDATES_DISABLED");
        }
        // Lock waitlist row in DAG order (auth -> exec -> waitlist) before epoch S.
        db.queryForList("SELECT id FROM ux_waitlist WHERE authorization_id=? FOR UPDATE", s.authId());
        Integer orders = db.queryForObject(
            "SELECT COUNT(*) FROM ux_order WHERE activity_id=? AND user_id=?",
            Integer.class, s.activityId(), s.userId()
        );
        if (orders != null && orders > 0) {
            throw new Problem(409, "CONFLICT_EXISTING_ORDER");
        }
    }

    private void linkAcceptedInTx(Owned s, Trading.Request req) {
        Instant current = now();
        int updated = db.update(
            "UPDATE ux_auth_execution SET request_id=?,state='ACCEPTED',reason=NULL,updated_at=? WHERE execution_id=? AND state='CLAIMED' AND lease_owner=? AND fence=?",
            req.id(), Timestamp.from(current), s.execId(), s.owner(), s.fence()
        );
        if (updated == 1) {
            db.update(
                "UPDATE ux_waitlist SET state='PROMOTED',promoted_request_id=?,updated_at=? WHERE authorization_id=?",
                req.id(), Timestamp.from(current), s.authId()
            );
        }
    }

    private void linkAcceptedRequest(Owned s, Trading.Request req) {
        tx.run(() -> {
            var authRows = db.queryForList("SELECT * FROM ux_trade_authorization WHERE id=? FOR UPDATE", s.authId());
            if (authRows.isEmpty() || !Objects.equals(authRows.get(0).get("active_execution_id"), s.execId())) {
                return null;
            }
            var execRows = db.queryForList("SELECT * FROM ux_auth_execution WHERE execution_id=? FOR UPDATE", s.execId());
            if (execRows.isEmpty() || !"CLAIMED".equals(execRows.get(0).get("state").toString())) {
                return null;
            }
            if (!Objects.equals(execRows.get(0).get("lease_owner"), s.owner())
                || ((Number) execRows.get(0).get("fence")).longValue() != s.fence()) {
                return null;
            }
            linkAcceptedInTx(s, req);
            return null;
        });
    }

    private boolean stepAccepted(Owned s) {
        String reqId = (String) s.exec().get("request_id");
        if (reqId == null) {
            Trading.Request req = findRequestByKey(s.userId(), s.requestKey());
            if (req == null) {
                markReview(s, "ACCEPTED_MISSING_REQUEST");
                return false;
            }
            reqId = req.id();
            final String backfilled = reqId;
            tx.run(() -> {
                db.update(
                    "UPDATE ux_auth_execution SET request_id=?,updated_at=CURRENT_TIMESTAMP(3) WHERE execution_id=? AND request_id IS NULL AND lease_owner=? AND fence=?",
                    backfilled, s.execId(), s.owner(), s.fence()
                );
                return null;
            });
        }
        var orders = db.queryForList("SELECT * FROM ux_order WHERE request_id=?", reqId);
        if (!orders.isEmpty()) {
            var order = orders.get(0);
            if (!Objects.equals(order.get("user_id"), s.userId())
                || !Objects.equals(order.get("activity_id"), s.activityId())) {
                markReview(s, "ORDER_OWNER_MISMATCH");
                return false;
            }
            String orderId = order.get("id").toString();
            int priceCents = ((Number) order.get("price_cents")).intValue();
            boolean linked = Boolean.TRUE.equals(tx.run(() -> {
                var eRows = db.queryForList("SELECT * FROM ux_auth_execution WHERE execution_id=? FOR UPDATE", s.execId());
                if (eRows.isEmpty() || !Objects.equals(eRows.get(0).get("lease_owner"), s.owner())
                    || ((Number) eRows.get(0).get("fence")).longValue() != s.fence()) {
                    return false;
                }
                Object prevAmt = eRows.get(0).get("amount_cents");
                if (prevAmt != null && ((Number) prevAmt).intValue() != priceCents) {
                    markReviewLocked(s, "ORDER_AMOUNT_MISMATCH");
                    return false;
                }
                db.update(
                    "UPDATE ux_auth_execution SET order_id=?,amount_cents=?,state='ORDERED',reason=NULL,updated_at=CURRENT_TIMESTAMP(3) WHERE execution_id=? AND state='ACCEPTED'",
                    orderId, priceCents, s.execId()
                );
                return true;
            }));
            if (linked) {
                faultInjector.afterOrderLinked(s.execId(), orderId);
            }
            return linked;
        }

        var reqRows = db.queryForList("SELECT * FROM ux_request WHERE id=? AND user_id=?", reqId, s.userId());
        if (reqRows.isEmpty()) {
            markReview(s, "ACCEPTED_MISSING_REQUEST");
            return false;
        }
        var req = reqRows.get(0);
        String reqState = req.get("state").toString();
        String reqReason = (String) req.get("reason");
        if ("ACCEPTED".equals(reqState)) {
            if (!now().isBefore(ts(req, "deadline"))) {
                trading.expireAccepted(s.userId(), reqId);
                return true;
            }
            scheduleRetryIfOwned(s.execId(), s.owner(), s.fence(), 1, "WAIT_ORDER_CONSUME", false);
            return false;
        }
        if ("SUCCEEDED".equals(reqState)) {
            markReview(s, "SUCCEEDED_WITHOUT_ORDER");
            return false;
        }
        // REJECTED or EXPIRED: must have NO order/payment/charge and release action applied.
        if ("MANDATE_SNAPSHOT_MISMATCH".equals(reqReason)) {
            markReview(s, "MANDATE_SNAPSHOT_MISMATCH");
            return false;
        }
        if (!isReleaseActionApplied(reqId)) {
            scheduleRetryIfOwned(s.execId(), s.owner(), s.fence(), 1, "WAIT_RELEASE_ACTION", false);
            return false;
        }
        if ("ALREADY_PURCHASED".equals(reqReason)) {
            Integer existingOrders = db.queryForObject(
                "SELECT COUNT(*) FROM ux_order WHERE activity_id=? AND user_id=?",
                Integer.class, s.activityId(), s.userId()
            );
            if (existingOrders != null && existingOrders > 0) {
                return tryFinishConflict(s, "EXISTING_ORDER");
            }
        }
        return tryFinishNoTrade(s, reqReason == null ? reqState : reqReason);
    }

    private boolean stepOrdered(Owned s) {
        String reqId = (String) s.exec().get("request_id");
        var oRows = db.queryForList("SELECT * FROM ux_order WHERE request_id=?", reqId);
        if (oRows.isEmpty()) {
            markReview(s, "ORDERED_MISSING_ORDER");
            return false;
        }
        var order = oRows.get(0);
        if (!Objects.equals(order.get("user_id"), s.userId())
            || !Objects.equals(order.get("activity_id"), s.activityId())) {
            markReview(s, "ORDER_OWNER_MISMATCH");
            return false;
        }
        int orderPrice = ((Number) order.get("price_cents")).intValue();
        Object recordedAmt = s.exec().get("amount_cents");
        if (recordedAmt != null && ((Number) recordedAmt).intValue() != orderPrice) {
            markReview(s, "ORDER_AMOUNT_MISMATCH");
            return false;
        }

        // Reuse existing payment if a previous run crashed after payment create.
        var pRows = db.queryForList("SELECT * FROM ux_payment WHERE request_id=?", reqId);
        if (!pRows.isEmpty()) {
            var p = pRows.get(0);
            if (!Objects.equals(p.get("user_id"), s.userId())
                || ((Number) p.get("amount_cents")).intValue() != orderPrice) {
                markReview(s, "PAYMENT_MISMATCH");
                return false;
            }
            linkPayment(s, p.get("id").toString(), orderPrice);
            return true;
        }

        String orderState = order.get("state").toString();
        if ("CANCELLED".equals(orderState) || "EXPIRED".equals(orderState)) {
            if (hasChargeEvidence(s.channelId())) {
                // Unexpected charge evidence without payment link.
                markReview(s, "CHARGE_WITHOUT_PAYMENT");
                return false;
            }
            if (!isRestoreActionApplied(reqId)) {
                scheduleRetryIfOwned(s.execId(), s.owner(), s.fence(), 1, "WAIT_RESTORE_ACTION", false);
                return false;
            }
            return tryFinishClosed(s, orderState);
        }
        if ("CONFIRMED".equals(orderState)) {
            markReview(s, "CONFIRMED_WITHOUT_PAYMENT");
            return false;
        }

        // Order is PENDING_CONFIRM: verify revoke/expiry/budget/feature before creating payment.
        Instant current = now();
        boolean shouldClose = !isAcceptingNew()
            || s.auth().get("cancel_requested_at") != null
            || !current.isBefore(ts(s.auth(), "expires_at"))
            || !current.isBefore(ts(order, "confirm_until"))
            || orderPrice > s.maxAmountCents();
        if (shouldClose) {
            String closeAction = !current.isBefore(ts(order, "confirm_until")) ? "expire" : "cancel";
            trading.transition(s.userId(), reqId, closeAction);
            return true;
        }

        Map<String, Object> payment = payments.createForMandate(s.userId(), reqId);
        String paymentId = payment.get("id").toString();
        linkPayment(s, paymentId, orderPrice);
        faultInjector.afterPaymentCreate(s.execId(), paymentId);
        return true;
    }

    private void linkPayment(Owned s, String paymentId, int amountCents) {
        tx.run(() -> {
            db.update(
                "UPDATE ux_auth_execution SET payment_id=?,amount_cents=?,state='PAYING',reason=NULL,updated_at=CURRENT_TIMESTAMP(3) WHERE execution_id=? AND state='ORDERED' AND lease_owner=? AND fence=?",
                paymentId, amountCents, s.execId(), s.owner(), s.fence()
            );
            return null;
        });
    }

    private boolean stepPayingOrUnknown(Owned s, boolean isUnknown) {
        String reqId = (String) s.exec().get("request_id");
        if (reqId == null) {
            markReview(s, "PAYING_MISSING_REQUEST");
            return false;
        }
        var reqRows = db.queryForList("SELECT id,user_id,activity_id,request_key FROM ux_request WHERE id=?", reqId);
        if (reqRows.isEmpty()) {
            markReview(s, "PAYING_MISSING_REQUEST");
            return false;
        }
        var reqRow = reqRows.get(0);
        if (!Objects.equals(reqRow.get("user_id"), s.userId())
            || !Objects.equals(reqRow.get("activity_id"), s.activityId())
            || !Objects.equals(reqRow.get("request_key"), s.requestKey())) {
            markReview(s, "REQUEST_BINDING_MISMATCH");
            return false;
        }
        String paymentId = (String) s.exec().get("payment_id");
        if (paymentId == null) {
            var pRows = db.queryForList("SELECT id FROM ux_payment WHERE request_id=?", reqId);
            if (pRows.isEmpty()) {
                markReview(s, "PAYING_MISSING_PAYMENT");
                return false;
            }
            paymentId = pRows.get(0).get("id").toString();
        }
        var oRows = db.queryForList("SELECT * FROM ux_order WHERE request_id=?", reqId);
        var pRows = db.queryForList("SELECT * FROM ux_payment WHERE id=?", paymentId);
        if (oRows.isEmpty() || pRows.isEmpty()) {
            markReview(s, "PAYING_MISSING_EVIDENCE");
            return false;
        }
        var order = oRows.get(0);
        var payment = pRows.get(0);
        int orderPrice = ((Number) order.get("price_cents")).intValue();
        int paymentAmt = ((Number) payment.get("amount_cents")).intValue();
        Object execOrderId = s.exec().get("order_id");
        Object execAmt = s.exec().get("amount_cents");
        if (!Objects.equals(payment.get("request_id"), reqId)
            || !Objects.equals(order.get("user_id"), s.userId())
            || !Objects.equals(payment.get("user_id"), s.userId())
            || !Objects.equals(order.get("activity_id"), s.activityId())
            || (execOrderId != null && !Objects.equals(execOrderId, order.get("id")))
            || (execAmt != null && ((Number) execAmt).intValue() != orderPrice)
            || orderPrice != paymentAmt) {
            markReview(s, "PAYMENT_BINDING_MISMATCH");
            return false;
        }

        // 1. Always query authoritative simulated charge ledger first.
        Optional<MandateLedger.ChargeRecord> chargeOpt;
        try {
            chargeOpt = ledger.lookup(s.channelId());
        } catch (RuntimeException unreadable) {
            handleUnreadableChannel(s, "CHANNEL_LOOKUP_UNREADABLE");
            return false;
        }

        if (chargeOpt.isPresent()) {
            MandateLedger.ChargeRecord charge = chargeOpt.get();
            if (!Objects.equals(charge.executionId(), s.execId())
                || !Objects.equals(charge.paymentId(), paymentId)
                || charge.amountCents() != orderPrice) {
                markReview(s, "CHANNEL_LEDGER_MISMATCH");
                return false;
            }
            if ("CHARGED".equals(charge.outcome())) {
                return reconcileCharged(s, paymentId, charge.amountCents());
            }
            // DECLINED: cancel order if still open, wait for RESTORE, then close cleanly.
            String oState = order.get("state").toString();
            if ("PENDING_CONFIRM".equals(oState)) {
                trading.transition(s.userId(), reqId, "cancel");
                return true;
            }
            if ("CONFIRMED".equals(oState)) {
                markReview(s, "DECLINED_BUT_CONFIRMED");
                return false;
            }
            if (!isRestoreActionApplied(reqId)) {
                scheduleRetryIfOwned(s.execId(), s.owner(), s.fence(), 1, "WAIT_RESTORE_ACTION", false);
                return false;
            }
            return tryFinishClosed(s, "PAYMENT_DECLINED");
        }

        // Check stray receipts when charge ledger has no row.
        var strayReceipts = db.queryForList("SELECT * FROM ux_payment_receipt WHERE channel_id=?", s.channelId());
        if (!strayReceipts.isEmpty()) {
            markReview(s, "RECEIPT_WITHOUT_CHARGE");
            return false;
        }

        // 2. If UNKNOWN and authoritative lookup cleanly confirmed no row:
        if (isUnknown) {
            Instant current = now();
            boolean mustAbort = s.auth().get("cancel_requested_at") != null
                || !current.isBefore(ts(s.auth(), "expires_at"))
                || !current.isBefore(ts(order, "confirm_until"))
                || orderPrice > s.maxAmountCents()
                || !isAcceptingNew();
            if (mustAbort) {
                // Seal execution via authorization lock so no charge can ever sneak in before closing order.
                boolean sealed = Boolean.TRUE.equals(tx.run(() -> {
                    db.queryForList("SELECT id FROM ux_trade_authorization WHERE id=? FOR UPDATE", s.authId());
                    db.queryForList("SELECT execution_id FROM ux_auth_execution WHERE execution_id=? FOR UPDATE", s.execId());
                    if (ledger.lookup(s.channelId()).isPresent()) {
                        return false;
                    }
                    db.update(
                        "UPDATE ux_auth_execution SET reason='CHARGE_FENCED_ABORT',updated_at=CURRENT_TIMESTAMP(3) WHERE execution_id=? AND lease_owner=? AND fence=?",
                        s.execId(), s.owner(), s.fence()
                    );
                    return true;
                }));
                if (!sealed) {
                    return true; // Re-loop and process the charge that actually existed.
                }
                if ("PENDING_CONFIRM".equals(order.get("state").toString())) {
                    trading.transition(s.userId(), reqId, !current.isBefore(ts(order, "confirm_until")) ? "expire" : "cancel");
                    return true;
                }
                if (!isRestoreActionApplied(reqId)) {
                    scheduleRetryIfOwned(s.execId(), s.owner(), s.fence(), 1, "WAIT_RESTORE_ACTION", false);
                    return false;
                }
                return tryFinishClosed(s, "CHARGE_FENCED_ABORT");
            }
            // Authoritative absence confirmed and still valid -> re-enter PAYING on SAME channel_id.
            tx.run(() -> {
                db.update(
                    "UPDATE ux_auth_execution SET state='PAYING',reason='UNKNOWN_CLEARED_ABSENT',updated_at=CURRENT_TIMESTAMP(3) WHERE execution_id=? AND state='UNKNOWN' AND lease_owner=? AND fence=?",
                    s.execId(), s.owner(), s.fence()
                );
                return null;
            });
            return true;
        }

        // 3. PAYING charge decision point: strictly serialized on ux_trade_authorization lock.
        faultInjector.beforeChargeDecision(s.execId());
        final String pid = paymentId;
        record ChargeAttempt(String action, MandateLedger.ChargeRecord record, String abortReason) {}
        ChargeAttempt attempt = tx.run(() -> {
            var aRows = db.queryForList("SELECT * FROM ux_trade_authorization WHERE id=? FOR UPDATE", s.authId());
            if (aRows.isEmpty()) {
                return new ChargeAttempt("LOST", null, "FENCE_LOST");
            }
            var auth = aRows.get(0);
            if (!"EXECUTING".equals(auth.get("state").toString())
                || !Objects.equals(auth.get("active_execution_id"), s.execId())
                || ((Number) auth.get("used_count")).intValue() != 0) {
                return new ChargeAttempt("LOST", null, "FENCE_LOST");
            }
            var eRows = db.queryForList("SELECT * FROM ux_auth_execution WHERE execution_id=? FOR UPDATE", s.execId());
            if (eRows.isEmpty()) {
                return new ChargeAttempt("LOST", null, "FENCE_LOST");
            }
            var exec = eRows.get(0);
            Instant current = now();
            Instant leaseUntil = ts(exec, "lease_until");
            if (!"PAYING".equals(exec.get("state").toString())
                || !Objects.equals(exec.get("lease_owner"), s.owner())
                || ((Number) exec.get("fence")).longValue() != s.fence()
                || leaseUntil == null || !current.isBefore(leaseUntil)) {
                return new ChargeAttempt("LOST", null, "FENCE_LOST");
            }
            if (auth.get("cancel_requested_at") != null) {
                return new ChargeAttempt("ABORT", null, "USER_REVOKED");
            }
            if (!current.isBefore(ts(auth, "expires_at"))) {
                return new ChargeAttempt("ABORT", null, "MANDATE_EXPIRED");
            }
            if (!isAcceptingNew()) {
                return new ChargeAttempt("ABORT", null, "MANDATES_DISABLED");
            }
            // Lock order continues: ux_activity -> ux_payment -> ux_sandbox_charge.
            db.queryForList("SELECT id FROM ux_activity WHERE id=? FOR UPDATE", s.activityId());
            var lockedReqRows = db.queryForList("SELECT id,user_id,activity_id,request_key FROM ux_request WHERE id=?", reqId);
            var lockedOrderRows = db.queryForList("SELECT * FROM ux_order WHERE request_id=?", reqId);
            var lockedPayRows = db.queryForList("SELECT * FROM ux_payment WHERE id=? FOR UPDATE", pid);
            if (lockedReqRows.isEmpty() || lockedOrderRows.isEmpty() || lockedPayRows.isEmpty()) {
                markReviewLocked(s, "PAYING_MISSING_EVIDENCE");
                return new ChargeAttempt("LOST", null, "REVIEW");
            }
            var lockedReq = lockedReqRows.get(0);
            var lockedOrder = lockedOrderRows.get(0);
            var lockedPayment = lockedPayRows.get(0);
            // Re-read DB clock AFTER acquiring all potentially blocking row locks (ux_activity, ux_payment).
            Instant afterLocks = now();
            if (!afterLocks.isBefore(leaseUntil)) {
                return new ChargeAttempt("LOST", null, "FENCE_LOST");
            }
            if (!afterLocks.isBefore(ts(auth, "expires_at"))) {
                return new ChargeAttempt("ABORT", null, "MANDATE_EXPIRED");
            }
            int lOrderPrice = ((Number) lockedOrder.get("price_cents")).intValue();
            int lPayAmt = ((Number) lockedPayment.get("amount_cents")).intValue();
            Object lExecOrderId = exec.get("order_id");
            Object lExecAmt = exec.get("amount_cents");
            if (!Objects.equals(lockedReq.get("user_id"), s.userId())
                || !Objects.equals(lockedReq.get("activity_id"), s.activityId())
                || !Objects.equals(lockedReq.get("request_key"), s.requestKey())
                || !Objects.equals(lockedPayment.get("request_id"), reqId)
                || !Objects.equals(lockedOrder.get("user_id"), s.userId())
                || !Objects.equals(lockedOrder.get("activity_id"), s.activityId())
                || !Objects.equals(lockedPayment.get("user_id"), s.userId())
                || (lExecOrderId != null && !Objects.equals(lExecOrderId, lockedOrder.get("id")))
                || (lExecAmt != null && ((Number) lExecAmt).intValue() != lOrderPrice)
                || lOrderPrice != lPayAmt) {
                markReviewLocked(s, "PAYMENT_BINDING_MISMATCH");
                return new ChargeAttempt("LOST", null, "REVIEW");
            }
            if (!"PENDING_CONFIRM".equals(lockedOrder.get("state").toString())) {
                return new ChargeAttempt("ABORT", null, "ORDER_NOT_PENDING");
            }
            if (!afterLocks.isBefore(ts(lockedOrder, "confirm_until"))) {
                return new ChargeAttempt("ABORT", null, "ORDER_EXPIRED");
            }
            if (!"OPEN".equals(lockedPayment.get("state").toString())) {
                markReviewLocked(s, "PAYMENT_NOT_OPEN");
                return new ChargeAttempt("LOST", null, "REVIEW");
            }
            if (lOrderPrice > s.maxAmountCents()) {
                return new ChargeAttempt("ABORT", null, "OVER_BUDGET");
            }
            Optional<MandateLedger.ChargeRecord> recordOpt = ledger.recordChargeInTx(
                s.channelId(), s.authId(), s.execId(), reqId, pid, s.owner(), s.fence(), lOrderPrice
            );
            if (recordOpt.isEmpty()) {
                Instant atInsert = now();
                if (!atInsert.isBefore(leaseUntil)) {
                    return new ChargeAttempt("LOST", null, "FENCE_LOST");
                }
                if (!atInsert.isBefore(ts(auth, "expires_at"))) {
                    return new ChargeAttempt("ABORT", null, "MANDATE_EXPIRED");
                }
                if (!atInsert.isBefore(ts(lockedOrder, "confirm_until"))) {
                    return new ChargeAttempt("ABORT", null, "ORDER_EXPIRED");
                }
                return new ChargeAttempt("LOST", null, "CHARGE_GUARD_REJECTED");
            }
            return new ChargeAttempt("COMMITTED", recordOpt.get(), null);
        });

        if ("LOST".equals(attempt.action())) {
            return false;
        }
        if ("ABORT".equals(attempt.action())) {
            if ("PENDING_CONFIRM".equals(order.get("state").toString())) {
                trading.transition(s.userId(), reqId, "ORDER_EXPIRED".equals(attempt.abortReason()) ? "expire" : "cancel");
                return true;
            }
            if (!isRestoreActionApplied(reqId)) {
                scheduleRetryIfOwned(s.execId(), s.owner(), s.fence(), 1, "WAIT_RESTORE_ACTION", false);
                return false;
            }
            return tryFinishClosed(s, attempt.abortReason());
        }

        // Notify post-commit hook (throws ChargeResponseLostException to simulate lost network reply).
        try {
            ledger.notifyCommitted(attempt.record());
        } catch (RuntimeException lost) {
            markUnknown(s, "CHARGE_RESPONSE_LOST");
            return false;
        }
        if ("CHARGED".equals(attempt.record().outcome())) {
            return reconcileCharged(s, pid, attempt.record().amountCents());
        }
        trading.transition(s.userId(), reqId, "cancel");
        return true;
    }

    private boolean reconcileCharged(Owned s, String paymentId, int amountCents) {
        String reqId = (String) s.exec().get("request_id");
        Map<String, Object> receipt;
        try {
            receipt = payments.receivedFromMandateLedger(s.userId(), paymentId, s.channelId(), amountCents, reqId, s.activityId());
        } catch (Problem conflict) {
            markReview(s, conflict.code);
            return false;
        }
        faultInjector.afterReceiptCommit(s.execId(), s.channelId());
        String outcome = receipt.get("outcome").toString();
        if ("APPLIED".equals(outcome)) {
            var order = db.queryForMap("SELECT state,user_id,activity_id FROM ux_order WHERE request_id=?", reqId);
            var payment = db.queryForMap("SELECT state,request_id,user_id FROM ux_payment WHERE id=?", paymentId);
            if (!"CONFIRMED".equals(order.get("state").toString())
                || !"PAID".equals(payment.get("state").toString())
                || !Objects.equals(payment.get("request_id"), reqId)
                || !Objects.equals(order.get("user_id"), s.userId())
                || !Objects.equals(order.get("activity_id"), s.activityId())
                || !Objects.equals(payment.get("user_id"), s.userId())) {
                markReview(s, "APPLIED_STATE_MISMATCH");
                return false;
            }
            return tryFinishConsumed(s);
        }
        if ("REFUND_PENDING".equals(outcome) || "REFUNDED".equals(outcome)) {
            tx.run(() -> {
                db.update(
                    "UPDATE ux_auth_execution SET state='REFUND_PENDING',reason='LATE_CLOSE_REFUND',updated_at=CURRENT_TIMESTAMP(3) WHERE execution_id=? AND state IN ('PAYING','UNKNOWN') AND lease_owner=? AND fence=?",
                    s.execId(), s.owner(), s.fence()
                );
                return null;
            });
            return stepRefundPending(loadOwned(s.execId(), s.owner(), s.fence()));
        }
        markReview(s, "UNKNOWN_RECEIPT_OUTCOME");
        return false;
    }

    private boolean stepRefundPending(Owned s) {
        if (s == null) {
            return false;
        }
        String reqId = (String) s.exec().get("request_id");
        var rcRows = db.queryForList("SELECT outcome,amount_cents,payment_id FROM ux_payment_receipt WHERE channel_id=?", s.channelId());
        if (rcRows.isEmpty()) {
            markReview(s, "REFUND_MISSING_RECEIPT");
            return false;
        }
        var rc = rcRows.get(0);
        int amount = ((Number) rc.get("amount_cents")).intValue();
        String outcome = rc.get("outcome").toString();
        var rfRows = db.queryForList("SELECT payment_id,amount_cents,done_at FROM ux_refund WHERE channel_id=?", s.channelId());
        var sbRows = db.queryForList("SELECT amount_cents FROM ux_sandbox_refund WHERE channel_id=?", s.channelId());
        if (!rfRows.isEmpty() && (((Number) rfRows.get(0).get("amount_cents")).intValue() != amount
            || !Objects.equals(rfRows.get(0).get("payment_id"), rc.get("payment_id")))) {
            markReview(s, "REFUND_TASK_MISMATCH");
            return false;
        }
        if (!sbRows.isEmpty() && (sbRows.size() != 1 || ((Number) sbRows.get(0).get("amount_cents")).intValue() != amount)) {
            markReview(s, "REFUND_LEDGER_MISMATCH");
            return false;
        }
        boolean refundDone = "REFUNDED".equals(outcome)
            && !rfRows.isEmpty() && rfRows.get(0).get("done_at") != null
            && sbRows.size() == 1;
        if (!refundDone) {
            scheduleRetryIfOwned(s.execId(), s.owner(), s.fence(), 1, "WAIT_REFUND_WORKER", false);
            return false;
        }
        if (!isRestoreActionApplied(reqId)) {
            scheduleRetryIfOwned(s.execId(), s.owner(), s.fence(), 1, "WAIT_RESTORE_ACTION", false);
            return false;
        }
        faultInjector.afterRefundVerified(s.execId(), s.channelId());
        return tryFinishRefunded(s);
    }

    private void handleUnreadableChannel(Owned s, String reason) {
        tx.run(() -> {
            var aRows = db.queryForList("SELECT * FROM ux_trade_authorization WHERE id=? FOR UPDATE", s.authId());
            if (aRows.isEmpty() || !Objects.equals(aRows.get(0).get("active_execution_id"), s.execId())) {
                return null;
            }
            var eRows = db.queryForList("SELECT * FROM ux_auth_execution WHERE execution_id=? FOR UPDATE", s.execId());
            if (eRows.isEmpty() || !Objects.equals(eRows.get(0).get("lease_owner"), s.owner())
                || ((Number) eRows.get(0).get("fence")).longValue() != s.fence()) {
                return null;
            }
            int nextRetries = ((Number) eRows.get(0).get("retry_count")).intValue() + 1;
            if (nextRetries >= maxUnknownChecks) {
                markReviewLocked(s, "UNKNOWN_EXHAUSTED");
                return null;
            }
            long delay = Math.min(30L, 1L << Math.min(5, Math.max(0, nextRetries - 1)));
            Instant current = now();
            db.update(
                "UPDATE ux_auth_execution SET state='UNKNOWN',reason=?,retry_count=?,lease_owner=NULL,lease_until=NULL,next_retry_at=?,updated_at=? WHERE execution_id=?",
                truncate(reason, 64), nextRetries, Timestamp.from(current.plusSeconds(delay)), Timestamp.from(current), s.execId()
            );
            return null;
        });
    }

    private void markUnknown(Owned s, String reason) {
        tx.run(() -> {
            var eRows = db.queryForList("SELECT * FROM ux_auth_execution WHERE execution_id=? FOR UPDATE", s.execId());
            if (eRows.isEmpty() || !Objects.equals(eRows.get(0).get("lease_owner"), s.owner())
                || ((Number) eRows.get(0).get("fence")).longValue() != s.fence()) {
                return null;
            }
            Instant current = now();
            db.update(
                "UPDATE ux_auth_execution SET state='UNKNOWN',reason=?,lease_owner=NULL,lease_until=NULL,next_retry_at=?,updated_at=? WHERE execution_id=? AND state IN ('PAYING','UNKNOWN')",
                truncate(reason, 64), Timestamp.from(current), Timestamp.from(current), s.execId()
            );
            return null;
        });
    }

    private void markReview(Owned s, String reason) {
        tx.run(() -> {
            var aRows = db.queryForList("SELECT id,active_execution_id FROM ux_trade_authorization WHERE id=? FOR UPDATE", s.authId());
            if (aRows.isEmpty() || !Objects.equals(aRows.get(0).get("active_execution_id"), s.execId())) {
                return null;
            }
            db.queryForList("SELECT execution_id FROM ux_auth_execution WHERE execution_id=? FOR UPDATE", s.execId());
            markReviewLocked(s, reason);
            return null;
        });
    }

    private void markReviewLocked(Owned s, String reason) {
        Instant current = now();
        String prev = db.queryForObject("SELECT state FROM ux_auth_execution WHERE execution_id=?", String.class, s.execId());
        String tagged = truncate("REV:" + prev + ":" + reason, 64);
        db.update(
            "UPDATE ux_auth_execution SET state='REVIEW',reason=?,lease_owner=NULL,lease_until=NULL,next_retry_at=NULL,updated_at=? WHERE execution_id=?",
            tagged, Timestamp.from(current), s.execId()
        );
        db.update(
            "UPDATE ux_trade_authorization SET state='REVIEW',reason=?,version=version+1,updated_at=? WHERE id=?",
            truncate(reason, 64), Timestamp.from(current), s.authId()
        );
    }

    private boolean tryFinishNoTrade(Owned s, String reason) {
        return Boolean.TRUE.equals(tx.run(() -> {
            var aRows = db.queryForList("SELECT * FROM ux_trade_authorization WHERE id=? FOR UPDATE", s.authId());
            if (aRows.isEmpty() || !Objects.equals(aRows.get(0).get("active_execution_id"), s.execId())) {
                return false;
            }
            var auth = aRows.get(0);
            var eRows = db.queryForList("SELECT * FROM ux_auth_execution WHERE execution_id=? FOR UPDATE", s.execId());
            if (eRows.isEmpty() || !Objects.equals(eRows.get(0).get("lease_owner"), s.owner())
                || ((Number) eRows.get(0).get("fence")).longValue() != s.fence()) {
                return false;
            }
            String reqId = (String) eRows.get(0).get("request_id");
            if (reqId == null) {
                Trading.Request found = findRequestByKey(s.userId(), s.requestKey());
                if (found != null) {
                    reqId = found.id();
                    db.update("UPDATE ux_auth_execution SET request_id=? WHERE execution_id=? AND request_id IS NULL", reqId, s.execId());
                }
            }
            if (hasChargeEvidence(s.channelId())) {
                markReviewLocked(s, "UNEXPECTED_CHARGE");
                return false;
            }
            if (reqId != null) {
                var rq = db.queryForMap("SELECT state FROM ux_request WHERE id=?", reqId);
                if (!List.of("REJECTED", "EXPIRED").contains(rq.get("state").toString())) {
                    return false;
                }
                if (countByReq("ux_order", reqId) > 0 || countByReq("ux_payment", reqId) > 0) {
                    return false;
                }
                if (!isReleaseActionApplied(reqId)) {
                    return false;
                }
            }
            Integer existingOrders = db.queryForObject(
                "SELECT COUNT(*) FROM ux_order WHERE activity_id=? AND user_id=?",
                Integer.class, s.activityId(), s.userId()
            );
            Instant current = now();
            db.queryForList("SELECT id FROM ux_waitlist WHERE authorization_id=? FOR UPDATE", s.authId());
            db.update(
                "UPDATE ux_auth_execution SET state='NO_TRADE',reason=?,lease_owner=NULL,lease_until=NULL,next_retry_at=NULL,finished_at=?,updated_at=? WHERE execution_id=?",
                truncate(reason, 64), Timestamp.from(current), Timestamp.from(current), s.execId()
            );
            if (existingOrders != null && existingOrders > 0) {
                db.update("UPDATE ux_waitlist SET state='CANCELLED',updated_at=? WHERE authorization_id=? AND state IN ('WAITING','PROMOTING')", Timestamp.from(current), s.authId());
                db.update(
                    "UPDATE ux_trade_authorization SET state='CONFLICT',reason='EXISTING_ORDER',active_execution_id=NULL,finished_at=?,version=version+1,updated_at=? WHERE id=?",
                    Timestamp.from(current), Timestamp.from(current), s.authId()
                );
                return true;
            }
            if (auth.get("cancel_requested_at") != null) {
                db.update("UPDATE ux_waitlist SET state='CANCELLED',updated_at=? WHERE authorization_id=? AND state IN ('WAITING','PROMOTING')", Timestamp.from(current), s.authId());
                db.update(
                    "UPDATE ux_trade_authorization SET state='REVOKED',reason='USER_REVOKED',active_execution_id=NULL,finished_at=?,version=version+1,updated_at=? WHERE id=?",
                    Timestamp.from(current), Timestamp.from(current), s.authId()
                );
            } else if (!current.isBefore(ts(auth, "expires_at"))) {
                db.update("UPDATE ux_waitlist SET state='EXPIRED',updated_at=? WHERE authorization_id=? AND state IN ('WAITING','PROMOTING')", Timestamp.from(current), s.authId());
                db.update(
                    "UPDATE ux_trade_authorization SET state='EXPIRED',reason='MANDATE_EXPIRED',active_execution_id=NULL,finished_at=?,version=version+1,updated_at=? WHERE id=?",
                    Timestamp.from(current), Timestamp.from(current), s.authId()
                );
            } else {
                long delay = Math.min(30L, 1L << Math.min(5, Math.max(0, s.attemptNo() - 1)));
                db.update(
                    "UPDATE ux_waitlist SET state='WAITING',promoted_request_id=NULL,updated_at=? WHERE authorization_id=?",
                    Timestamp.from(current), s.authId()
                );
                db.update(
                    "UPDATE ux_trade_authorization SET state='ACTIVE',reason=?,active_execution_id=NULL,next_retry_at=?,version=version+1,updated_at=? WHERE id=?",
                    truncate(reason, 64), Timestamp.from(current.plusSeconds(delay)), Timestamp.from(current), s.authId()
                );
            }
            return true;
        }));
    }

    private boolean tryFinishConflict(Owned s, String reason) {
        return Boolean.TRUE.equals(tx.run(() -> {
            var aRows = db.queryForList("SELECT * FROM ux_trade_authorization WHERE id=? FOR UPDATE", s.authId());
            if (aRows.isEmpty() || !Objects.equals(aRows.get(0).get("active_execution_id"), s.execId())) {
                return false;
            }
            var eRows = db.queryForList("SELECT * FROM ux_auth_execution WHERE execution_id=? FOR UPDATE", s.execId());
            if (eRows.isEmpty() || !Objects.equals(eRows.get(0).get("lease_owner"), s.owner())
                || ((Number) eRows.get(0).get("fence")).longValue() != s.fence()) {
                return false;
            }
            if (hasChargeEvidence(s.channelId())) {
                markReviewLocked(s, "CONFLICT_WITH_CHARGE");
                return false;
            }
            Instant current = now();
            db.update("UPDATE ux_waitlist SET state='CANCELLED',updated_at=? WHERE authorization_id=? AND state IN ('WAITING','PROMOTING')", Timestamp.from(current), s.authId());
            db.update(
                "UPDATE ux_auth_execution SET state='CONFLICT',reason=?,lease_owner=NULL,lease_until=NULL,next_retry_at=NULL,finished_at=?,updated_at=? WHERE execution_id=?",
                truncate(reason, 64), Timestamp.from(current), Timestamp.from(current), s.execId()
            );
            db.update(
                "UPDATE ux_trade_authorization SET state='CONFLICT',reason=?,active_execution_id=NULL,finished_at=?,version=version+1,updated_at=? WHERE id=?",
                truncate(reason, 64), Timestamp.from(current), Timestamp.from(current), s.authId()
            );
            return true;
        }));
    }

    private boolean tryFinishClosed(Owned s, String reason) {
        return Boolean.TRUE.equals(tx.run(() -> {
            var aRows = db.queryForList("SELECT * FROM ux_trade_authorization WHERE id=? FOR UPDATE", s.authId());
            if (aRows.isEmpty() || !Objects.equals(aRows.get(0).get("active_execution_id"), s.execId())) {
                return false;
            }
            var auth = aRows.get(0);
            var eRows = db.queryForList("SELECT * FROM ux_auth_execution WHERE execution_id=? FOR UPDATE", s.execId());
            if (eRows.isEmpty() || !Objects.equals(eRows.get(0).get("lease_owner"), s.owner())
                || ((Number) eRows.get(0).get("fence")).longValue() != s.fence()) {
                return false;
            }
            Instant current = now();
            String authTarget = auth.get("cancel_requested_at") != null ? "REVOKED"
                : !current.isBefore(ts(auth, "expires_at")) ? "EXPIRED" : "CLOSED";
            db.update(
                "UPDATE ux_auth_execution SET state='CLOSED',reason=?,lease_owner=NULL,lease_until=NULL,next_retry_at=NULL,finished_at=?,updated_at=? WHERE execution_id=?",
                truncate(reason, 64), Timestamp.from(current), Timestamp.from(current), s.execId()
            );
            db.update(
                "UPDATE ux_trade_authorization SET state=?,reason=?,active_execution_id=NULL,finished_at=?,version=version+1,updated_at=? WHERE id=?",
                authTarget, truncate(reason, 64), Timestamp.from(current), Timestamp.from(current), s.authId()
            );
            return true;
        }));
    }

    private boolean tryFinishConsumed(Owned s) {
        return Boolean.TRUE.equals(tx.run(() -> {
            var aRows = db.queryForList("SELECT * FROM ux_trade_authorization WHERE id=? FOR UPDATE", s.authId());
            if (aRows.isEmpty()) {
                return false;
            }
            var auth = aRows.get(0);
            if ("CONSUMED".equals(auth.get("state").toString())) {
                return true;
            }
            if (!Objects.equals(auth.get("active_execution_id"), s.execId())) {
                return false;
            }
            var eRows = db.queryForList("SELECT * FROM ux_auth_execution WHERE execution_id=? FOR UPDATE", s.execId());
            if (eRows.isEmpty() || !Objects.equals(eRows.get(0).get("lease_owner"), s.owner())
                || ((Number) eRows.get(0).get("fence")).longValue() != s.fence()) {
                return false;
            }
            Instant current = now();
            String reason = auth.get("cancel_requested_at") != null ? "CHARGED_BEFORE_REVOKE" : null;
            db.update(
                "UPDATE ux_auth_execution SET state='APPLIED',reason=?,lease_owner=NULL,lease_until=NULL,next_retry_at=NULL,finished_at=?,updated_at=? WHERE execution_id=?",
                reason, Timestamp.from(current), Timestamp.from(current), s.execId()
            );
            db.update(
                "UPDATE ux_trade_authorization SET state='CONSUMED',used_count=1,reason=?,active_execution_id=NULL,finished_at=?,version=version+1,updated_at=? WHERE id=?",
                reason, Timestamp.from(current), Timestamp.from(current), s.authId()
            );
            return true;
        }));
    }

    private boolean tryFinishRefunded(Owned s) {
        return Boolean.TRUE.equals(tx.run(() -> {
            var aRows = db.queryForList("SELECT * FROM ux_trade_authorization WHERE id=? FOR UPDATE", s.authId());
            if (aRows.isEmpty()) {
                return false;
            }
            var auth = aRows.get(0);
            if ("REFUNDED".equals(auth.get("state").toString())) {
                return true;
            }
            if (!Objects.equals(auth.get("active_execution_id"), s.execId())) {
                return false;
            }
            var eRows = db.queryForList("SELECT * FROM ux_auth_execution WHERE execution_id=? FOR UPDATE", s.execId());
            if (eRows.isEmpty() || !Objects.equals(eRows.get(0).get("lease_owner"), s.owner())
                || ((Number) eRows.get(0).get("fence")).longValue() != s.fence()) {
                return false;
            }
            Instant current = now();
            String reason = auth.get("cancel_requested_at") != null ? "REFUNDED_AFTER_REVOKE" : "REFUNDED_LATE_CLOSE";
            db.update(
                "UPDATE ux_auth_execution SET state='REFUNDED',reason=?,lease_owner=NULL,lease_until=NULL,next_retry_at=NULL,finished_at=?,updated_at=? WHERE execution_id=?",
                reason, Timestamp.from(current), Timestamp.from(current), s.execId()
            );
            db.update(
                "UPDATE ux_trade_authorization SET state='REFUNDED',reason=?,active_execution_id=NULL,finished_at=?,version=version+1,updated_at=? WHERE id=?",
                reason, Timestamp.from(current), Timestamp.from(current), s.authId()
            );
            return true;
        }));
    }

    private void scheduleRetryIfOwned(String executionId, String owner, long fence, long delaySeconds, String reason, boolean incrementRetry) {
        tx.run(() -> {
            Instant current = now();
            db.update(
                "UPDATE ux_auth_execution SET lease_owner=NULL,lease_until=NULL,next_retry_at=?,reason=COALESCE(?,reason),retry_count=retry_count+?,updated_at=? WHERE execution_id=? AND lease_owner=? AND fence=? AND state NOT IN ('NO_TRADE','CONFLICT','CLOSED','APPLIED','REFUNDED','REVIEW')",
                Timestamp.from(current.plusSeconds(delaySeconds)),
                truncate(reason, 64),
                incrementRetry ? 1 : 0,
                Timestamp.from(current),
                executionId, owner, fence
            );
            return null;
        });
    }

    private Trading.Request findRequestByKey(long userId, String requestKey) {
        var rows = db.queryForList("SELECT id FROM ux_request WHERE user_id=? AND request_key=?", userId, requestKey);
        if (rows.isEmpty()) {
            return null;
        }
        return trading.result(userId, rows.get(0).get("id").toString());
    }

    private int countByReq(String table, String reqId) {
        Integer n = db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE request_id=?", Integer.class, reqId);
        return n == null ? 0 : n;
    }

    private boolean hasChargeEvidence(String channelId) {
        Integer charges = db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=? AND outcome='CHARGED'", Integer.class, channelId);
        Integer receipts = db.queryForObject("SELECT COUNT(*) FROM ux_payment_receipt WHERE channel_id=?", Integer.class, channelId);
        return (charges != null && charges > 0) || (receipts != null && receipts > 0);
    }

    private boolean isReleaseActionApplied(String reqId) {
        var rows = db.queryForList(
            "SELECT applied_at FROM ux_reservation_action WHERE request_id=? AND action IN ('RELEASE','RELEASE_KEEP')",
            reqId
        );
        return !rows.isEmpty() && rows.stream().allMatch(r -> r.get("applied_at") != null);
    }

    private boolean isRestoreActionApplied(String reqId) {
        var rows = db.queryForList(
            "SELECT applied_at FROM ux_reservation_action WHERE request_id=? AND action='RESTORE'",
            reqId
        );
        return !rows.isEmpty() && rows.stream().allMatch(r -> r.get("applied_at") != null);
    }

    /** Independent recovery & no-stock expiry sweep (does not depend on WAITING waitlist rows). */
    public int sweepExpiriesAndRecover() {
        if (!shouldSweep()) {
            return 0;
        }
        int handled = 0;
        // 1. Expire overdue PENDING_CONFIRM drafts.
        var overdueDrafts = db.queryForList(
            "SELECT id FROM ux_trade_authorization WHERE state='PENDING_CONFIRM' AND expires_at<=CURRENT_TIMESTAMP(3) ORDER BY expires_at,id LIMIT ?",
            String.class, batch
        );
        for (String id : overdueDrafts) {
            handled += Boolean.TRUE.equals(tx.run(() -> {
                var r = db.queryForList("SELECT state,expires_at FROM ux_trade_authorization WHERE id=? FOR UPDATE", id);
                if (r.isEmpty() || !"PENDING_CONFIRM".equals(r.get(0).get("state").toString())) {
                    return false;
                }
                Instant current = now();
                if (current.isBefore(ts(r.get(0), "expires_at"))) {
                    return false;
                }
                db.update(
                    "UPDATE ux_trade_authorization SET state='EXPIRED',reason='MANDATE_EXPIRED',finished_at=?,version=version+1,updated_at=? WHERE id=?",
                    Timestamp.from(current), Timestamp.from(current), id
                );
                return true;
            })) ? 1 : 0;
        }

        // 2. Expire overdue ACTIVE mandates (even with zero stock).
        var overdueActive = db.queryForList(
            """
                SELECT m.id FROM ux_trade_authorization m
                JOIN ux_activity a ON a.id=m.activity_id
                WHERE m.state='ACTIVE' AND (m.expires_at<=CURRENT_TIMESTAMP(3) OR a.ends_at<=CURRENT_TIMESTAMP(3))
                ORDER BY m.expires_at,m.id LIMIT ?
                """,
            String.class, batch
        );
        for (String id : overdueActive) {
            handled += Boolean.TRUE.equals(tx.run(() -> {
                var r = db.queryForList("SELECT state,activity_id,expires_at FROM ux_trade_authorization WHERE id=? FOR UPDATE", id);
                if (r.isEmpty() || !"ACTIVE".equals(r.get(0).get("state").toString())) {
                    return false;
                }
                Instant current = now();
                boolean mandateExpired = !current.isBefore(ts(r.get(0), "expires_at"));
                long actId = ((Number) r.get(0).get("activity_id")).longValue();
                var act = db.queryForList("SELECT ends_at FROM ux_activity WHERE id=?", actId);
                boolean activityClosed = !act.isEmpty() && !current.isBefore(ts(act.get(0), "ends_at"));
                if (!mandateExpired && !activityClosed) {
                    return false;
                }
                expireActiveLocked(id, current, mandateExpired ? "MANDATE_EXPIRED" : "ACTIVITY_CLOSED");
                return true;
            })) ? 1 : 0;
        }

        // 3. Recover non-terminal execution records whose lease expired or retry time arrived.
        var readyExecs = db.queryForList(
            """
                SELECT execution_id,authorization_id FROM ux_auth_execution
                WHERE state NOT IN ('NO_TRADE','CONFLICT','CLOSED','APPLIED','REFUNDED','REVIEW')
                  AND (lease_until IS NULL OR lease_until<=CURRENT_TIMESTAMP(3))
                  AND (next_retry_at IS NULL OR next_retry_at<=CURRENT_TIMESTAMP(3))
                ORDER BY next_retry_at,lease_until,execution_id LIMIT ?
                """,
            batch
        );
        for (var row : readyExecs) {
            String execId = row.get("execution_id").toString();
            String authId = row.get("authorization_id").toString();
            String newOwner = Trading.uuid();
            Long newFence = takeOverLease(authId, execId, newOwner);
            if (newFence != null) {
                drive(execId, newOwner, newFence);
                handled++;
            }
        }
        return handled;
    }

    Long takeOverLease(String authId, String execId, String newOwner) {
        return tx.run(() -> {
            var aRows = db.queryForList("SELECT active_execution_id FROM ux_trade_authorization WHERE id=? FOR UPDATE", authId);
            if (aRows.isEmpty() || !Objects.equals(aRows.get(0).get("active_execution_id"), execId)) {
                return null;
            }
            var eRows = db.queryForList("SELECT state,lease_until,next_retry_at,fence FROM ux_auth_execution WHERE execution_id=? FOR UPDATE", execId);
            if (eRows.isEmpty()) {
                return null;
            }
            var e = eRows.get(0);
            String state = e.get("state").toString();
            if (EXEC_TERMINAL_STATES.contains(state) || "REVIEW".equals(state)) {
                return null;
            }
            Instant current = now();
            Instant leaseUntil = ts(e, "lease_until");
            Instant nextRetry = ts(e, "next_retry_at");
            if ((leaseUntil != null && current.isBefore(leaseUntil))
                || (nextRetry != null && current.isBefore(nextRetry))) {
                return null;
            }
            long nextFence = ((Number) e.get("fence")).longValue() + 1;
            Instant until = current.plusSeconds(leaseSeconds);
            db.update(
                "UPDATE ux_auth_execution SET lease_owner=?,lease_until=?,fence=?,updated_at=? WHERE execution_id=?",
                newOwner, Timestamp.from(until), nextFence, Timestamp.from(current), execId
            );
            return nextFence;
        });
    }
}

@RestController
@ConditionalOnProperty(name = "upgrade.core32.enabled", havingValue = "false", matchIfMissing = true)
@RequestMapping("/v2/account/purchase-mandates")
class TradeMandateApi {
    public record VersionBody(long version) {}

    private final TradeMandates service;

    TradeMandateApi(TradeMandates service) {
        this.service = service;
    }

    private long user(HttpServletRequest req) {
        return ((Auth.Identity) req.getAttribute("identity")).user();
    }

    @GetMapping
    List<TradeMandates.MandateView> list(HttpServletRequest req) {
        return service.list(user(req));
    }

    @GetMapping("/{id}")
    TradeMandates.MandateView detail(@PathVariable String id, HttpServletRequest req) {
        return service.get(user(req), id);
    }

    @PostMapping("/{id}/confirm")
    TradeMandates.MandateView confirm(@PathVariable String id, @RequestBody VersionBody body, HttpServletRequest req) {
        return service.confirm(user(req), id, body.version());
    }

    @PostMapping("/{id}/revoke")
    TradeMandates.MandateView revoke(@PathVariable String id, @RequestBody VersionBody body, HttpServletRequest req) {
        return service.revoke(user(req), id, body.version());
    }
}
