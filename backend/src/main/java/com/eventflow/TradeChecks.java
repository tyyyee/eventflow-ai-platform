package com.eventflow;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Shared rules. Caller holds the same authority lock as trading; only missing durable work is recreated. */
public final class TradeChecks {
    private TradeChecks() {}

    public static void inspect(
        JdbcTemplate db,
        JdbcTemplate provider,
        boolean core,
        long user,
        Map<String, Object> request,
        TradeReconciliation.Reporter report,
        Runnable expire,
        Runnable close
    ) {
        var c = new Check(db, provider, core, user, request, report);
        var orders = c.rows("order", "request_id=?", c.id);
        String state = request.get("state").toString();
        if ((state.equals("SUCCEEDED") && orders.size() != 1) || (!state.equals("SUCCEEDED") && !orders.isEmpty())) {
            report.issue("REQUEST_ORDER_MISMATCH", "request=" + state + ", orders=" + orders.size(), true, () -> {});
            report.verifiedScope("STRUCTURE");
            return;
        }
        report.verifiedScope("STRUCTURE");
        if (state.equals("ACCEPTED")) {
            report.verifiedScope("ACCEPTED");
            if (!instant(request, "deadline").isAfter(c.now)) {
                report.issue("ACCEPTED_OVERDUE", "Accepted request exceeded processing deadline", false, expire);
            } else if (c.old()) {
                var events = c.rows("outbox", "request_id=?", c.id);
                if (events.isEmpty()) {
                    report.issue(
                        "OUTBOX_MISSING",
                        "Accepted request has no durable send task",
                        false,
                        () -> {
                            if (core) {
                                db.update(
                                    "INSERT INTO cx_outbox(id,user_id,request_id,activity_id,created_at,next_at) VALUES(?,?,?,?,CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3))",
                                    UUID.randomUUID().toString(), user, c.id, request.get("activity_id")
                                );
                            } else {
                                db.update(
                                    "INSERT INTO ux_outbox(id,request_id,activity_id,created_at,next_at) VALUES(?,?,?,CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3))",
                                    UUID.randomUUID().toString(), c.id, request.get("activity_id")
                                );
                            }
                        }
                    );
                } else {
                    var event = events.get(0);
                    if (event.get("sent_at") != null && !instant(event, "sent_at").isAfter(c.now.minusSeconds(30))) {
                        report.issue(
                            "OUTBOX_NO_RESULT",
                            "Sent request still has no terminal result",
                            false,
                            () -> c.update(
                                "outbox",
                                "sent_at=NULL,owner=NULL,lease_until=NULL,next_at=CURRENT_TIMESTAMP(3)",
                                "id=? AND sent_at IS NOT NULL AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP(3))",
                                event.get("id")
                            )
                        );
                    } else if (event.get("sent_at") == null) {
                        report.issue("OUTBOX_PENDING", "Accepted request is awaiting existing relay/backoff", true, () -> {});
                    }
                }
            }
            return;
        }
        if (!orders.isEmpty()) {
            report.verifiedScope("ACCEPTED");
            var order = orders.get(0);
            String os = order.get("state").toString();
            // Always verify payment & receipt evidence BEFORE any close task repair or automatic order closure.
            PaymentCheck payCheck = c.payments(order);
            if (payCheck.complete()) {
                report.verifiedScope("PAYMENT");
            }
            if (os.equals("PENDING_CONFIRM")) {
                if (!payCheck.complete() || payCheck.blocksAutoClose()) {
                    return;
                }
                String table = core ? "close" : "close_task";
                var tasks = c.rows(table, "request_id=?", c.id);
                if (tasks.isEmpty()) {
                    report.issue(
                        "CLOSE_TASK_MISSING",
                        "Pending order has no durable close task",
                        false,
                        () -> {
                            if (core) {
                                db.update(
                                    "INSERT INTO cx_close(user_id,request_id,due_at) VALUES(?,?,?)",
                                    user, c.id, order.get("confirm_until")
                                );
                            } else {
                                db.update(
                                    "INSERT INTO ux_close_task(user_id,request_id,due_at,next_enqueue_at) VALUES(?,?,?,CURRENT_TIMESTAMP(3))",
                                    user, c.id, order.get("confirm_until")
                                );
                            }
                        }
                    );
                } else if (tasks.get(0).get("done_at") != null) {
                    report.issue(
                        "CLOSE_MARKED_DONE",
                        "Pending order has a prematurely completed close task",
                        false,
                        () -> c.update(table, "done_at=NULL,message_sent_at=NULL,next_enqueue_at=CURRENT_TIMESTAMP(3)", "request_id=?", c.id)
                    );
                }
                report.verifiedScope("CLOSE_TASK");
                if (!instant(order, "confirm_until").isAfter(c.now)) {
                    report.issue("ORDER_OVERDUE", "Unpaid order exceeded payment deadline", false, close);
                } else {
                    c.action("CONFIRM");
                    report.verifiedScope("INVENTORY_ACTION");
                }
            } else if (List.of("CANCELLED", "EXPIRED").contains(os)) {
                report.verifiedScope("CLOSE_TASK");
                c.action("RESTORE");
                report.verifiedScope("INVENTORY_ACTION");
            } else if (os.equals("CONFIRMED")) {
                report.verifiedScope("CLOSE_TASK");
                c.action("CONFIRM");
                report.verifiedScope("INVENTORY_ACTION");
            } else {
                report.issue("UNKNOWN_ORDER_STATE", "Unrecognized order state", true, () -> {});
            }
        } else if (List.of("REJECTED", "EXPIRED").contains(state)) {
            report.verifiedScope("ACCEPTED");
            c.action(!core && "ALREADY_PURCHASED".equals(request.get("reason")) ? "RELEASE_KEEP" : "RELEASE");
            report.verifiedScope("INVENTORY_ACTION");
        } else {
            report.issue("UNKNOWN_REQUEST_STATE", "Unrecognized request state", true, () -> {});
        }
    }

