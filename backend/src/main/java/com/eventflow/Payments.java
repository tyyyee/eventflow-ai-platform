package com.eventflow;

import java.sql.Timestamp;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Payment orchestration with a durable simulated provider; no real-money integration. */
@Service
public class Payments {
    private final JdbcTemplate db;
    private final Transactions tx;
    private final Trading trading;

    @Value("${upgrade.jobs:true}")
    private boolean jobs;

    @Value("${upgrade.core32.enabled:false}")
    private boolean core32;

    @Autowired(required = false)
    private CoreModeGate coreModeGate;

    public Payments(JdbcTemplate db, Transactions tx, Trading trading) {
        this.db = db;
        this.tx = tx;
        this.trading = trading;
    }

    private void lock(String request, long user) {
        var r = trading.result(user, request);
        db.queryForList("SELECT id FROM ux_activity WHERE id=? FOR UPDATE", r.activityId());
    }

    public Map<String, Object> create(long user, String request) {
        return createInternal(user, request, false);
    }

    Map<String, Object> createForMandate(long user, String request) {
        return createInternal(user, request, true);
    }

    private Map<String, Object> createInternal(long user, String request, boolean internalMandate) {
        if (coreModeGate != null) {
            coreModeGate.legacy();
        }
        if (!internalMandate && Trading.isReservedMandateRequestKey(trading.requestKeyOf(user, request))) {
            throw new Problem(403, "MANDATE_MANAGED_PAYMENT");
        }
        return tx.run(() -> {
            lock(request, user);
            var previous = db.queryForList("SELECT * FROM ux_payment WHERE request_id=?", request);
            if (!previous.isEmpty()) {
                return previous.get(0);
            }
            var order = trading.order(user, request);
            if (!"PENDING_CONFIRM".equals(order.get("state"))
                || !trading.now().isBefore(((Timestamp) order.get("confirm_until")).toInstant())) {
                throw new Problem(409, "ORDER_NOT_PAYABLE");
            }
            String id = Trading.uuid();
            db.update(
                "INSERT INTO ux_payment(id,request_id,user_id,amount_cents,state,created_at) VALUES(?,?,?,?,'OPEN',CURRENT_TIMESTAMP(3))",
                id, request, user, order.get("price_cents")
            );
            return get(user, id);
        });
    }

    public Map<String, Object> get(long user, String payment) {
        var rows = db.queryForList("SELECT * FROM ux_payment WHERE id=? AND user_id=?", payment, user);
        if (rows.isEmpty()) {
            throw new Problem(404, "PAYMENT_NOT_FOUND");
        }
        var result = rows.get(0);
        result.put(
            "receipts",
            db.queryForList(
                "SELECT channel_id,amount_cents,outcome FROM ux_payment_receipt WHERE payment_id=? ORDER BY created_at,channel_id",
                payment
            )
        );
        return result;
    }

    // Authenticated sandbox callback: channelId is a stable provider transaction identifier.
    public Map<String, Object> received(long user, String payment, String channelId, int amount) {
        return receivedInternal(user, payment, channelId, amount, false, null, null);
    }

    Map<String, Object> receivedFromMandateLedger(
        long user,
        String payment,
        String channelId,
        int amount,
        String expectedRequestId,
        long expectedActivityId
    ) {
        if (expectedRequestId == null || expectedRequestId.isBlank() || expectedActivityId <= 0) {
            throw new Problem(400, "INVALID_MANDATE_RECEIPT_BINDING");
        }
        return receivedInternal(user, payment, channelId, amount, true, expectedRequestId, expectedActivityId);
    }

