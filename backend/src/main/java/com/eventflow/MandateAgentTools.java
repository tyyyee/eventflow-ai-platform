package com.eventflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Shared business tool layer for both the in-site Ticket Assistant and the official MCP Server.
 * Exposes ONLY the 4 controlled mandate tools (preview, draft, cancel-entry, status query).
 * Never exposes confirm, revoke-write, sandbox receipt, charge, refund, SQL, or admin actions.
 */
@Service
@ConditionalOnProperty(name = "upgrade.core32.enabled", havingValue = "false", matchIfMissing = true)
public class MandateAgentTools {
    public static final Set<String> NAMES = Set.of(
        "preview_checkout",
        "create_purchase_mandate",
        "cancel_purchase_mandate",
        "query_payment_refund"
    );

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int MAX_BUDGET_CENTS = 10_000_000;

    private final JdbcTemplate db;
    private final TradeMandates mandates;
    private final Reservations reservations;
    private final AgentIsolationGuard isolation;
    private final ObjectMapper json;

    @Autowired
    public MandateAgentTools(
        JdbcTemplate db,
        TradeMandates mandates,
        @Autowired(required = false) Reservations reservations,
        AgentIsolationGuard isolation,
        ObjectMapper json
    ) {
        this.db = db;
        this.mandates = mandates;
        this.reservations = reservations;
        this.isolation = isolation;
        this.json = json;
    }

    public boolean enabled() {
        return mandates != null && mandates.isAcceptingNew();
    }

