package com.eventflow.mcp;

import com.eventflow.MandateAgentTools;
import com.eventflow.Problem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Official MCP Java SDK Streamable HTTP server for EventFlow controlled mandate tools.
 * Disabled by default (upgrade.mcp.enabled=false).
 * Exposes ONLY the 4 controlled tools: preview_checkout, create_purchase_mandate,
 * cancel_purchase_mandate, query_payment_refund.
 */
@Configuration
@ConditionalOnExpression("${upgrade.mcp.enabled:false} and !${upgrade.core32.enabled:false}")
public class MandateMcpServer {
    private static final Logger log = LoggerFactory.getLogger(MandateMcpServer.class);

    public static final String ATTR_PRINCIPAL = "eventflow.mcp.principal";
    public static final String ATTR_IDEMPOTENCY_KEY = "eventflow.mcp.idempotencyKey";

    private static final Set<String> LOOPBACK_ADDRS = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]");

    @Bean
    public FilterRegistrationBean<OncePerRequestFilter> mcpSecurityFilter(
        McpTokens tokens,
        ObjectMapper json,
        @Value("${upgrade.mcp.endpoint:/v2/mcp}") String endpoint,
        @Value("${upgrade.mcp.loopback-only:true}") boolean loopbackOnly
    ) {
        OncePerRequestFilter filter = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(
                HttpServletRequest req,
                HttpServletResponse res,
                FilterChain chain
            ) throws ServletException, IOException {
                res.setHeader("Cache-Control", "no-store");
                if (loopbackOnly && !isLoopback(req.getRemoteAddr())) {
                    writeError(res, json, 403, "MCP_LOOPBACK_ONLY");
                    return;
                }
                String origin = req.getHeader("Origin");
                if (origin != null && !origin.isBlank() && !isAllowedLoopbackOrigin(origin)) {
                    writeError(res, json, 403, "ORIGIN_REJECTED");
                    return;
                }
                if (hasSessionCookie(req)) {
                    writeError(res, json, 403, "MCP_COOKIE_FORBIDDEN");
                    return;
                }
                McpTokens.Principal principal;
                try {
                    principal = tokens.verify(req.getHeader("Authorization"));
                } catch (Problem p) {
                    writeError(res, json, p.status, p.code);
                    return;
                }
                req.setAttribute(ATTR_PRINCIPAL, principal);
                String idem = firstNonBlank(req.getHeader("Idempotency-Key"), req.getHeader("X-Idempotency-Key"));
                if (idem != null) {
                    req.setAttribute(ATTR_IDEMPOTENCY_KEY, idem.trim());
                }
                chain.doFilter(req, res);
            }
        };
        FilterRegistrationBean<OncePerRequestFilter> bean = new FilterRegistrationBean<>(filter);
        bean.addUrlPatterns(endpoint);
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
        return bean;
    }

    @Bean
    public HttpServletStreamableServerTransportProvider mandateMcpTransportProvider(
        @Value("${upgrade.mcp.endpoint:/v2/mcp}") String endpoint
    ) {
        return HttpServletStreamableServerTransportProvider.builder()
            .jsonMapper(McpJsonMapper.getDefault())
            .mcpEndpoint(endpoint)
            .contextExtractor(req -> {
                Map<String, Object> ctx = new HashMap<>();
                Object principal = req.getAttribute(ATTR_PRINCIPAL);
                if (principal != null) {
                    ctx.put(ATTR_PRINCIPAL, principal);
                }
                Object idem = req.getAttribute(ATTR_IDEMPOTENCY_KEY);
                if (idem != null) {
                    ctx.put(ATTR_IDEMPOTENCY_KEY, idem);
                }
                return McpTransportContext.create(ctx);
            })
            .build();
    }

    @Bean
    public ServletRegistrationBean<HttpServletStreamableServerTransportProvider> mandateMcpServlet(
        HttpServletStreamableServerTransportProvider provider,
        @Value("${upgrade.mcp.endpoint:/v2/mcp}") String endpoint
    ) {
        ServletRegistrationBean<HttpServletStreamableServerTransportProvider> bean =
            new ServletRegistrationBean<>(provider, endpoint);
        bean.setName("mandateMcpServlet");
        bean.setAsyncSupported(true);
        bean.setLoadOnStartup(1);
        return bean;
    }

    @Bean(destroyMethod = "closeGracefully")
    public McpSyncServer mandateMcpSyncServer(
        HttpServletStreamableServerTransportProvider provider,
        MandateAgentTools tools,
        ObjectMapper json
    ) {
        McpJsonMapper mapper = McpJsonMapper.getDefault();
        return McpServer.sync(provider)
            .serverInfo("eventflow-mandate-mcp", "1.0.0")
            .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
            .tools(List.of(
                previewCheckoutSpec(mapper, tools, json),
                createPurchaseMandateSpec(mapper, tools, json),
                cancelPurchaseMandateSpec(mapper, tools, json),
                queryPaymentRefundSpec(mapper, tools, json)
            ))
            .build();
    }

    private McpServerFeatures.SyncToolSpecification previewCheckoutSpec(
        McpJsonMapper mapper,
        MandateAgentTools tools,
        ObjectMapper json
    ) {
        String schema = """
            {
              "type": "object",
              "properties": {
                "activityId": { "type": "integer", "minimum": 1, "description": "Activity ID" },
                "maxAmountCents": { "type": "integer", "minimum": 1, "maximum": 10000000, "description": "Max budget in CNY cents" },
                "expiresAt": { "type": "string", "description": "ISO-8601 timestamp with explicit timezone offset, e.g. 2026-12-30T20:00:00+08:00" }
              },
              "required": ["activityId", "maxAmountCents", "expiresAt"],
              "additionalProperties": false
            }
            """;
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name("preview_checkout")
            .description("Read-only preview of authoritative ticket price, stock, budget eligibility, and waitlist readiness. Does not lock inventory or charge.")
            .inputSchema(mapper, schema)
            .build();
        return McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler((exchange, req) -> invoke(exchange, req, McpTokens.SCOPE_READ, json, (principal, args) ->
                tools.previewCheckout(principal.userId(), principal.clientId(), args)
            ))
            .build();
    }

    private McpServerFeatures.SyncToolSpecification createPurchaseMandateSpec(
        McpJsonMapper mapper,
        MandateAgentTools tools,
        ObjectMapper json
    ) {
        String schema = """
            {
              "type": "object",
              "properties": {
                "activityId": { "type": "integer", "minimum": 1, "description": "Activity ID" },
                "maxAmountCents": { "type": "integer", "minimum": 1, "maximum": 10000000, "description": "Max budget in CNY cents" },
                "expiresAt": { "type": "string", "description": "ISO-8601 timestamp with explicit timezone offset" }
              },
              "required": ["activityId", "maxAmountCents", "expiresAt"],
              "additionalProperties": false
            }
            """;
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name("create_purchase_mandate")
            .description("Create a PENDING_CONFIRM delegated waitlist draft. Never activates, enqueues, or charges; user must confirm in the trusted EventFlow page. Requires a caller-provided stable Idempotency-Key header or _meta.idempotencyKey.")
            .inputSchema(mapper, schema)
            .build();
        return McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler((exchange, req) -> invoke(exchange, req, McpTokens.SCOPE_DRAFT, json, (principal, args) -> {
                String idemKey = extractTrustedIdempotencyKey(exchange, req);
                return tools.createPurchaseMandate(principal.userId(), principal.clientId(), idemKey, args);
            }))
            .build();
    }

    private McpServerFeatures.SyncToolSpecification cancelPurchaseMandateSpec(
        McpJsonMapper mapper,
        MandateAgentTools tools,
        ObjectMapper json
    ) {
        String schema = """
            {
              "type": "object",
              "properties": {
                "authorizationId": { "type": "string", "description": "Mandate authorization UUID" }
              },
              "required": ["authorizationId"],
              "additionalProperties": false
            }
            """;
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name("cancel_purchase_mandate")
            .description("Read-only verification returning the trusted in-site revoke confirmation entry. Does not revoke or modify authorization state.")
            .inputSchema(mapper, schema)
            .build();
        return McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler((exchange, req) -> invoke(exchange, req, McpTokens.SCOPE_CANCEL_ENTRY, json, (principal, args) ->
                tools.cancelPurchaseMandate(principal.userId(), principal.clientId(), args)
            ))
            .build();
    }

    private McpServerFeatures.SyncToolSpecification queryPaymentRefundSpec(
        McpJsonMapper mapper,
        MandateAgentTools tools,
        ObjectMapper json
    ) {
        String schema = """
            {
              "type": "object",
              "properties": {
                "authorizationId": { "type": "string", "description": "Mandate authorization UUID" }
              },
              "required": ["authorizationId"],
              "additionalProperties": false
            }
            """;
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name("query_payment_refund")
            .description("Read-only query of the caller's own mandate, waitlist, order, simulated payment, and refund status.")
            .inputSchema(mapper, schema)
            .build();
        return McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler((exchange, req) -> invoke(exchange, req, McpTokens.SCOPE_READ, json, (principal, args) ->
                tools.queryPaymentRefund(principal.userId(), principal.clientId(), args)
            ))
            .build();
    }

    @FunctionalInterface
    private interface ToolAction {
        JsonNode run(McpTokens.Principal principal, JsonNode args);
    }

    private McpSchema.CallToolResult invoke(
        McpSyncServerExchange exchange,
        McpSchema.CallToolRequest req,
        String requiredScope,
        ObjectMapper json,
        ToolAction action
    ) {
        try {
            McpTokens.Principal principal = requirePrincipal(exchange);
            if (!principal.hasScope(requiredScope)) {
                throw new Problem(403, "FORBIDDEN_SCOPE");
            }
            JsonNode args = req.arguments() == null ? json.createObjectNode() : json.valueToTree(req.arguments());
            JsonNode result = action.run(principal, args);
            return McpSchema.CallToolResult.builder()
                .addTextContent(json.writeValueAsString(result))
                .isError(false)
                .build();
        } catch (Problem p) {
            return errorResult(json, p.status, p.code);
        } catch (Exception e) {
            log.warn("MCP tool execution failed: {}", e.getClass().getSimpleName());
            return errorResult(json, 503, "SERVICE_UNAVAILABLE");
        }
    }

    private static McpTokens.Principal requirePrincipal(McpSyncServerExchange exchange) {
        McpTransportContext ctx = exchange == null ? null : exchange.transportContext();
        Object value = ctx == null ? null : ctx.get(ATTR_PRINCIPAL);
        if (value instanceof McpTokens.Principal p) {
            return p;
        }
        throw new Problem(401, "UNAUTHORIZED");
    }

    private static String extractTrustedIdempotencyKey(McpSyncServerExchange exchange, McpSchema.CallToolRequest req) {
        // Priority 1: HTTP Idempotency-Key / X-Idempotency-Key header from trusted MCP caller.
        McpTransportContext ctx = exchange == null ? null : exchange.transportContext();
        Object headerVal = ctx == null ? null : ctx.get(ATTR_IDEMPOTENCY_KEY);
        if (headerVal instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        // Priority 2: MCP protocol _meta.idempotencyKey from trusted caller (NEVER toolCallId or LLM arguments).
        Map<String, Object> meta = req == null ? null : req.meta();
        if (meta != null) {
            Object metaKey = meta.get("idempotencyKey");
            if (metaKey instanceof String s && !s.isBlank()) {
                return s.trim();
            }
        }
        return null;
    }

    private static McpSchema.CallToolResult errorResult(ObjectMapper json, int status, String code) {
        try {
            return McpSchema.CallToolResult.builder()
                .addTextContent(json.writeValueAsString(Map.of("error", code, "status", status)))
                .isError(true)
                .build();
        } catch (Exception e) {
            return McpSchema.CallToolResult.builder()
                .addTextContent("{\"error\":\"SERVICE_UNAVAILABLE\",\"status\":503}")
                .isError(true)
                .build();
        }
    }

    private static boolean isLoopback(String addr) {
        return addr != null && LOOPBACK_ADDRS.contains(addr);
    }

    private static boolean isAllowedLoopbackOrigin(String origin) {
        try {
            URI uri = URI.create(origin.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return false;
            }
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return false;
            }
            if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                return false;
            }
            if (uri.getRawPath() != null && !uri.getRawPath().isEmpty()) {
                return false;
            }
            return LOOPBACK_HOSTS.contains(host.toLowerCase(Locale.ROOT));
        } catch (Exception bad) {
            return false;
        }
    }

    private static boolean hasSessionCookie(HttpServletRequest req) {
        Cookie[] cookies = req.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if ("life_session".equals(c.getName())) {
                    return true;
                }
            }
        }
        String raw = req.getHeader("Cookie");
        return raw != null && raw.contains("life_session=");
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a;
        if (b != null && !b.isBlank()) return b;
        return null;
    }

    private static void writeError(HttpServletResponse res, ObjectMapper json, int status, String code) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json;charset=UTF-8");
        json.writeValue(res.getWriter(), Map.of("error", code));
    }
}
