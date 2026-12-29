package com.eventflow.mcp;

import com.eventflow.Problem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Short-lived, audience-bound, user- and scope-restricted HMAC tokens for local MCP clients.
 * Never accepts or forwards browser session cookies.
 */
@Component
public class McpTokens {
    public static final String AUDIENCE = "eventflow-mcp";
    public static final String SCOPE_READ = "mandate:read";
    public static final String SCOPE_DRAFT = "mandate:draft";
    public static final String SCOPE_CANCEL_ENTRY = "mandate:cancel_entry";
    public static final Set<String> ALLOWED_SCOPES = Set.of(SCOPE_READ, SCOPE_DRAFT, SCOPE_CANCEL_ENTRY);

    public record Principal(long userId, String clientId, Set<String> scopes, long expiresAtEpochSec) {
        public boolean hasScope(String scope) {
            return scopes != null && scopes.contains(scope);
        }
    }

    private final byte[] secret;
    private final long defaultTtlSeconds;
    private final ObjectMapper json;

    public McpTokens(
        @Value("${upgrade.mcp.token-secret:}") String mcpSecret,
        @Value("${upgrade.auth-secret}") String authSecret,
        @Value("${upgrade.mcp.token-ttl-seconds:300}") long defaultTtlSeconds,
        ObjectMapper json
    ) {
        String effective = (mcpSecret != null && mcpSecret.length() >= 32) ? mcpSecret : ("mcp-v1:" + authSecret);
        if (effective.length() < 32) {
            throw new IllegalArgumentException("MCP token secret must be at least 32 characters");
        }
        this.secret = effective.getBytes(StandardCharsets.UTF_8);
        this.defaultTtlSeconds = Math.max(10, Math.min(900, defaultTtlSeconds));
        this.json = json;
    }

    public String issue(long userId, String clientId, Set<String> scopes) {
        return issue(userId, clientId, scopes, defaultTtlSeconds);
    }

    public String issue(long userId, String clientId, Set<String> scopes, long ttlSeconds) {
        if (userId <= 0 || clientId == null || !clientId.matches("[a-zA-Z0-9._-]{2,64}")
            || scopes == null || scopes.isEmpty() || !ALLOWED_SCOPES.containsAll(scopes)) {
            throw new Problem(400, "INVALID_MCP_TOKEN_REQUEST");
        }
        long clampedTtl = Math.max(1, Math.min(900, ttlSeconds));
        long exp = Instant.now().getEpochSecond() + clampedTtl;
        try {
            byte[] payloadBytes = json.writeValueAsBytes(Map.of(
                "aud", AUDIENCE,
                "uid", userId,
                "cid", clientId,
                "scp", new LinkedHashSet<>(scopes),
                "exp", exp
            ));
            String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadBytes);
            String sig = Base64.getUrlEncoder().withoutPadding().encodeToString(sign(encoded));
            return encoded + "." + sig;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to sign MCP token", e);
        }
    }

    public Principal verify(String authorizationHeader) {
        try {
            if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ") || authorizationHeader.length() > 2048) {
                throw new Problem(401, "UNAUTHORIZED");
            }
            String token = authorizationHeader.substring(7).trim();
            String[] parts = token.split("\\.");
            if (parts.length != 2) {
                throw new Problem(401, "UNAUTHORIZED");
            }
            byte[] expected = sign(parts[0]);
            byte[] supplied = Base64.getUrlDecoder().decode(parts[1]);
            if (!MessageDigest.isEqual(expected, supplied)) {
                throw new Problem(401, "UNAUTHORIZED");
            }
            JsonNode claims = json.readTree(Base64.getUrlDecoder().decode(parts[0]));
            if (!AUDIENCE.equals(claims.path("aud").asText())) {
                throw new Problem(401, "UNAUTHORIZED");
            }
            long exp = claims.path("exp").asLong(0);
            if (exp <= Instant.now().getEpochSecond()) {
                throw new Problem(401, "MCP_TOKEN_EXPIRED");
            }
            long uid = claims.path("uid").asLong(0);
            String cid = claims.path("cid").asText("");
            if (uid <= 0 || !cid.matches("[a-zA-Z0-9._-]{2,64}")) {
                throw new Problem(401, "UNAUTHORIZED");
            }
            Set<String> scopes = new LinkedHashSet<>();
            JsonNode scp = claims.path("scp");
            if (!scp.isArray() || scp.isEmpty()) {
                throw new Problem(401, "UNAUTHORIZED");
            }
            for (JsonNode s : scp) {
                if (s.isTextual() && ALLOWED_SCOPES.contains(s.asText())) {
                    scopes.add(s.asText());
                }
            }
            if (scopes.isEmpty()) {
                throw new Problem(401, "UNAUTHORIZED");
            }
            return new Principal(uid, cid, Set.copyOf(scopes), exp);
        } catch (Problem p) {
            throw p;
        } catch (Exception e) {
            throw new Problem(401, "UNAUTHORIZED");
        }
    }

    private byte[] sign(String data) throws Exception {
        Mac hmac = Mac.getInstance("HmacSHA256");
        hmac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return hmac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }
}