    private static Instant instant(Map<String, Object> row, String key) {
        return ((Timestamp) row.get(key)).toInstant();
    }

    private record PaymentCheck(boolean blocksAutoClose, boolean complete) {}

    private static final class Check {
        final JdbcTemplate db;
        final JdbcTemplate provider;
        final boolean core;
        final long user;
        final String id;
        final Map<String, Object> request;
        final TradeReconciliation.Reporter report;
        final Instant now;

        Check(
            JdbcTemplate db,
            JdbcTemplate provider,
            boolean core,
            long user,
            Map<String, Object> request,
            TradeReconciliation.Reporter report
        ) {
            this.db = db;
            this.provider = provider;
            this.core = core;
            this.user = user;
            this.request = request;
            this.id = request.get("id").toString();
            this.report = report;
            this.now = db.queryForObject("SELECT CURRENT_TIMESTAMP(3)", Timestamp.class).toInstant();
        }

        String table(String name) {
            return (core ? "cx_" : "ux_") + name;
        }

        Object[] args(Object... values) {
            if (!core) {
                return values;
            }
            var result = new Object[values.length + 1];
            result[0] = user;
            System.arraycopy(values, 0, result, 1, values.length);
            return result;
        }

        List<Map<String, Object>> rows(String name, String where, Object... values) {
            return db.queryForList("SELECT * FROM " + table(name) + " WHERE " + (core ? "user_id=? AND " : "") + where + " LIMIT 102", args(values));
        }

        void update(String name, String set, String where, Object... values) {
            db.update("UPDATE " + table(name) + " SET " + set + " WHERE " + (core ? "user_id=? AND " : "") + where, args(values));
        }

        boolean old() {
            return !instant(request, "created_at").isAfter(now.minusSeconds(30));
        }

        void action(String kind) {
            String name = core ? "action" : "reservation_action";
            String field = core ? "kind" : "action";
            String done = core ? "done_at" : "applied_at";
            var tasks = rows(name, "request_id=? AND " + field + "=?", id, kind);
            if (tasks.isEmpty()) {
                report.issue(
                    "ACTION_MISSING_" + kind,
                    "Terminal business state lacks " + kind + " task",
                    false,
                    () -> {
                        if (core) {
                            db.update(
                                "INSERT IGNORE INTO cx_action(id,user_id,request_id,kind,next_at) VALUES(?,?,?,?,CURRENT_TIMESTAMP(3))",
                                UUID.randomUUID().toString(), user, id, kind
                            );
                        } else {
                            db.update(
                                "INSERT IGNORE INTO ux_reservation_action(id,request_id,action,next_at,created_at) VALUES(?,?,?,?,?)",
                                UUID.randomUUID().toString(), id, kind, Timestamp.from(now), Timestamp.from(now)
                            );
                        }
                    }
                );
            } else if (tasks.get(0).get(done) == null && old()) {
                report.issue("ACTION_PENDING_" + kind, "Existing inventory task not yet acknowledged; worker/backoff retained", true, () -> {});
            }
        }