    private Map<String, Object> receivedInternal(
        long user,
        String payment,
        String channelId,
        int amount,
        boolean internalMandate,
        String expectedRequestId,
        Long expectedActivityId
    ) {
        if (coreModeGate != null) {
            coreModeGate.legacy();
        }
        if (channelId == null || !channelId.matches("[A-Za-z0-9_-]{8,64}")) {
            throw new Problem(400, "INVALID_CHANNEL_ID");
        }
        if (!internalMandate && Trading.isReservedMandateChannelId(channelId)) {
            throw new Problem(400, "RESERVED_PREFIX");
        }
        var initial = get(user, payment);
        String initialRequestId = (String) initial.get("request_id");
        if (expectedRequestId != null && !Objects.equals(initialRequestId, expectedRequestId)) {
            throw new Problem(409, "PAYMENT_REQUEST_MISMATCH");
        }
        if (!internalMandate && Trading.isReservedMandateRequestKey(trading.requestKeyOf(user, initialRequestId))) {
            throw new Problem(403, "MANDATE_MANAGED_PAYMENT");
        }
        return tx.run(() -> {
            var req = trading.result(user, initialRequestId);
            if (expectedRequestId != null && !Objects.equals(req.id(), expectedRequestId)) {
                throw new Problem(409, "PAYMENT_REQUEST_MISMATCH");
            }
            if (expectedActivityId != null && req.activityId() != expectedActivityId) {
                throw new Problem(409, "PAYMENT_ACTIVITY_MISMATCH");
            }
            db.queryForList("SELECT id FROM ux_activity WHERE id=? FOR UPDATE", req.activityId());
            db.queryForList("SELECT id FROM ux_payment WHERE id=? FOR UPDATE", payment);
            var p = get(user, payment);
            String paymentRequestId = (String) p.get("request_id");
            if (expectedRequestId != null && !Objects.equals(paymentRequestId, expectedRequestId)) {
                throw new Problem(409, "PAYMENT_REQUEST_MISMATCH");
            }
            if (amount != ((Number) p.get("amount_cents")).intValue()) {
                throw new Problem(400, "PAYMENT_AMOUNT_MISMATCH");
            }
            var before = trading.order(user, paymentRequestId);
            if (expectedActivityId != null && !Objects.equals(before.get("activity_id"), expectedActivityId)) {
                throw new Problem(409, "PAYMENT_ACTIVITY_MISMATCH");
            }
            if (!Objects.equals(before.get("user_id"), user)) {
                throw new Problem(409, "PAYMENT_OWNER_MISMATCH");
            }
            var receipts = db.queryForList("SELECT * FROM ux_payment_receipt WHERE channel_id=?", channelId);
            if (!receipts.isEmpty()) {
                if (!payment.equals(receipts.get(0).get("payment_id"))) {
                    throw new Problem(409, "PAYMENT_RECEIPT_CONFLICT");
                }
                return receipts.get(0);
            }
            int orderPrice = ((Number) before.get("price_cents")).intValue();
            if (amount != orderPrice || ((Number) p.get("amount_cents")).intValue() != orderPrice) {
                throw new Problem(409, "PAYMENT_AMOUNT_MISMATCH");
            }
            boolean open = "OPEN".equals(p.get("state")) && "PENDING_CONFIRM".equals(before.get("state"));
            var after = open ? trading.paymentConfirm(user, paymentRequestId) : before;
            boolean accepted = open && "CONFIRMED".equals(after.get("state"));
            String outcome = accepted ? "APPLIED" : "REFUND_PENDING";
            db.update(
                "INSERT INTO ux_payment_receipt(channel_id,payment_id,amount_cents,outcome,created_at) VALUES(?,?,?,?,CURRENT_TIMESTAMP(3))",
                channelId, payment, amount, outcome
            );
            if (accepted) {
                db.update("UPDATE ux_payment SET state='PAID' WHERE id=?", payment);
            } else {
                db.update(
                    "INSERT INTO ux_refund(channel_id,payment_id,amount_cents,next_at) VALUES(?,?,?,CURRENT_TIMESTAMP(3))",
                    channelId, payment, amount
                );
                if (!"PAID".equals(p.get("state"))) {
                    db.update("UPDATE ux_payment SET state='REFUND_PENDING' WHERE id=?", payment);
                }
            }
            return db.queryForMap("SELECT * FROM ux_payment_receipt WHERE channel_id=?", channelId);
        });
    }

    // Separate transactions model provider success followed by a possible local crash.
    private void verifyRefundBinding(String channel, String expectedPaymentId, int amount) {
        var receipt = db.queryForMap("SELECT * FROM ux_payment_receipt WHERE channel_id=?", channel);
        String paymentId = receipt.get("payment_id").toString();
        String outcome = receipt.get("outcome").toString();
        if (expectedPaymentId != null && !Objects.equals(paymentId, expectedPaymentId)) {
            throw new Problem(409, "REFUND_PAYMENT_MISMATCH");
        }
        if (!Objects.equals(receipt.get("amount_cents"), amount)) {
            throw new Problem(409, "REFUND_AMOUNT_MISMATCH");
        }
        var payment = db.queryForMap("SELECT user_id,amount_cents,request_id FROM ux_payment WHERE id=?", paymentId);
        String requestId = payment.get("request_id").toString();
        var order = db.queryForMap("SELECT user_id,price_cents FROM ux_order WHERE request_id=?", requestId);
        var request = db.queryForMap("SELECT user_id FROM ux_request WHERE id=?", requestId);
        if (!Objects.equals(payment.get("user_id"), order.get("user_id"))
            || !Objects.equals(request.get("user_id"), order.get("user_id"))) {
            throw new Problem(409, "REFUND_OWNER_MISMATCH");
        }
        if (!Objects.equals(payment.get("amount_cents"), amount) || !Objects.equals(order.get("price_cents"), amount)) {
            throw new Problem(409, "REFUND_AMOUNT_MISMATCH");
        }
        var existing = db.queryForList("SELECT amount_cents FROM ux_sandbox_refund WHERE channel_id=?", channel);
        if (existing.isEmpty()) {
            if (!"REFUND_PENDING".equals(outcome)) {
                throw new Problem(409, "REFUND_NOT_ELIGIBLE");
            }
        } else if (existing.size() != 1 || !Objects.equals(existing.get(0).get("amount_cents"), amount)) {
            throw new Problem(409, "REFUND_AMOUNT_MISMATCH");
        } else if (!"REFUND_PENDING".equals(outcome) && !"REFUNDED".equals(outcome)) {
            throw new Problem(409, "REFUND_NOT_ELIGIBLE");
        }
    }