    public JsonNode previewCheckout(long user, String clientId, JsonNode args) {
        return isolation.execute(AgentIsolationGuard.Lane.TOOL_QUERY, clientId, user, () -> {
            requireFields(args, Set.of("activityId", "maxAmountCents", "expiresAt"));
            long activityId = parseActivityId(args);
            int maxAmountCents = parseMaxAmountCents(args);
            Instant expiresAt = parseExpiresAt(args);

            var rows = db.queryForList(
                """
                    SELECT a.id,a.available,a.price_cents,a.starts_at,a.ends_at,
                           o.title AS offer_title,s.name AS shop_name
                    FROM ux_activity a
                    LEFT JOIN ux_offer o ON o.activity_id=a.id
                    LEFT JOIN ux_shop s ON s.id=o.shop_id
                    WHERE a.id=?
                    """,
                activityId
            );
            if (rows.isEmpty()) {
                throw new Problem(404, "ACTIVITY_NOT_FOUND");
            }
            var row = rows.get(0);
            Instant now = db.queryForObject("SELECT CURRENT_TIMESTAMP(3)", Timestamp.class).toInstant();
            Instant saleStartsAt = ((Timestamp) row.get("starts_at")).toInstant();
            Instant saleEndsAt = ((Timestamp) row.get("ends_at")).toInstant();
            int priceCents = ((Number) row.get("price_cents")).intValue();
            int dbAvailable = ((Number) row.get("available")).intValue();
            int effectiveAvailable = dbAvailable;
            if (reservations != null) {
                int redisRem = reservations.remaining(activityId);
                if (redisRem >= 0) {
                    effectiveAvailable = redisRem;
                }
            }
            boolean inSale = !now.isBefore(saleStartsAt) && now.isBefore(saleEndsAt);
            boolean soldOut = effectiveAvailable <= 0;
            boolean validExpiry = expiresAt.isAfter(now) && !expiresAt.isAfter(saleEndsAt);
            boolean withinBudget = priceCents <= maxAmountCents;
            boolean waitlistEligible = inSale && soldOut && validExpiry;
            String reason;
            if (!expiresAt.isAfter(now)) {
                reason = "MANDATE_EXPIRED_TIME";
            } else if (!inSale) {
                reason = "ACTIVITY_CLOSED";
            } else if (expiresAt.isAfter(saleEndsAt)) {
                reason = "EXPIRES_AFTER_SALE_END";
            } else if (!soldOut) {
                reason = "STILL_AVAILABLE";
            } else if (!withinBudget) {
                reason = "OVER_BUDGET";
            } else {
                reason = "OK";
            }
            String title = buildTitle(row.get("shop_name"), row.get("offer_title"), activityId);
            var out = new LinkedHashMap<String, Object>();
            out.put("tool", "preview_checkout");
            out.put("activityId", activityId);
            out.put("title", title);
            out.put("priceCents", priceCents);
            out.put("available", effectiveAvailable);
            out.put("quantity", 1);
            out.put("currency", "CNY");
            out.put("maxAmountCents", maxAmountCents);
            out.put("saleStartsAt", saleStartsAt.toString());
            out.put("saleEndsAt", saleEndsAt.toString());
            out.put("expiresAtUtc", expiresAt.toString());
            out.put("expiresAtShanghai", expiresAt.atZone(SHANGHAI).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
            out.put("withinBudget", withinBudget);
            out.put("waitlistEligible", waitlistEligible);
            out.put("reason", reason);
            out.put("checkedAt", now.toString());
            out.put("note", "仅只读预览，未锁票，不承诺保价。");
            return json.valueToTree(out);
        });
    }

    public JsonNode createPurchaseMandate(long user, String clientId, String trustedIdempotencyKey, JsonNode args) {
        return isolation.execute(AgentIsolationGuard.Lane.TOOL_DRAFT, clientId, user, () -> {
            if (trustedIdempotencyKey == null || !trustedIdempotencyKey.matches("[A-Za-z0-9_.:-]{8,128}")) {
                throw new Problem(400, "IDEMPOTENCY_KEY_REQUIRED");
            }
            requireFields(args, Set.of("activityId", "maxAmountCents", "expiresAt"));
            long activityId = parseActivityId(args);
            int maxAmountCents = parseMaxAmountCents(args);
            Instant expiresAt = parseExpiresAt(args);

            String createKey = deriveCreateKey(clientId, user, trustedIdempotencyKey);
            TradeMandates.MandateView view = mandates.createDraft(user, createKey, activityId, maxAmountCents, expiresAt);

            var out = new LinkedHashMap<String, Object>();
            out.put("tool", "create_purchase_mandate");
            out.put("authorizationId", view.id());
            out.put("state", view.state());
            out.put("version", view.version());
            out.put("activityId", view.activityId());
            out.put("activityTitle", view.activityTitle());
            out.put("quantity", view.quantity());
            out.put("currency", view.currency());
            out.put("maxAmountCents", view.maxAmountCents());
            out.put("expiresAtUtc", view.expiresAt().toString());
            out.put("expiresAtShanghai", view.expiresAt().atZone(SHANGHAI).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
            out.put("requiresUserConfirmation", "PENDING_CONFIRM".equals(view.state()));
            out.put("confirmUrl", "/#/mandates/" + view.id());
            out.put("apiPath", "/v2/account/purchase-mandates/" + view.id());
            out.put("notice", "PENDING_CONFIRM".equals(view.state())
                ? "已生成待确认委托草稿，尚未入队或扣款。请本人打开站内确认页核对后确认。"
                : "已返回原授权当前状态：" + view.state() + "。");
            return json.valueToTree(out);
        });
    }

    public JsonNode cancelPurchaseMandate(long user, String clientId, JsonNode args) {
        return isolation.execute(AgentIsolationGuard.Lane.TOOL_QUERY, clientId, user, () -> {
            requireFields(args, Set.of("authorizationId"));
            String authId = parseUuid(args, "authorizationId");
            // Read-only ownership verification: NEVER mutates authorization state.
            TradeMandates.MandateView view = mandates.get(user, authId);

            var out = new LinkedHashMap<String, Object>();
            out.put("tool", "cancel_purchase_mandate");
            out.put("status", "USER_CONFIRMATION_REQUIRED");
            out.put("authorizationId", view.id());
            out.put("activityId", view.activityId());
            out.put("activityTitle", view.activityTitle());
            out.put("currentState", view.state());
            out.put("version", view.version());
            out.put("cancelRequested", view.cancelRequested());
            out.put("revokeUrl", "/#/mandates/" + view.id() + "?action=revoke");
            out.put("apiPath", "/v2/account/purchase-mandates/" + view.id() + "/revoke");
            out.put("notice", "撤销委托需要本人在站内确认页操作，当前尚未撤销。");
            return json.valueToTree(out);
        });
    }

    public JsonNode queryPaymentRefund(long user, String clientId, JsonNode args) {
        return isolation.execute(AgentIsolationGuard.Lane.TOOL_QUERY, clientId, user, () -> {
            requireFields(args, Set.of("authorizationId"));
            String authId = parseUuid(args, "authorizationId");
            TradeMandates.MandateView view = mandates.get(user, authId);

            String nextAction = switch (view.state()) {
                case "PENDING_CONFIRM" -> "CONFIRM_OR_REVOKE_IN_UI";
                case "ACTIVE" -> "WAIT_FOR_INVENTORY_OR_REVOKE_IN_UI";
                case "EXECUTING" -> view.cancelRequested() ? "WAIT_REVOKE_VERIFICATION" : "WAIT_EXECUTION_RESULT";
                case "REVIEW" -> "WAIT_MANUAL_REVIEW";
                default -> "DONE";
            };

            var out = new LinkedHashMap<String, Object>();
            out.put("tool", "query_payment_refund");
            out.put("authorizationId", view.id());
            out.put("activityId", view.activityId());
            out.put("activityTitle", view.activityTitle());
            out.put("authorizationState", view.state());
            out.put("reason", view.reason());
            out.put("cancelRequested", view.cancelRequested());
            out.put("waitlistState", view.waitlistState());
            out.put("requestState", view.requestState());
            out.put("orderId", view.orderId());
            out.put("orderState", view.orderState());
            out.put("amountCents", view.amountCents());
            out.put("paymentId", view.paymentId());
            out.put("paymentState", view.paymentState());
            out.put("refundState", view.refundState());
            out.put("updatedAt", view.updatedAt() == null ? null : view.updatedAt().toString());
            out.put("expiresAt", view.expiresAt() == null ? null : view.expiresAt().toString());
            out.put("nextAction", nextAction);
            out.put("detailUrl", "/#/mandates/" + view.id());
            out.put("notice", view.notice() != null ? view.notice() : switch (view.state()) {
                case "PENDING_CONFIRM" -> "草稿待本人确认，尚未入队。";
                case "ACTIVE" -> "已在候补队列中等待余票。";
                case "CONSUMED" -> "已完成模拟支付并出票。";
                case "REFUNDED" -> "模拟退款已完成，未重复购票。";
                case "REVOKED" -> "授权已撤销。";
                case "EXPIRED" -> "授权已过期。";
                case "CONFLICT" -> "已存在同场订单，本次委托已结束。";
                case "CLOSED" -> "订单已关闭，未扣款。";
                default -> "正在核实交易状态。";
            });
            return json.valueToTree(out);
        });
    }

    static String deriveCreateKey(String clientId, long userId, String trustedIdempotencyKey) {
        String raw = "v1|client=" + (clientId == null ? "web" : clientId) + "|user=" + userId + "|key=" + trustedIdempotencyKey;
        try {
            String hex = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8))
            );
            return "mnd_" + hex.substring(0, 40);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void requireFields(JsonNode args, Set<String> allowed) {
        if (args == null || !args.isObject() || args.size() > allowed.size()) {
            throw new Problem(400, "INVALID_TOOL_ARGUMENTS");
        }
        var names = args.fieldNames();
        while (names.hasNext()) {
            String field = names.next();
            if (!allowed.contains(field)) {
                throw new Problem(400, "INVALID_TOOL_ARGUMENTS");
            }
        }
    }

    private static long parseActivityId(JsonNode args) {
        JsonNode node = args.get("activityId");
        if (node == null || node.isNull()) {
            throw new Problem(400, "INVALID_TOOL_ARGUMENTS");
        }
        long id;
        if (node.isIntegralNumber() && node.canConvertToLong()) {
            id = node.asLong();
        } else if (node.isTextual() && node.asText().matches("[0-9]{1,18}")) {
            id = Long.parseLong(node.asText());
        } else {
            throw new Problem(400, "INVALID_TOOL_ARGUMENTS");
        }
        if (id <= 0) {
            throw new Problem(400, "INVALID_TOOL_ARGUMENTS");
        }
        return id;
    }

    private static int parseMaxAmountCents(JsonNode args) {
        JsonNode node = args.get("maxAmountCents");
        if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new Problem(400, "INVALID_TOOL_ARGUMENTS");
        }
        int cents = node.asInt();
        if (cents <= 0 || cents > MAX_BUDGET_CENTS) {
            throw new Problem(400, "INVALID_TOOL_ARGUMENTS");
        }
        return cents;
    }