        PaymentCheck payments(Map<String, Object> order) {
            boolean blocksAutoClose = false;
            boolean complete = true;
            Object orderPrice = order.get("price_cents");
            String orderState = order.get("state").toString();
            for (var payment : rows("payment", "request_id=?", id)) {
                String paymentId = payment.get("id").toString();
                String paymentState = payment.get("state").toString();
                Object paymentAmount = payment.get("amount_cents");
                Object paymentUser = payment.get("user_id");
                Object orderUser = order.get("user_id");
                boolean ownerMatches = Objects.equals(paymentUser, user) && Objects.equals(orderUser, user);
                boolean paymentAmountMatchesOrder = Objects.equals(paymentAmount, orderPrice);
                if (!ownerMatches) {
                    report.issue(
                        "PAYMENT_USER_MISMATCH",
                        "request=" + user + ", order=" + orderUser + ", payment=" + paymentUser,
                        true,
                        () -> {}
                    );
                    blocksAutoClose = true;
                }
                if (!paymentAmountMatchesOrder) {
                    report.issue(
                        "PAYMENT_AMOUNT_MISMATCH",
                        "order=" + orderPrice + ", payment=" + paymentAmount,
                        true,
                        () -> {}
                    );
                    blocksAutoClose = true;
                }
                if (orderState.equals("PENDING_CONFIRM") && !paymentState.equals("OPEN")) {
                    blocksAutoClose = true;
                }
                String receiptTable = core ? "receipt" : "payment_receipt";
                var receipts = rows(receiptTable, "payment_id=?", paymentId);
                if (receipts.size() > 100) {
                    report.issue("RECEIPT_BATCH_REQUIRED", "More than 100 receipts require manual paged review", true, () -> {});
                    blocksAutoClose = true;
                    complete = false;
                    continue;
                }
                if (orderState.equals("PENDING_CONFIRM") && !receipts.isEmpty()) {
                    blocksAutoClose = true;
                }
                if (core && ownerMatches && paymentAmountMatchesOrder) {
                    for (var claim : provider.queryForList(
                        "SELECT * FROM ux_core_channel_claim WHERE user_id=? AND payment_id=? LIMIT 101",
                        user,
                        paymentId
                    )) {
                        if (receipts.stream().noneMatch(r -> r.get("channel_id").equals(claim.get("channel_id")))) {
                            if (!Objects.equals(claim.get("amount_cents"), paymentAmount)
                                || !Objects.equals(claim.get("amount_cents"), orderPrice)) {
                                report.issue("CHANNEL_AMOUNT_MISMATCH", "Provider claim has unexpected amount", true, () -> {});
                            } else {
                                report.issue(
                                    "CHANNEL_RECEIPT_MISSING_" + claim.get("channel_id"),
                                    "Durable provider claim lacks local receipt; replay existing callback",
                                    false,
                                    () -> provider.update(
                                        "UPDATE ux_core_channel_claim SET processed_at=NULL WHERE channel_id=? AND user_id=? AND payment_id=?",
                                        claim.get("channel_id"), user, paymentId
                                    )
                                );
                            }
                        }
                    }
                }
                int appliedCount = 0;
                for (var receipt : receipts) {
                    String channel = receipt.get("channel_id").toString();
                    String outcome = receipt.get("outcome").toString();
                    Object receiptAmount = receipt.get("amount_cents");
                    boolean amountMatches = ownerMatches
                        && paymentAmountMatchesOrder
                        && Objects.equals(receiptAmount, paymentAmount)
                        && Objects.equals(receiptAmount, orderPrice);
                    if (!Objects.equals(receiptAmount, paymentAmount) || !Objects.equals(receiptAmount, orderPrice)) {
                        report.issue(
                            "RECEIPT_AMOUNT_MISMATCH",
                            "order=" + orderPrice + ", payment=" + paymentAmount + ", receipt=" + receiptAmount,
                            true,
                            () -> {}
                        );
                        blocksAutoClose = true;
                        complete = false;
                        continue;
                    }
                    if (outcome.equals("APPLIED")) {
                        appliedCount++;
                        if (!orderState.equals("CONFIRMED") || !paymentState.equals("PAID")) {
                            report.issue("APPLIED_PAYMENT_MISMATCH", "Applied receipt disagrees with paid order/payment", true, () -> {});
                            blocksAutoClose = true;
                        }
                        var conflictingRefunds = rows("refund", "channel_id=?", channel);
                        if (!conflictingRefunds.isEmpty()) {
                            report.issue("REFUND_TASK_MISMATCH", "Applied receipt has conflicting refund task", true, () -> {});
                            blocksAutoClose = true;
                        }
                        String ledger = core ? "ux_core_provider_refund" : "ux_sandbox_refund";
                        var conflictingEvidence = provider.queryForList("SELECT amount_cents FROM " + ledger + " WHERE channel_id=?", channel);
                        if (!conflictingEvidence.isEmpty()) {
                            report.issue("REFUND_PROVIDER_MISMATCH", "Applied receipt has conflicting provider refund evidence", true, () -> {});
                            blocksAutoClose = true;
                        }
                    } else if (outcome.equals("REFUND_PENDING")) {
                        var refunds = rows("refund", "channel_id=?", channel);
                        if (refunds.isEmpty()) {
                            if (!amountMatches) {
                                complete = false;
                                continue;
                            }
                            report.issue(
                                "REFUND_MISSING_" + channel,
                                "Refund-required receipt lacks durable refund task",
                                false,
                                () -> {
                                    if (core) {
                                        db.update(
                                            "INSERT INTO cx_refund(channel_id,user_id,payment_id,amount_cents,next_at) VALUES(?,?,?,?,CURRENT_TIMESTAMP(3))",
                                            channel, user, paymentId, receiptAmount
                                        );
                                    } else {
                                        db.update(
                                            "INSERT INTO ux_refund(channel_id,payment_id,amount_cents,next_at) VALUES(?,?,?,CURRENT_TIMESTAMP(3))",
                                            channel, paymentId, receiptAmount
                                        );
                                    }
                                }
                            );
                        } else {
                            var refund = refunds.get(0);
                            String ledger = core ? "ux_core_provider_refund" : "ux_sandbox_refund";
                            var evidence = provider.queryForList("SELECT amount_cents FROM " + ledger + " WHERE channel_id=?", channel);
                            boolean refundMatches = ownerMatches
                                && Objects.equals(refund.get("payment_id"), paymentId)
                                && Objects.equals(refund.get("channel_id"), channel)
                                && Objects.equals(refund.get("amount_cents"), receiptAmount)
                                && Objects.equals(refund.get("amount_cents"), orderPrice);
                            boolean evidenceMismatch = !evidence.isEmpty()
                                && (evidence.size() != 1
                                    || !Objects.equals(evidence.get(0).get("amount_cents"), receiptAmount)
                                    || !Objects.equals(evidence.get(0).get("amount_cents"), orderPrice));
                            if (!refundMatches || evidenceMismatch) {
                                report.issue(
                                    "REFUND_TASK_MISMATCH",
                                    ownerMatches
                                        ? "Refund task or provider ledger disagrees with receipt/order"
                                        : "Refund task blocked by payment ownership mismatch",
                                    true,
                                    () -> {}
                                );
                                blocksAutoClose = true;
                            } else if (refund.get("done_at") != null) {
                                report.issue("REFUND_STATE_MISMATCH", "Completed refund has pending receipt", true, () -> {});
                                blocksAutoClose = true;
                            } else {
                                report.issue("REFUND_PENDING_" + channel, "Refund awaiting existing idempotent worker", true, () -> {});
                            }
                        }
                    } else if (outcome.equals("REFUNDED")) {
                        String ledger = core ? "ux_core_provider_refund" : "ux_sandbox_refund";
                        var evidence = provider.queryForList("SELECT amount_cents FROM " + ledger + " WHERE channel_id=?", channel);
                        if (evidence.size() != 1
                            || !Objects.equals(evidence.get(0).get("amount_cents"), receiptAmount)
                            || !Objects.equals(evidence.get(0).get("amount_cents"), orderPrice)) {
                            report.issue("REFUND_PROVIDER_MISMATCH", "Refunded receipt lacks matching simulated provider evidence", true, () -> {});
                            blocksAutoClose = true;
                        }
                        var refunds = rows("refund", "channel_id=?", channel);
                        if (!refunds.isEmpty()) {
                            var refund = refunds.get(0);
                            if (!Objects.equals(refund.get("payment_id"), paymentId)
                                || !Objects.equals(refund.get("amount_cents"), receiptAmount)
                                || refund.get("done_at") == null) {
                                report.issue("REFUND_TASK_MISMATCH", "Refunded receipt disagrees with refund task", true, () -> {});
                                blocksAutoClose = true;
                            }
                        }
                    } else {
                        report.issue("UNKNOWN_RECEIPT_OUTCOME", "Unrecognized receipt outcome", true, () -> {});
                        blocksAutoClose = true;
                    }
                }
                if (appliedCount > 1) {
                    report.issue("MULTIPLE_APPLIED_RECEIPTS", "Payment has " + appliedCount + " applied receipts; manual review required", true, () -> {});
                    blocksAutoClose = true;
                }
                if (paymentState.equals("PAID") && appliedCount == 0) {
                    report.issue("PAID_WITHOUT_RECEIPT", "Paid payment has no applied receipt; do not invent payment evidence", true, () -> {});
                    blocksAutoClose = true;
                }
            }
            return new PaymentCheck(blocksAutoClose, complete);
        }
    }
}
