package com.eventflow;

import static com.eventflow.PipelineMetrics.Stage.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class Trading {
    public record Request(
        String id,
        long userId,
        long activityId,
        String hash,
        String state,
        String reason,
        Instant deadline
    ) {}

    public record Event(int schemaVersion, String eventId, String requestId, long activityId) {}

    private record RequestRow(Request request, String requestKey, Integer mandateMaxAmountCents) {}

    static final String MANDATE_REQUEST_PREFIX = "agt_r_";
    static final String MANDATE_CHANNEL_PREFIX = "agt_c_";
    static final String MANDATE_WAITLIST_PREFIX = "agt_w_";

    static boolean isReservedMandateRequestKey(String key) {
        return key != null && key.toLowerCase(java.util.Locale.ROOT).startsWith(MANDATE_REQUEST_PREFIX);
    }

    static boolean isReservedMandateChannelId(String channelId) {
        return channelId != null && channelId.toLowerCase(java.util.Locale.ROOT).startsWith(MANDATE_CHANNEL_PREFIX);
    }

    static boolean isReservedMandateKey(String key) {
        if (key == null) {
            return false;
        }
        String lower = key.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith(MANDATE_REQUEST_PREFIX)
            || lower.startsWith(MANDATE_CHANNEL_PREFIX)
            || lower.startsWith(MANDATE_WAITLIST_PREFIX);
    }

    @Autowired(required = false)
    private PipelineMetrics telemetry = new PipelineMetrics();

    @Value("${upgrade.compact-transactions:true}")
    private boolean compactTransactions = true;

    private final JdbcTemplate db;
    private final Transactions tx;
    private volatile Boolean mysqlDialect;

    @Autowired(required = false)
    private Faults faults;

    @Autowired(required = false)
    private OrderProjection projection;

    @Autowired(required = false)
    private CloseTasks closeTasks;

    @Autowired(required = false)
    private CoreModeGate coreModeGate;

    public Trading(JdbcTemplate db, Transactions tx) {
        this.db = db;
        this.tx = tx;
    }

    private boolean isMySqlDialect() {
        Boolean cached = mysqlDialect;
        if (cached != null) {
            return cached;
        }
        try {
            var ds = db == null ? null : db.getDataSource();
            if (ds == null) {
                return false;
            }
            try (var conn = ds.getConnection()) {
                String product = conn.getMetaData().getDatabaseProductName();
                boolean detected = product != null && product.toLowerCase(java.util.Locale.ROOT).contains("mysql");
                mysqlDialect = detected;
                return detected;
            }
        } catch (Exception failure) {
            org.slf4j.LoggerFactory.getLogger(Trading.class)
                .warn("Database dialect detection failed; falling back to FOR UPDATE until next attempt", failure);
            return false;
        }
    }

    private Map<String, Object> activityRead(long id) {
        var rows = db.queryForList("SELECT * FROM ux_activity WHERE id=?", id);
        if (rows.isEmpty()) {
            throw new Problem(404, "ACTIVITY_NOT_FOUND");
        }
        return rows.get(0);
    }

    /**
     * Acquires a shared read lock (MySQL FOR SHARE) on ux_reservation_epoch so concurrent async
     * accepts/adjudications never block each other or the order-creation consumer (ux_activity),
     * while Reservations.rebuild() fences them with ux_reservation_epoch FOR UPDATE.
     */
    private boolean verifyEpochShared(long activity, String epoch) {
        String sql = isMySqlDialect()
            ? "SELECT epoch FROM ux_reservation_epoch WHERE activity_id=? FOR SHARE"
            : "SELECT epoch FROM ux_reservation_epoch WHERE activity_id=? FOR UPDATE";
        var rows = telemetry.measure(SQL_EPOCH_CHECK, () -> db.queryForList(sql, activity));
        return !rows.isEmpty() && epoch.equals(rows.get(0).get("epoch"));
    }

    private Request readWinnerAfterCollision(long user, String key, long activity, boolean validateHash) {
        for (int attempt = 0; attempt < 10; attempt++) {
            var found = requests("WHERE user_id=? AND request_key=?", user, key);
            if (!found.isEmpty()) {
                Request winner = found.get(0);
                if (validateHash && !winner.hash().equals(hash(activity))) {
                    throw new Problem(409, "IDEMPOTENCY_CONFLICT");
                }
                return winner;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return null;
    }

    private void legacy() {
        if (coreModeGate != null) {
            coreModeGate.legacy();
        }
    }

    static String uuid() {
        return UUID.randomUUID().toString();
    }

    private <T> T read(PipelineMetrics.Stage stage, String sql, Class<T> type, Object... args) {
        return telemetry.measure(stage, () -> db.queryForObject(sql, type, args));
    }

    private int write(PipelineMetrics.Stage stage, String sql, Object... args) {
        return telemetry.measure(stage, () -> db.update(sql, args));
    }

    Instant now() {
        return read(SQL_CLOCK, "SELECT CURRENT_TIMESTAMP(3)", Timestamp.class).toInstant();
    }

    static String hash(long activity) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(("v1:activity:" + activity).getBytes(StandardCharsets.UTF_8))
            );
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private List<RequestRow> requestRows(String suffix, Object... args) {
        return telemetry.measure(SQL_REQUEST_READ, () -> db.query(
            "SELECT * FROM ux_request " + suffix,
            (r, n) -> {
                Integer mandateMax = null;
                var meta = r.getMetaData();
                // Legacy H2 tests prior to V23 may omit mandate_max_amount_cents; read safely when present.
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    if ("mandate_max_amount_cents".equalsIgnoreCase(meta.getColumnLabel(i))) {
                        Object raw = r.getObject(i);
                        mandateMax = raw == null ? null : ((Number) raw).intValue();
                        break;
                    }
                }
                return new RequestRow(
                    new Request(
                        r.getString("id"),
                        r.getLong("user_id"),
                        r.getLong("activity_id"),
                        r.getString("payload_hash"),
                        r.getString("state"),
                        r.getString("reason"),
                        r.getTimestamp("deadline").toInstant()
                    ),
                    r.getString("request_key"),
                    mandateMax
                );
            },
            args
        ));
    }

    private List<Request> requests(String suffix, Object... args) {
        return requestRows(suffix, args).stream().map(RequestRow::request).toList();
    }

    String requestKeyOf(long user, String id) {
        var rows = requestRows("WHERE id=? AND user_id=?", id, user);
        if (rows.isEmpty()) {
            throw new Problem(404, "REQUEST_NOT_FOUND");
        }
        return rows.get(0).requestKey();
    }

    public Request existing(long user, String key, long activity) {
        validate(key, activity);
        List<Request> found = requests("WHERE user_id=? AND request_key=?", user, key);
        if (found.isEmpty()) {
            return null;
        }
        if (!found.get(0).hash().equals(hash(activity))) {
            throw new Problem(409, "IDEMPOTENCY_CONFLICT");
        }
        return found.get(0);
    }

    public Request result(long user, String id) {
        List<Request> found = requests("WHERE id=? AND user_id=?", id, user);
        if (found.isEmpty()) {
            throw new Problem(404, "REQUEST_NOT_FOUND");
        }
        return found.get(0);
    }

    static void validate(String key, long activity) {
        if (activity <= 0 || key == null || !key.matches("[A-Za-z0-9_-]{8,64}")) {
            throw new Problem(400, "INVALID_REQUEST");
        }
    }

    private Map<String, Object> activity(long id) {
        return activity(id, MAINTENANCE_LOCK_QUERY);
    }

    private Map<String, Object> activity(long id, PipelineMetrics.Stage stage) {
        // Includes pool/network/query execution as well as any row lock wait.
        var rows = telemetry.measure(stage, () -> db.queryForList("SELECT * FROM ux_activity WHERE id=? FOR UPDATE", id));
        if (rows.isEmpty()) {
            throw new Problem(404, "ACTIVITY_NOT_FOUND");
        }
        return rows.get(0);
    }

    private Instant instant(Map<String, Object> row, String field) {
        return ((Timestamp) row.get(field)).toInstant();
    }

    public Request accept(long user, String key, long activity, boolean synchronous) {
        return accept(user, key, activity, synchronous, null);
    }

    Request acceptReserved(long user, String key, long activity, boolean synchronous, String epoch) {
        if (epoch == null) {
            throw new Problem(503, "RESERVATION_RECOVERY_REQUIRED");
        }
        return accept(user, key, activity, synchronous, epoch);
    }

    private Request accept(long user, String key, long activity, boolean synchronous, String epoch) {
        if (isReservedMandateKey(key)) {
            throw new Problem(400, "RESERVED_PREFIX");
        }
        return telemetry.measure(ACCEPT_TX, () -> acceptTransaction(user, key, activity, synchronous, epoch, null, null, null));
    }

    Request acceptReservedMandate(
        long user,
        String key,
        long activity,
        String epoch,
        int maxAmountCents,
        java.util.function.Consumer<Map<String, Object>> beforeWriteCheck,
        java.util.function.Consumer<Request> afterAcceptInTx
    ) {
        if (epoch == null) {
            throw new Problem(503, "RESERVATION_RECOVERY_REQUIRED");
        }
        if (!isReservedMandateRequestKey(key) || maxAmountCents <= 0) {
            throw new Problem(400, "INVALID_MANDATE_REQUEST");
        }
        return telemetry.measure(
            ACCEPT_TX,
            () -> acceptTransaction(user, key, activity, false, epoch, maxAmountCents, beforeWriteCheck, afterAcceptInTx)
        );
    }

    private Request acceptTransaction(
        long user,
        String key,
        long activity,
        boolean synchronous,
        String epoch,
        Integer mandateMaxAmountCents,
        java.util.function.Consumer<Map<String, Object>> beforeWriteCheck,
        java.util.function.Consumer<Request> afterAcceptInTx
    ) {
        legacy();
        validate(key, activity);
        String payloadHash = hash(activity);
        try {
            return tx.run(() -> {
                // Strict lock DAG order: (mandate auth -> exec -> waitlist) -> ux_reservation_epoch (S) -> ux_activity (X only if sync) -> ux_request.
                Map<String, Object> a;
                if (mandateMaxAmountCents != null) {
                    // Snapshot read activity before epoch lock only after mandate lock has validated authorization.
                    if (beforeWriteCheck != null) {
                        beforeWriteCheck.accept(Map.of());
                    }
                    if (!verifyEpochShared(activity, epoch)) {
                        throw new Problem(503, "RESERVATION_EPOCH_CHANGED");
                    }
                    a = activityRead(activity);
                    int priceCents = ((Number) a.get("price_cents")).intValue();
                    if (priceCents > mandateMaxAmountCents) {
                        throw new Problem(409, "OVER_BUDGET");
                    }
                } else {
                    if (epoch != null && !verifyEpochShared(activity, epoch)) {
                        throw new Problem(503, "RESERVATION_EPOCH_CHANGED");
                    }
                    if (synchronous) {
                        a = activity(activity, ACCEPT_LOCK_QUERY);
                        telemetry.untilTransactionCompletion(ACCEPT_LOCK_HELD);
                    } else {
                        a = activityRead(activity);
                    }
                }
                Request replay = existing(user, key, activity);
                if (replay != null) {
                    if (afterAcceptInTx != null) {
                        afterAcceptInTx.accept(replay);
                    }
                    return replay;
                }
                Instant now = now();
                if (now.isBefore(instant(a, "starts_at")) || !now.isBefore(instant(a, "ends_at"))) {
                    throw new Problem(409, "ACTIVITY_CLOSED");
                }
                String id = uuid();
                if (mandateMaxAmountCents != null) {
                    write(
                        SQL_REQUEST_INSERT,
                        "INSERT INTO ux_request(id,user_id,request_key,activity_id,payload_hash,state,created_at,deadline,mandate_max_amount_cents) VALUES(?,?,?,?,?,'ACCEPTED',?,?,?)",
                        id, user, key, activity, payloadHash, Timestamp.from(now), a.get("process_until"), mandateMaxAmountCents
                    );
                } else {
                    write(
                        SQL_REQUEST_INSERT,
                        "INSERT INTO ux_request(id,user_id,request_key,activity_id,payload_hash,state,created_at,deadline) VALUES(?,?,?,?,?,'ACCEPTED',?,?)",
                        id, user, key, activity, payloadHash, Timestamp.from(now), a.get("process_until")
                    );
                }
                if (synchronous) {
                    var completed = processLocked(id, activity, a);
                    return compactTransactions ? completed : result(user, id);
                }
                write(
                    SQL_OUTBOX_INSERT,
                    "INSERT INTO ux_outbox(id,request_id,activity_id,next_at,created_at) VALUES(?,?,?,?,?)",
                    uuid(), id, activity, Timestamp.from(now), Timestamp.from(now)
                );
                Request accepted = compactTransactions
                    ? new Request(id, user, activity, payloadHash, "ACCEPTED", null, instant(a, "process_until"))
                    : result(user, id);
                if (afterAcceptInTx != null) {
                    afterAcceptInTx.accept(accepted);
                }
                return accepted;
            });
        } catch (DuplicateKeyException collision) {
            Request replay = readWinnerAfterCollision(user, key, activity, true);
            if (replay == null) {
                throw collision;
            }
            return replay;
        }
    }

    // Serialize adjudication with accept via UNIQUE(user_id, request_key) and fence against
    // recovery via shared lock on ux_reservation_epoch (no ux_activity exclusive lock).
    Request adjudicateReservation(long user, String key, long activity) {
        return adjudicateReservation(user, key, activity, null);
    }

    Request adjudicateReservation(long user, String key, long activity, String epoch) {
        legacy();
        validate(key, activity);
        try {
            return tx.run(() -> {
                if (epoch != null && !verifyEpochShared(activity, epoch)) {
                    return null;
                }
                activityRead(activity);
                var found = requests("WHERE user_id=? AND request_key=?", user, key);
                if (!found.isEmpty()) {
                    return found.get(0);
                }
                Instant now = now();
                String id = uuid();
                write(
                    SQL_REQUEST_INSERT,
                    "INSERT INTO ux_request(id,user_id,request_key,activity_id,payload_hash,state,reason,created_at,deadline,completed_at) VALUES(?,?,?,?,?,'EXPIRED','RESERVATION_ABANDONED',?,?,?)",
                    id, user, key, activity, hash(activity), Timestamp.from(now), Timestamp.from(now), Timestamp.from(now)
                );
                reservationAction(id, "RELEASE", now);
                return result(user, id);
            });
        } catch (DuplicateKeyException collision) {
            // Another activity or concurrent accept may have claimed the globally unique user/key pair.
            Request winner = readWinnerAfterCollision(user, key, activity, false);
            if (winner == null) {
                throw collision;
            }
            return winner;
        }
    }

    void expireForRecovery(long activity) {
        legacy();
        for (var request : requests("WHERE activity_id=? AND state='ACCEPTED' FOR UPDATE", activity)) {
            finish(request, "EXPIRED", "RESERVATION_RECOVERY", now());
        }
    }

    public Request process(Event event) {
        legacy();
        return telemetry.measure(ORDER_TX, () -> tx.run(() -> {
            var a = activity(event.activityId(), ORDER_LOCK_QUERY);
            telemetry.untilTransactionCompletion(ORDER_LOCK_HELD);
            Integer match = read(
                SQL_EVENT_CHECK,
                "SELECT COUNT(*) FROM ux_outbox WHERE id=? AND request_id=? AND activity_id=?",
                Integer.class,
                event.eventId(),
                event.requestId(),
                event.activityId()
            );
            if (match == null || match != 1) {
                throw new Problem(400, "EVENT_MISMATCH");
            }
            return processLocked(event.requestId(), event.activityId(), a);
        }));
    }

    private Request processLocked(String id, long activity, Map<String, Object> a) {
        var rows = requestRows("WHERE id=? AND activity_id=? FOR UPDATE", id, activity);
        if (rows.isEmpty()) {
            throw new Problem(400, "EVENT_MISMATCH");
        }
        RequestRow row = rows.get(0);
        Request r = row.request();
        if (!r.state().equals("ACCEPTED")) {
            return r;
        }
        Instant now = now();
        if (!now.isBefore(r.deadline())) {
            return finish(r, "EXPIRED", "PROCESS_DEADLINE", now);
        }
        // Zero extra SQL for ordinary orders: reuse request_key and budget snapshot from the row already locked.
        boolean reservedPrefix = isReservedMandateRequestKey(row.requestKey());
        Integer mandateMax = row.mandateMaxAmountCents();
        if (reservedPrefix != (mandateMax != null)) {
            return finish(r, "REJECTED", "MANDATE_SNAPSHOT_MISMATCH", now);
        }
        if (mandateMax != null && ((Number) a.get("price_cents")).intValue() > mandateMax) {
            return finish(r, "REJECTED", "OVER_BUDGET", now);
        }
        if (read(
            SQL_DUPLICATE_CHECK,
            "SELECT COUNT(*) FROM ux_order WHERE activity_id=? AND user_id=?",
            Integer.class,
            activity,
            r.userId()
        ) > 0) {
            return finish(r, "REJECTED", "ALREADY_PURCHASED", now);
        }
        if (write(SQL_STOCK_UPDATE, "UPDATE ux_activity SET available=available-1 WHERE id=? AND available>0", activity) == 0) {
            return finish(r, "REJECTED", "SOLD_OUT", now);
        }
        write(
            SQL_ORDER_INSERT,
            "INSERT INTO ux_order(id,request_id,activity_id,user_id,price_cents,state,confirm_until,created_at) VALUES(?,?,?,?,?,'PENDING_CONFIRM',?,?)",
            uuid(), id, activity, r.userId(), a.get("price_cents"), Timestamp.from(now.plusSeconds(300)), Timestamp.from(now)
        );
        if (projection != null) {
            projection.changed((String) order(r.userId(), id).get("id"));
        }
        if (closeTasks != null) {
            closeTasks.created(id, r.userId(), now.plusSeconds(300));
        }
        return finish(r, "SUCCEEDED", null, now);
    }

    private Request finish(Request request, String state, String reason, Instant now) {
        int changed = write(
            SQL_REQUEST_FINISH,
            "UPDATE ux_request SET state=?,reason=?,completed_at=? WHERE id=? AND state='ACCEPTED'",
            state, reason, Timestamp.from(now), request.id()
        );
        if (changed == 1) {
            String action = "SUCCEEDED".equals(state)
                ? "CONFIRM"
                : "ALREADY_PURCHASED".equals(reason) ? "RELEASE_KEEP" : "RELEASE";
            reservationAction(request.id(), action, now);
        }
        if (compactTransactions && changed == 1) {
            return new Request(request.id(), request.userId(), request.activityId(), request.hash(), state, reason, request.deadline());
        }
        return requests("WHERE id=?", request.id()).get(0);
    }

    private void reservationAction(String request, String action, Instant now) {
        write(
            SQL_ACTION_INSERT,
            """
                INSERT INTO ux_reservation_action(id,request_id,action,next_at,created_at)
                SELECT ?,?,?,?,? WHERE NOT EXISTS(
                  SELECT 1 FROM ux_reservation_action WHERE request_id=? AND action=?
                )
                """,
            uuid(), request, action, Timestamp.from(now), Timestamp.from(now), request, action
        );
    }

    public Map<String, Object> order(long user, String request) {
        var rows = db.queryForList("SELECT * FROM ux_order WHERE request_id=? AND user_id=?", request, user);
        if (rows.isEmpty()) {
            throw new Problem(404, "ORDER_NOT_FOUND");
        }
        return rows.get(0);
    }

    public Map<String, Object> transition(long user, String request, String action) {
        return transition(user, request, action, false);
    }

    Map<String, Object> transitionExternal(long user, String request, String action) {
        if (isReservedMandateRequestKey(requestKeyOf(user, request))) {
            throw new Problem(403, "MANDATE_MANAGED_ORDER");
        }
        return transition(user, request, action, false);
    }

    Map<String, Object> paymentConfirm(long user, String request) {
        return transition(user, request, "confirm", true);
    }

    private Map<String, Object> transition(long user, String request, String action, boolean payment) {
        legacy();
        if (!List.of("confirm", "cancel", "expire").contains(action)) {
            throw new Problem(400, "INVALID_ACTION");
        }
        Request r = result(user, request);
        return tx.run(() -> {
            activity(r.activityId());
            var o = order(user, request);
            String state = (String) o.get("state");
            if (!state.equals("PENDING_CONFIRM")) {
                return o;
            }
            if (action.equals("confirm")
                && !payment
                && closeTasks != null
                && db.queryForObject("SELECT COUNT(*) FROM ux_payment WHERE request_id=?", Integer.class, request) > 0) {
                throw new Problem(409, "PAYMENT_REQUIRED");
            }
            Instant now = now();
            boolean expired = !now.isBefore(instant(o, "confirm_until"));
            if (action.equals("expire") && !expired) {
                return o;
            }
            String next = expired ? "EXPIRED" : action.equals("confirm") ? "CONFIRMED" : "CANCELLED";
            if (!next.equals("CONFIRMED") && closeTasks != null) {
                Integer paymentConflict = db.queryForObject(
                    "SELECT COUNT(*) FROM ux_payment p WHERE p.request_id=? AND ("
                        + "p.state<>'OPEN' OR p.amount_cents<>? OR p.user_id<>? "
                        + "OR EXISTS(SELECT 1 FROM ux_payment_receipt rc WHERE rc.payment_id=p.id))",
                    Integer.class,
                    request,
                    o.get("price_cents"),
                    user
                );
                if (paymentConflict != null && paymentConflict > 0) {
                    throw new Problem(409, "PAYMENT_STATE_CONFLICT");
                }
            }
            int changed = db.update("UPDATE ux_order SET state=? WHERE id=? AND state='PENDING_CONFIRM'", next, o.get("id"));
            if (changed == 1 && projection != null) {
                projection.changed((String) o.get("id"));
            }
            if (changed == 1 && closeTasks != null) {
                closeTasks.completed(request);
            }
            if (changed == 1 && !next.equals("CONFIRMED")) {
                db.update("UPDATE ux_activity SET available=available+1 WHERE id=?", r.activityId());
                reservationAction(r.id(), "RESTORE", now);
                if (faults != null) {
                    faults.hit("cancel-before-commit");
                }
                invalidate("ux:sold:{" + r.activityId() + "}");
            }
            return order(user, request);
        });
    }

    // Called within the same business transaction; generation makes acknowledgement conditional.
    void invalidate(String key) {
        String gen = uuid();
        if (db.update("UPDATE ux_invalidation SET generation=?,created_at=CURRENT_TIMESTAMP(3) WHERE cache_key=?", gen, key) == 0) {
            db.update("INSERT INTO ux_invalidation(cache_key,generation,created_at) VALUES(?,?,CURRENT_TIMESTAMP(3))", key, gen);
        }
    }

    public void expireAccepted(long user, String id) {
        legacy();
        var initial = result(user, id);
        tx.run(() -> {
            activity(initial.activityId());
            var rows = requests("WHERE id=? AND user_id=? FOR UPDATE", id, user);
            if (rows.isEmpty()) {
                return null;
            }
            Request current = rows.get(0);
            if ("ACCEPTED".equals(current.state()) && !now().isBefore(current.deadline())) {
                finish(current, "EXPIRED", "PROCESS_DEADLINE", now());
            }
            return null;
        });
    }

    public void expireRequests() {
        var pending = requests("WHERE state='ACCEPTED' AND deadline<=CURRENT_TIMESTAMP(3) ORDER BY deadline LIMIT 100");
        for (Request r : pending) {
            tx.run(() -> {
                activity(r.activityId());
                var locked = requests("WHERE id=? FOR UPDATE", r.id()).get(0);
                if (!now().isBefore(locked.deadline())) {
                    finish(locked, "EXPIRED", "PROCESS_DEADLINE", now());
                }
                return null;
            });
        }
        if (closeTasks != null) {
            return; // Durable delayed-close workers own order expiry.
        }
        var orders = db.queryForList(
            "SELECT request_id,user_id FROM ux_order WHERE state='PENDING_CONFIRM' AND confirm_until<=CURRENT_TIMESTAMP(3) LIMIT 100"
        );
        for (var o : orders) {
            transition(((Number) o.get("user_id")).longValue(), (String) o.get("request_id"), "expire");
        }
    }

    public Map<String, Object> invariants() {
        long badStock = db.queryForObject(
            "SELECT COUNT(*) FROM ux_activity a WHERE available<0 OR available>capacity "
                + "OR available+(SELECT COUNT(*) FROM ux_order o WHERE o.activity_id=a.id AND o.state IN ('PENDING_CONFIRM','CONFIRMED'))<>capacity",
            Long.class
        );
        long mismatched = db.queryForObject(
            "SELECT COUNT(*) FROM ux_request r WHERE (state='SUCCEEDED' AND NOT EXISTS(SELECT 1 FROM ux_order o WHERE o.request_id=r.id)) "
                + "OR (state<>'SUCCEEDED' AND EXISTS(SELECT 1 FROM ux_order o WHERE o.request_id=r.id)) "
                + "OR NOT EXISTS(SELECT 1 FROM ux_activity a WHERE a.id=r.activity_id)",
            Long.class
        );
        long pending = db.queryForObject("SELECT COUNT(*) FROM ux_request WHERE state='ACCEPTED'", Long.class);
        return Map.of("stockViolations", badStock, "stateViolations", mismatched, "pending", pending);
    }
}