    private static Instant parseExpiresAt(JsonNode args) {
        JsonNode node = args.get("expiresAt");
        if (node == null || !node.isTextual()) {
            throw new Problem(400, "INVALID_EXPIRES_AT");
        }
        String text = node.asText().trim();
        if (text.length() < 16 || text.length() > 40) {
            throw new Problem(400, "INVALID_EXPIRES_AT");
        }
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (Exception bad) {
            throw new Problem(400, "INVALID_EXPIRES_AT");
        }
    }

    private static String parseUuid(JsonNode args, String field) {
        JsonNode node = args.get(field);
        if (node == null || !node.isTextual()) {
            throw new Problem(400, "INVALID_TOOL_ARGUMENTS");
        }
        String text = node.asText().trim();
        if (text.length() != 36) {
            throw new Problem(400, "INVALID_TOOL_ARGUMENTS");
        }
        try {
            return UUID.fromString(text).toString().toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException bad) {
            throw new Problem(400, "INVALID_TOOL_ARGUMENTS");
        }
    }

    private static String buildTitle(Object shopName, Object offerTitle, long activityId) {
        if (shopName != null && offerTitle != null) {
            return shopName + " · " + offerTitle;
        }
        if (offerTitle != null) {
            return offerTitle.toString();
        }
        if (shopName != null) {
            return shopName.toString();
        }
        return "活动 #" + activityId;
    }
}