    void providerRefund(String channel, int amount) {
        tx.run(() -> {
            var receipt = db.queryForMap("SELECT * FROM ux_payment_receipt WHERE channel_id=? FOR UPDATE", channel);
            String paymentId = receipt.get("payment_id").toString();
            String outcome = receipt.get("outcome").toString();
            if (!Objects.equals(receipt.get("amount_cents"), amount)) {
                throw new Problem(409, "REFUND_AMOUNT_MISMATCH");
            }
            var payment = db.queryForMap("SELECT user_id,amount_cents,request_id FROM ux_payment WHERE id=?", paymentId);
            String requestId = payment.get("request_id").toString();
            var order = db.queryForMap("SELECT user_id,price_cents FROM ux_order WHERE request_id=?", requestId);
            var request = db.queryForMap("SELECT user_id FROM ux_request WHERE id=?", requestId);
            if (!Objects.equals(payment.get("user_id"), order.get("user_id"))
                || !Objects.equals(request.get("user_id"), order.get("user_id"))) {
                throw new Problem(409, "REFUND_OWNER_MISMATCH");
            }
            if (!Objects.equals(payment.get("amount_cents"), amount) || !Objects.equals(order.get("price_cents"), amount)) {
                throw new Problem(409, "REFUND_AMOUNT_MISMATCH");
            }
            var existing = db.queryForList("SELECT amount_cents FROM ux_sandbox_refund WHERE channel_id=?", channel);
            if (existing.isEmpty()) {
                if (!"REFUND_PENDING".equals(outcome)) {
                    throw new Problem(409, "REFUND_NOT_ELIGIBLE");
                }
                db.update(
                    "INSERT INTO ux_sandbox_refund(channel_id,amount_cents,created_at) VALUES(?,?,CURRENT_TIMESTAMP(3))",
                    channel, amount
                );
            } else {
                if (existing.size() != 1 || !Objects.equals(existing.get(0).get("amount_cents"), amount)) {
                    throw new Problem(409, "REFUND_AMOUNT_MISMATCH");
                }
                if (!"REFUND_PENDING".equals(outcome) && !"REFUNDED".equals(outcome)) {
                    throw new Problem(409, "REFUND_NOT_ELIGIBLE");
                }
            }
            return null;
        });
    }

    public void refunds() {
        var rows = db.queryForList(
            "SELECT * FROM ux_refund WHERE done_at IS NULL AND next_at<=CURRENT_TIMESTAMP(3) ORDER BY next_at LIMIT 100"
        );
        for (var row : rows) {
            String channel = (String) row.get("channel_id");
            String paymentId = (String) row.get("payment_id");
            int amount = ((Number) row.get("amount_cents")).intValue();
            try {
                verifyRefundBinding(channel, paymentId, amount);
                providerRefund(channel, amount);
                tx.run(() -> {
                    db.queryForList("SELECT id FROM ux_payment WHERE id=? FOR UPDATE", paymentId);
                    int updated = db.update(
                        "UPDATE ux_refund SET done_at=CURRENT_TIMESTAMP(3) WHERE channel_id=? AND payment_id=? AND amount_cents=? AND done_at IS NULL",
                        channel, paymentId, amount
                    );
                    if (updated != 1) {
                        throw new Problem(409, "REFUND_TASK_CONFLICT");
                    }
                    int receiptUpdated = db.update(
                        "UPDATE ux_payment_receipt SET outcome='REFUNDED' "
                            + "WHERE channel_id=? AND payment_id=? AND amount_cents=? AND outcome IN ('REFUND_PENDING','REFUNDED')",
                        channel, paymentId, amount
                    );
                    if (receiptUpdated != 1) {
                        throw new Problem(409, "REFUND_RECEIPT_CONFLICT");
                    }
                    if (db.queryForObject(
                        "SELECT COUNT(*) FROM ux_refund WHERE payment_id=? AND done_at IS NULL",
                        Integer.class,
                        paymentId
                    ) == 0) {
                        db.update(
                            "UPDATE ux_payment SET state='REFUNDED' WHERE id=? AND state='REFUND_PENDING'",
                            paymentId
                        );
                    }
                    return null;
                });
            } catch (RuntimeException failure) {
                int attempts = ((Number) row.get("attempts")).intValue();
                long delaySeconds = Math.min(60, 1L << Math.min(attempts, 6));
                db.update(
                    "UPDATE ux_refund SET attempts=attempts+1,next_at=? WHERE channel_id=? AND done_at IS NULL",
                    Timestamp.from(trading.now().plusSeconds(delaySeconds)),
                    channel
                );
            }
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void scheduled() {
        if (jobs && !core32) {
            refunds();
        }
    }
}
