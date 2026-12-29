package com.eventflow;

import static org.junit.jupiter.api.Assertions.*;

import com.eventflow.assistant.AssistantData;
import com.eventflow.assistant.AssistantModel;
import com.eventflow.assistant.AssistantRuntime;
import com.eventflow.mcp.McpTokens;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * M3 Formal Mixed-Traffic Isolation Benchmark (C0 / C1 / C2) against REAL MySQL 8.0.31,
 * REAL Redis, REAL RocketMQ 5.3.2, and REAL embedded Tomcat + official MCP Java SDK.
 *
 * Implements all Codex m3-plan-review.md requirements:
 * - Fixed arrival rate (40 req/s x 30s = 1,200 distinct users on 1 hot activity, in-flight cap 16, no early stop)
 * - Identical pre-generated timestamped interference sequence replayed in C1 and C2 (fixed seed 20261229L)
 * - Slow model traverses real AssistantRuntime -> AgentIsolationGuard(Lane.MODEL_INFERENCE)
 * - Mutually exclusive HTTP / JSON-RPC / MCP tool business error classification (never double-counting 503)
 * - Balanced 9-round execution order: C0,C1,C2 -> C1,C2,C0 -> C2,C0,C1
 * - Per-round isolated DB, Redis flush, RocketMQ topic & consumer group, bounded drain, full reconciliation
 */
@EnabledIfEnvironmentVariable(named = "M3_BENCH", matches = "true")
class M3MixedTrafficBenchmarkTest {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    // Frozen benchmark parameters (calibrated & logged before formal 9 rounds)
    private static final int DURATION_SEC = 30;
    private static final int TRADE_RPS = 40;               // 40 req/s x 30s = 1,200 distinct users
    private static final int TRADE_PLANNED = TRADE_RPS * DURATION_SEC;
    private static final int TRADE_INFLIGHT_CAP = 16;
    private static final int MCP_RPS = 60;                 // 60 req/s x 30s = 1,800 MCP tool calls
    private static final int MCP_PLANNED = MCP_RPS * DURATION_SEC;
    private static final int MCP_INFLIGHT_CAP = 32;
    private static final int MODEL_RPS = 8;                // 8 req/s x 30s = 240 slow model turns
    private static final int MODEL_PLANNED = MODEL_RPS * DURATION_SEC;
    private static final int MODEL_INFLIGHT_CAP = 16;
    private static final long RANDOM_SEED = 20261229L;

    private static final long WARMUP_ACTIVITY_ID = 9001L;
    private static final long HOT_ACTIVITY_ID = 9002L;
    private static final int HOT_CAPACITY = 5000;
    private static final int AGENT_USER_COUNT = 8;

    private static final List<String> BALANCED_ORDER = List.of(
        "C0", "C1", "C2",
        "C1", "C2", "C0",
        "C2", "C0", "C1"
    );

    enum ModelCase { SLOW_800MS, VERY_SLOW_1800MS, DEADLINE_TIMEOUT, ACTIVE_ERROR }

    record McpEvent(long offsetMs, int userSlot, int clientSlot, boolean isPreview) {}
    record ModelEvent(long offsetMs, int userSlot, ModelCase modelCase) {}

    /**
     * Test-only synthetic slow model bean injected via @Primary so AssistantRuntime genuinely traverses
     * AgentIsolationGuard(Lane.MODEL_INFERENCE) without touching src/main/.
     */
    @Configuration
    static class SyntheticModelConfig {
        @Bean
        @Primary
        AssistantModel syntheticSlowModel(ObjectMapper json) {
            return new AssistantModel() {
                @Override public String mode() { return "synthetic-slow"; }
                @Override public AssistantData.ModelAnswer next(
                    AssistantData.Checkpoint cp,
                    String request,
                    Instant now,
                    long timeoutMs
                ) {
                    long sleepMs = 800;
                    boolean activeError = false;
                    if (request.contains("CASE:VERY_SLOW_1800MS")) sleepMs = 1800;
                    else if (request.contains("CASE:DEADLINE_TIMEOUT")) sleepMs = Math.max(timeoutMs + 300, 1600);
                    else if (request.contains("CASE:ACTIVE_ERROR")) { sleepMs = 200; activeError = true; }
                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new Problem(503, "ASSISTANT_BUDGET_EXCEEDED");
                    }
                    if (activeError) {
                        throw new Problem(503, "MODEL_UPSTREAM_ERROR");
                    }
                    ObjectNode msg = json.createObjectNode();
                    msg.put("role", "assistant");
                    msg.put("content", "synthetic-ok");
                    return new AssistantData.ModelAnswer(msg, 32);
                }
            };
        }
    }

    private Path evidenceDir() throws Exception {
        String dir = System.getenv().getOrDefault(
            "M3_EVIDENCE_DIR",
            "../docs/verification/2026-12-29-agent-authorized-commerce/m3-raw"
        );
        Path p = Path.of(dir).toAbsolutePath().normalize();
        Files.createDirectories(p);
        return p;
    }

    private List<McpEvent> buildMcpSequence() {
        Random rng = new Random(RANDOM_SEED);
        List<McpEvent> list = new ArrayList<>(MCP_PLANNED);
        for (int i = 0; i < MCP_PLANNED; i++) {
            long offsetMs = (i * 1000L) / MCP_RPS;
            list.add(new McpEvent(offsetMs, rng.nextInt(AGENT_USER_COUNT), rng.nextInt(2), (i % 2 == 0)));
        }
        return list;
    }

    private List<ModelEvent> buildModelSequence() {
        Random rng = new Random(RANDOM_SEED + 7);
        List<ModelEvent> list = new ArrayList<>(MODEL_PLANNED);
        for (int i = 0; i < MODEL_PLANNED; i++) {
            long offsetMs = (i * 1000L) / MODEL_RPS;
            int roll = rng.nextInt(100);
            ModelCase mc = roll < 70 ? ModelCase.SLOW_800MS
                : roll < 85 ? ModelCase.VERY_SLOW_1800MS
                : roll < 95 ? ModelCase.DEADLINE_TIMEOUT
                : ModelCase.ACTIVE_ERROR;
            list.add(new ModelEvent(offsetMs, rng.nextInt(AGENT_USER_COUNT), mc));
        }
        return list;
    }

    @Test
    void runCalibrationAndFormalNineRounds() throws Exception {
        String runId = System.getenv().getOrDefault("M3_RUN_ID", UUID.randomUUID().toString().substring(0, 8));
        String mysqlHost = "127.0.0.1";
        int mysqlPort = Integer.parseInt(System.getenv("M3_MYSQL_PORT"));
        String dbUser = System.getenv("M3_DB_USER");
        String dbPass = System.getenv("M3_DB_PASS");
        String redisPort = System.getenv("REDIS_PORT");
        String redisPass = System.getenv().getOrDefault("UPGRADE_REDIS_PASSWORD", "");
        String redisDb = System.getenv().getOrDefault("UPGRADE_TEST_REDIS_DB", "14");
        String rmqNamesrv = System.getenv("ROCKETMQ_NAMESERVER");

        List<McpEvent> mcpSequence = buildMcpSequence();
        List<ModelEvent> modelSequence = buildModelSequence();

        // Step 0: Calibration & MCP rejection-accounting self-check
        Map<String, Object> calibrationCheck = verifyMcpRejectionAccounting(
            mysqlHost, mysqlPort, "m3_cal_" + runId, dbUser, dbPass, redisPort, redisPass, redisDb, rmqNamesrv, runId
        );
        Files.writeString(evidenceDir().resolve("calibration-check.json"), JSON.writeValueAsString(calibrationCheck), StandardCharsets.UTF_8);

        // Step 1: Formal 9 rounds in balanced order: C0,C1,C2 -> C1,C2,C0 -> C2,C0,C1
        List<Map<String, Object>> allRounds = new ArrayList<>();
        StringBuilder csv = new StringBuilder();
        csv.append("round,mode,trade_planned,trade_sent,trade_unsent,trade_accepted,trade_ordered,trade_paid,trade_full_success_rate,trade_p50_ms,trade_p95_ms,trade_p99_ms,trade_accept_rps,trade_order_rps,trade_err5xx,trade_rej429,trade_rej503,trade_timeout,trade_sched_late_p95_ms,mcp_planned,mcp_ok,mcp_429,mcp_503,mcp_biz_err,mcp_proto_err,mcp_timeout,mcp_unsent,model_planned,model_slow_ok,model_429,model_503,model_deadline_to,model_active_err,model_unsent,drain_ms,drain_residual,consistent\n");

        for (int idx = 0; idx < BALANCED_ORDER.size(); idx++) {
            int roundNo = idx + 1;
            String mode = BALANCED_ORDER.get(idx);
            String dbName = "m3_r" + roundNo + "_" + mode.toLowerCase() + "_" + runId;
            Map<String, Object> roundResult = executeRound(
                roundNo, mode, mysqlHost, mysqlPort, dbName, dbUser, dbPass,
                redisPort, redisPass, redisDb, rmqNamesrv, runId, mcpSequence, modelSequence
            );
            allRounds.add(roundResult);
            Files.writeString(
                evidenceDir().resolve(String.format("round-%d-%s.json", roundNo, mode)),
                JSON.writeValueAsString(roundResult),
                StandardCharsets.UTF_8
            );
            appendCsvRow(csv, roundResult);
            // Assert full accounting & consistency invariants on every round
            assertTrue((Boolean) ((Map<?, ?>) roundResult.get("consistency")).get("allPassed"),
                "Round " + roundNo + " (" + mode + ") failed consistency check: " + roundResult.get("consistency"));
            Thread.sleep(1500);
        }

        // Compute per-mode medians across the 3 rounds
        Map<String, Object> medians = new LinkedHashMap<>();
        for (String m : List.of("C0", "C1", "C2")) {
            List<Map<String, Object>> group = allRounds.stream().filter(r -> m.equals(r.get("mode"))).toList();
            medians.put(m, computeGroupMedian(group));
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("runId", runId);
        summary.put("order", BALANCED_ORDER);
        Map<String, Object> frozen = new LinkedHashMap<>();
        frozen.put("durationSec", DURATION_SEC);
        frozen.put("tradeRps", TRADE_RPS);
        frozen.put("tradePlanned", TRADE_PLANNED);
        frozen.put("tradeInflightCap", TRADE_INFLIGHT_CAP);
        frozen.put("mcpRps", MCP_RPS);
        frozen.put("mcpPlanned", MCP_PLANNED);
        frozen.put("mcpInflightCap", MCP_INFLIGHT_CAP);
        frozen.put("modelRps", MODEL_RPS);
        frozen.put("modelPlanned", MODEL_PLANNED);
        frozen.put("modelInflightCap", MODEL_INFLIGHT_CAP);
        frozen.put("randomSeed", RANDOM_SEED);
        frozen.put("hikariMaxPoolSize", 12);
        frozen.put("tomcatMaxThreads", 48);
        frozen.put("modelLoadSource", "SYNTHETIC_SLOW_MODEL_STUB (not real external LLM)");
        summary.put("frozenParams", frozen);
        summary.put("calibrationCheck", calibrationCheck);
        summary.put("medians", medians);
        summary.put("rounds", allRounds);

        Files.writeString(evidenceDir().resolve("mixed-traffic-summary.json"), JSON.writeValueAsString(summary), StandardCharsets.UTF_8);
        Files.writeString(evidenceDir().resolve("mixed-traffic-rounds.csv"), csv.toString(), StandardCharsets.UTF_8);
        System.out.println("M3_BENCHMARK_COMPLETED runId=" + runId + " rounds=9");
    }

    private ConfigurableApplicationContext bootApp(
        String mysqlHost, int mysqlPort, String dbName, String dbUser, String dbPass,
        String redisPort, String redisPass, String redisDb, String rmqNamesrv,
        String topicPrefix, boolean isolationEnabled
    ) {
        String jdbcUrl = "jdbc:mysql://" + mysqlHost + ":" + mysqlPort + "/" + dbName
            + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&socketTimeout=5000";
        return new SpringApplicationBuilder(UpgradeApplication.class, SyntheticModelConfig.class)
            .web(WebApplicationType.SERVLET)
            .run(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--server.tomcat.threads.max=48",
                "--server.tomcat.max-connections=128",
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=" + dbUser,
                "--spring.datasource.password=" + dbPass,
                "--spring.datasource.hikari.maximum-pool-size=12",
                "--spring.datasource.hikari.connection-timeout=2000",
                "--spring.flyway.enabled=true",
                "--spring.data.redis.host=127.0.0.1",
                "--spring.data.redis.port=" + redisPort,
                "--spring.data.redis.password=" + redisPass,
                "--spring.data.redis.database=" + redisDb,
                "--upgrade.auth-secret=m3-bench-secret-0123456789-0123456789-0123456789",
                "--upgrade.benchmark=true",
                "--upgrade.rocketmq.nameserver=" + rmqNamesrv,
                "--upgrade.rocketmq.producer-group=" + topicPrefix + "-prod",
                "--upgrade.topic=" + topicPrefix + "-orders",
                "--upgrade.group=" + topicPrefix + "-grp",
                "--upgrade.close-topic=" + topicPrefix + "-close",
                "--upgrade.close-group=" + topicPrefix + "-close-grp",
                "--upgrade.jobs=true",
                "--upgrade.assistant.jobs=false",
                "--upgrade.reconciliation.enabled=false",
                "--upgrade.mandates.enabled=true",
                "--upgrade.sandbox-payments=true",
                "--upgrade.mcp.enabled=true",
                "--upgrade.mcp.loopback-only=true",
                "--upgrade.agent-isolation.enabled=" + isolationEnabled,
                "--upgrade.agent-isolation.query-concurrency=8",
                "--upgrade.agent-isolation.draft-concurrency=4",
                "--upgrade.agent-isolation.model-concurrency=4",
                "--upgrade.agent-isolation.acquire-timeout-ms=100",
                "--upgrade.agent-isolation.query-rate-per-min=60",
                "--upgrade.agent-isolation.draft-rate-per-min=20",
                "--upgrade.agent-isolation.model-rate-per-min=30",
                "--upgrade.rate-user=20",
                "--upgrade.rate-activity=5000",
                "--upgrade.backlog-limit=5000"
            );
    }

    private Map<String, Object> verifyMcpRejectionAccounting(
        String mysqlHost, int mysqlPort, String dbName, String dbUser, String dbPass,
        String redisPort, String redisPass, String redisDb, String rmqNamesrv, String runId
    ) throws Exception {
        try (ConfigurableApplicationContext ctx = bootApp(
            mysqlHost, mysqlPort, dbName, dbUser, dbPass, redisPort, redisPass, redisDb,
            rmqNamesrv, "m3-cal-" + runId, true
        )) {
            JdbcTemplate db = ctx.getBean(JdbcTemplate.class);
            StringRedisTemplate redis = ctx.getBean(StringRedisTemplate.class);
            redis.getConnectionFactory().getConnection().serverCommands().flushDb();
            Reservations reservations = ctx.getBean(Reservations.class);
            McpTokens mcpTokens = ctx.getBean(McpTokens.class);
            AgentIsolationGuard guard = ctx.getBean(AgentIsolationGuard.class);
            int port = Integer.parseInt(ctx.getEnvironment().getProperty("local.server.port"));

            Instant now = db.queryForObject("SELECT CURRENT_TIMESTAMP(3)", Timestamp.class).toInstant();
            db.update("INSERT INTO ux_account(id,username,display_name,password_hash,created_at) VALUES(501,'cal_u1','Cal','h',CURRENT_TIMESTAMP)");
            db.update("INSERT INTO ux_shop(id,name,description,revision) VALUES(9001,'CalShop','desc',1)");
            db.update("INSERT INTO ux_activity(id,capacity,available,price_cents,starts_at,ends_at,process_until) VALUES(9001,100,100,39900,?,?,?)",
                Timestamp.from(now.minusSeconds(60)), Timestamp.from(now.plus(1, ChronoUnit.DAYS)), Timestamp.from(now.plus(1, ChronoUnit.DAYS).plusSeconds(300)));
            db.update("INSERT INTO ux_offer(activity_id,shop_id,title,face_value_cents,terms) VALUES(9001,9001,'票',39900,'terms')");
            reservations.prepare(9001L, 100);

            // Configure tight rate=2/min to actively verify AGENT_RATE_LIMITED classification via real MCP client
            guard.configure(true, 2, 1, 1, 50, 2, 2);
            String token = mcpTokens.issue(501L, "cal-client", McpTokens.ALLOWED_SCOPES);
            String expiry = now.plus(6, ChronoUnit.HOURS).atOffset(ZoneOffset.ofHours(8)).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            McpSyncClient client = McpClient.sync(
                HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + port)
                    .endpoint("/v2/mcp")
                    .customizeRequest(req -> req.header("Authorization", "Bearer " + token))
                    .build()
            ).requestTimeout(Duration.ofSeconds(5)).build();
            int ok = 0, rate429 = 0, other = 0;
            try {
                client.initialize();
                for (int i = 0; i < 4; i++) {
                    String cls = classifyMcpCall(client, "preview_checkout", Map.of("activityId", 9001L, "maxAmountCents", 50000, "expiresAt", expiry));
                    if ("OK".equals(cls)) ok++;
                    else if ("RATE_429".equals(cls)) rate429++;
                    else other++;
                }
            } finally {
                client.closeGracefully();
            }
            assertEquals(2, ok, "Calibration: first 2 calls must succeed");
            assertEquals(2, rate429, "Calibration: next 2 calls must classify as RATE_429 (AGENT_RATE_LIMITED)");
            assertEquals(0, other, "Calibration: zero misclassified calls");
            return Map.of("okCount", ok, "rateLimited429Count", rate429, "otherCount", other, "verified", true);
        }
    }

    private Map<String, Object> executeRound(
        int roundNo, String mode, String mysqlHost, int mysqlPort, String dbName, String dbUser, String dbPass,
        String redisPort, String redisPass, String redisDb, String rmqNamesrv, String runId,
        List<McpEvent> mcpSeq, List<ModelEvent> modelSeq
    ) throws Exception {
        boolean isolationEnabled = !"C1".equals(mode);
        boolean runInterference = !"C0".equals(mode);
        String topicPrefix = "m3-" + runId + "-r" + roundNo;

        try (ConfigurableApplicationContext ctx = bootApp(
            mysqlHost, mysqlPort, dbName, dbUser, dbPass, redisPort, redisPass, redisDb,
            rmqNamesrv, topicPrefix, isolationEnabled
        )) {
            JdbcTemplate db = ctx.getBean(JdbcTemplate.class);
            StringRedisTemplate redis = ctx.getBean(StringRedisTemplate.class);
            redis.getConnectionFactory().getConnection().serverCommands().flushDb();
            Reservations reservations = ctx.getBean(Reservations.class);
            TradeMandates mandates = ctx.getBean(TradeMandates.class);
            McpTokens mcpTokens = ctx.getBean(McpTokens.class);
            AssistantRuntime assistantRuntime = ctx.getBean(AssistantRuntime.class);
            MeterRegistry meters = ctx.getBean(MeterRegistry.class);
            int port = Integer.parseInt(ctx.getEnvironment().getProperty("local.server.port"));
            String baseUrl = "http://127.0.0.1:" + port;

            Instant now = db.queryForObject("SELECT CURRENT_TIMESTAMP(3)", Timestamp.class).toInstant();
            Instant saleEnds = now.plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
            String expiryIso = now.plus(12, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS)
                .atOffset(ZoneOffset.ofHours(8)).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

            // Seed shops & activities (separate warmup activity 9001 + hot activity 9002 + sold-out mandate activity 9003)
            db.update("INSERT INTO ux_shop(id,name,description,revision) VALUES(9001,'预热场次','warmup',1),(9002,'M3热点演出','hot',1),(9003,'M3委托查询场次','mandate',1)");
            db.update(
                "INSERT INTO ux_activity(id,capacity,available,price_cents,starts_at,ends_at,process_until) VALUES(9001,500,500,19900,?,?,?),(9002,?,?,39900,?,?,?),(9003,10,0,39900,?,?,?)",
                Timestamp.from(now.minusSeconds(60)), Timestamp.from(saleEnds), Timestamp.from(saleEnds.plusSeconds(300)),
                HOT_CAPACITY, HOT_CAPACITY, Timestamp.from(now.minusSeconds(60)), Timestamp.from(saleEnds), Timestamp.from(saleEnds.plusSeconds(300)),
                Timestamp.from(now.minusSeconds(60)), Timestamp.from(saleEnds), Timestamp.from(saleEnds.plusSeconds(300))
            );
            db.update("INSERT INTO ux_offer(activity_id,shop_id,title,face_value_cents,terms) VALUES(9001,9001,'预热票',19900,'t'),(9002,9002,'热点票',39900,'t'),(9003,9003,'委托票',39900,'t')");
            reservations.prepare(WARMUP_ACTIVITY_ID, 500);
            reservations.prepare(HOT_ACTIVITY_ID, HOT_CAPACITY);
            reservations.prepare(9003L, 0);

            // Batch-seed 100 warmup users (9001..9100), 1,200 distinct qualified trade users (10001..11200), 8 agent users (20001..20008)
            List<Object[]> accounts = new ArrayList<>(1308);
            List<Object[]> sessions = new ArrayList<>(1308);
            Map<Long, String> userSessionToken = new LinkedHashMap<>();
            Map<Long, String> userCsrf = new LinkedHashMap<>();
            Timestamp tsNow = Timestamp.from(now);
            Timestamp tsExp = Timestamp.from(now.plus(6, ChronoUnit.HOURS));
            for (long u = 9001; u <= 9100; u++) addUser(accounts, sessions, userSessionToken, userCsrf, u, "w_" + u, tsNow, tsExp);
            for (long u = 10001; u <= 10000 + TRADE_PLANNED; u++) addUser(accounts, sessions, userSessionToken, userCsrf, u, "t_" + u, tsNow, tsExp);
            for (long u = 20001; u <= 20000 + AGENT_USER_COUNT; u++) addUser(accounts, sessions, userSessionToken, userCsrf, u, "a_" + u, tsNow, tsExp);
            db.batchUpdate("INSERT INTO ux_account(id,username,display_name,password_hash,created_at) VALUES(?,?,?,?,?)", accounts);
            db.batchUpdate("INSERT INTO ux_session(token_hash,user_id,csrf_token,created_at,expires_at) VALUES(?,?,?,?,?)", sessions);

            // Seed 1 valid mandate per agent user for query_payment_refund
            String[] agentAuthIds = new String[AGENT_USER_COUNT];
            for (int i = 0; i < AGENT_USER_COUNT; i++) {
                long uid = 20001L + i;
                var d = mandates.createDraft(uid, "m3-seed-" + roundNo + "-" + i, 9003L, 50000, now.plus(12, ChronoUnit.HOURS));
                agentAuthIds[i] = d.id();
            }

            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

            // Warmup on separate warmup activity 9001 (60 requests)
            for (int i = 0; i < 60; i++) {
                long wu = 9001L + i;
                int wCode = sendTradePost(http, baseUrl, wu, userSessionToken.get(wu), userCsrf.get(wu), "warm-" + roundNo + "-" + i, WARMUP_ACTIVITY_ID);
                if (i == 0) {
                    assertTrue(wCode == 202 || wCode == 200, "Warmup POST /v2/requests must be accepted (202/200), got HTTP " + wCode);
                }
            }
            // Initialize MCP client pool (8 users x 2 clients = 16 real official MCP clients)
            McpSyncClient[][] mcpClients = new McpSyncClient[AGENT_USER_COUNT][2];
            if (runInterference) {
                for (int u = 0; u < AGENT_USER_COUNT; u++) {
                    for (int c = 0; c < 2; c++) {
                        String tok = mcpTokens.issue(20001L + u, "mcp-c" + c, McpTokens.ALLOWED_SCOPES, 600);
                        mcpClients[u][c] = McpClient.sync(
                            HttpClientStreamableHttpTransport.builder(baseUrl)
                                .endpoint("/v2/mcp")
                                .customizeRequest(req -> req.header("Authorization", "Bearer " + tok))
                                .build()
                        ).requestTimeout(Duration.ofSeconds(5)).build();
                        mcpClients[u][c].initialize();
                    }
                }
            }

            // Counters (strictly mutually exclusive!)
            AtomicInteger tradeSent = new AtomicInteger();
            AtomicInteger tradeUnsent = new AtomicInteger();
            AtomicInteger tradeAccepted = new AtomicInteger();
            AtomicInteger tradeRej429 = new AtomicInteger();
            AtomicInteger tradeRej503 = new AtomicInteger();
            AtomicInteger tradeRej4xx = new AtomicInteger();
            AtomicInteger tradeErr5xx = new AtomicInteger();
            AtomicInteger tradeTimeout = new AtomicInteger();
            ConcurrentLinkedQueue<Long> tradeAcceptedLatNs = new ConcurrentLinkedQueue<>();
            ConcurrentLinkedQueue<Long> tradeSchedLateMs = new ConcurrentLinkedQueue<>();

            AtomicInteger mcpOk = new AtomicInteger();
            AtomicInteger mcp429 = new AtomicInteger();
            AtomicInteger mcp503 = new AtomicInteger();
            AtomicInteger mcpBizErr = new AtomicInteger();
            AtomicInteger mcpProtoErr = new AtomicInteger();
            AtomicInteger mcpTimeout = new AtomicInteger();
            AtomicInteger mcpUnsent = new AtomicInteger();

            AtomicInteger modelSlowOk = new AtomicInteger();
            AtomicInteger model429 = new AtomicInteger();
            AtomicInteger model503 = new AtomicInteger();
            AtomicInteger modelDeadlineTo = new AtomicInteger();
            AtomicInteger modelActiveErr = new AtomicInteger();
            AtomicInteger modelUnsent = new AtomicInteger();

            ExecutorService tradePool = Executors.newFixedThreadPool(TRADE_INFLIGHT_CAP);
            ExecutorService mcpPool = Executors.newFixedThreadPool(MCP_INFLIGHT_CAP);
            ExecutorService modelPool = Executors.newFixedThreadPool(MODEL_INFLIGHT_CAP);
            Semaphore tradeInflight = new Semaphore(TRADE_INFLIGHT_CAP);
            Semaphore mcpInflight = new Semaphore(MCP_INFLIGHT_CAP);
            Semaphore modelInflight = new Semaphore(MODEL_INFLIGHT_CAP);

            long t0Ns = System.nanoTime();
            long t0Ms = System.currentTimeMillis();

            // Launch 3 concurrent fixed-arrival-rate dispatch threads (1 for Trade, 1 for MCP, 1 for Model)
            CountDownLatch allDispatchDone = new CountDownLatch(runInterference ? 3 : 1);

            Thread tradeDispatcher = new Thread(() -> {
                try {
                    for (int i = 0; i < TRADE_PLANNED; i++) {
                        long targetNs = t0Ns + (i * 1_000_000_000L) / TRADE_RPS;
                        sleepUntilNs(targetNs);
                        long lateMs = Math.max(0L, (System.nanoTime() - targetNs) / 1_000_000L);
                        tradeSchedLateMs.add(lateMs);
                        if (!tradeInflight.tryAcquire(500, TimeUnit.MILLISECONDS)) {
                            tradeUnsent.incrementAndGet();
                            continue;
                        }
                        final int idx = i;
                        tradeSent.incrementAndGet();
                        tradePool.submit(() -> {
                            long reqStart = System.nanoTime();
                            try {
                                long uid = 10001L + idx;
                                String key = "m3-r" + roundNo + "-u" + uid;
                                int code = sendTradePost(http, baseUrl, uid, userSessionToken.get(uid), userCsrf.get(uid), key, HOT_ACTIVITY_ID);
                                long elapsed = System.nanoTime() - reqStart;
                                if (code == 202 || code == 200) {
                                    tradeAccepted.incrementAndGet();
                                    tradeAcceptedLatNs.add(elapsed);
                                } else if (code == 429) tradeRej429.incrementAndGet();
                                else if (code == 503) tradeRej503.incrementAndGet();
                                else if (code >= 400 && code < 500) tradeRej4xx.incrementAndGet();
                                else tradeErr5xx.incrementAndGet();
                            } catch (Exception e) {
                                tradeTimeout.incrementAndGet();
                            } finally {
                                tradeInflight.release();
                            }
                        });
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    allDispatchDone.countDown();
                }
            }, "m3-trade-dispatch");

            Thread mcpDispatcher = new Thread(() -> {
                try {
                    for (McpEvent ev : mcpSeq) {
                        long targetNs = t0Ns + ev.offsetMs() * 1_000_000L;
                        sleepUntilNs(targetNs);
                        if (!mcpInflight.tryAcquire(200, TimeUnit.MILLISECONDS)) {
                            mcpUnsent.incrementAndGet();
                            continue;
                        }
                        mcpPool.submit(() -> {
                            try {
                                McpSyncClient client = mcpClients[ev.userSlot()][ev.clientSlot()];
                                String cls;
                                synchronized (client) {
                                    cls = ev.isPreview()
                                        ? classifyMcpCall(client, "preview_checkout", Map.of("activityId", HOT_ACTIVITY_ID, "maxAmountCents", 50000, "expiresAt", expiryIso))
                                        : classifyMcpCall(client, "query_payment_refund", Map.of("authorizationId", agentAuthIds[ev.userSlot()]));
                                }
                                switch (cls) {
                                    case "OK" -> mcpOk.incrementAndGet();
                                    case "RATE_429" -> mcp429.incrementAndGet();
                                    case "CONC_503" -> mcp503.incrementAndGet();
                                    case "BIZ_ERR" -> mcpBizErr.incrementAndGet();
                                    case "TIMEOUT" -> mcpTimeout.incrementAndGet();
                                    default -> mcpProtoErr.incrementAndGet();
                                }
                            } finally {
                                mcpInflight.release();
                            }
                        });
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    allDispatchDone.countDown();
                }
            }, "m3-mcp-dispatch");

            Thread modelDispatcher = new Thread(() -> {
                try {
                    for (int i = 0; i < modelSeq.size(); i++) {
                        ModelEvent ev = modelSeq.get(i);
                        long targetNs = t0Ns + ev.offsetMs() * 1_000_000L;
                        sleepUntilNs(targetNs);
                        if (!modelInflight.tryAcquire(200, TimeUnit.MILLISECONDS)) {
                            modelUnsent.incrementAndGet();
                            continue;
                        }
                        final int turnIdx = i;
                        modelPool.submit(() -> {
                            try {
                                long uid = 20001L + ev.userSlot();
                                long deadlineMs = ev.modelCase() == ModelCase.DEADLINE_TIMEOUT ? 1200L : 8000L;
                                AssistantData.Claim claim = new AssistantData.Claim(
                                    UUID.randomUUID().toString(),
                                    "m3-sess-" + uid,
                                    uid,
                                    "推荐活动 CASE:" + ev.modelCase().name(),
                                    "m3-owner",
                                    "synthetic-slow",
                                    Instant.now().plusMillis(deadlineMs),
                                    new AssistantData.Checkpoint(),
                                    "m3-mod-" + roundNo + "-" + turnIdx
                                );
                                assistantRuntime.run(claim, new AssistantRuntime.Progress() {
                                    @Override public void save(AssistantData.Checkpoint cp) {}
                                    @Override public void step(AssistantData.Checkpoint cp, String tool, JsonNode args, JsonNode result, String outcome, long elapsed) {}
                                });
                                modelSlowOk.incrementAndGet();
                            } catch (Problem p) {
                                if ("AGENT_RATE_LIMITED".equals(p.code)) model429.incrementAndGet();
                                else if ("AGENT_CONCURRENCY_LIMITED".equals(p.code)) model503.incrementAndGet();
                                else if ("ASSISTANT_BUDGET_EXCEEDED".equals(p.code)) modelDeadlineTo.incrementAndGet();
                                else modelActiveErr.incrementAndGet();
                            } catch (Exception e) {
                                modelActiveErr.incrementAndGet();
                            } finally {
                                modelInflight.release();
                            }
                        });
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    allDispatchDone.countDown();
                }
            }, "m3-model-dispatch");

            tradeDispatcher.start();
            if (runInterference) {
                mcpDispatcher.start();
                modelDispatcher.start();
            }

            allDispatchDone.await(90, TimeUnit.SECONDS);
            tradePool.shutdown();
            mcpPool.shutdown();
            modelPool.shutdown();
            tradePool.awaitTermination(30, TimeUnit.SECONDS);
            mcpPool.awaitTermination(30, TimeUnit.SECONDS);
            modelPool.awaitTermination(30, TimeUnit.SECONDS);
            long sendPhaseElapsedMs = System.currentTimeMillis() - t0Ms;

            if (runInterference) {
                for (int u = 0; u < AGENT_USER_COUNT; u++) {
                    for (int c = 0; c < 2; c++) {
                        try { mcpClients[u][c].closeGracefully(); } catch (Exception ignored) {}
                    }
                }
            }

            // Bounded drain (up to 25s) until hot activity outbox & ACCEPTED requests finish
            long drainStart = System.currentTimeMillis();
            int residualAccepted = 0;
            int residualOutbox = 0;
            while (System.currentTimeMillis() - drainStart < 25_000L) {
                residualAccepted = db.queryForObject("SELECT COUNT(*) FROM ux_request WHERE activity_id=? AND state='ACCEPTED'", Integer.class, HOT_ACTIVITY_ID);
                residualOutbox = db.queryForObject("SELECT COUNT(*) FROM ux_outbox WHERE activity_id=? AND sent_at IS NULL", Integer.class, HOT_ACTIVITY_ID);
                if (residualAccepted == 0 && residualOutbox == 0) break;
                Thread.sleep(200);
            }
            long drainMs = System.currentTimeMillis() - drainStart;

            // Full per-round consistency reconciliation on HOT_ACTIVITY_ID
            int dbTotalReq = db.queryForObject("SELECT COUNT(*) FROM ux_request WHERE activity_id=?", Integer.class, HOT_ACTIVITY_ID);
            int dbSucceededReq = db.queryForObject("SELECT COUNT(*) FROM ux_request WHERE activity_id=? AND state='SUCCEEDED'", Integer.class, HOT_ACTIVITY_ID);
            int dbCreatedOrders = db.queryForObject("SELECT COUNT(*) FROM ux_order WHERE activity_id=?", Integer.class, HOT_ACTIVITY_ID);
            int dbPaidOrders = db.queryForObject("SELECT COUNT(*) FROM ux_order WHERE activity_id=? AND state='CONFIRMED'", Integer.class, HOT_ACTIVITY_ID);
            int dbActiveOrders = db.queryForObject("SELECT COUNT(*) FROM ux_order WHERE activity_id=? AND state IN ('PENDING_CONFIRM','CONFIRMED')", Integer.class, HOT_ACTIVITY_ID);
            int dbAvailable = db.queryForObject("SELECT available FROM ux_activity WHERE id=?", Integer.class, HOT_ACTIVITY_ID);
            int pendingResActions = db.queryForObject("SELECT COUNT(*) FROM ux_reservation_action WHERE applied_at IS NULL", Integer.class);
            int orphanCharges = db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge", Integer.class);
            int redisRem = reservations.remaining(HOT_ACTIVITY_ID);

            boolean inventoryEq = (dbAvailable + dbActiveOrders == HOT_CAPACITY);
            boolean ordersMatchAccepted = (dbCreatedOrders == tradeAccepted.get() && dbSucceededReq == tradeAccepted.get());
            boolean noResidual = (residualAccepted == 0 && residualOutbox == 0);
            boolean allConsistent = inventoryEq && ordersMatchAccepted && noResidual && orphanCharges == 0;

            // Extract Hikari acquire & activity lock wait telemetry
            Timer hikariAcquire = meters.find("hikaricp.connections.acquire").timer();
            double hikariAcquireMeanMs = hikariAcquire == null ? 0.0 : hikariAcquire.mean(TimeUnit.MILLISECONDS);
            double hikariAcquireMaxMs = hikariAcquire == null ? 0.0 : hikariAcquire.max(TimeUnit.MILLISECONDS);

            long[] latMs = tradeAcceptedLatNs.stream().mapToLong(ns -> ns / 1_000_000L).sorted().toArray();
            long[] lateArr = tradeSchedLateMs.stream().mapToLong(Long::longValue).sorted().toArray();
            double acceptRps = tradeAccepted.get() / (sendPhaseElapsedMs / 1000.0);
            double orderRps = dbCreatedOrders / ((sendPhaseElapsedMs + drainMs) / 1000.0);

            Map<String, Object> tradeStats = new LinkedHashMap<>();
            tradeStats.put("planned", TRADE_PLANNED);
            tradeStats.put("sent", tradeSent.get());
            tradeStats.put("unsent", tradeUnsent.get());
            tradeStats.put("accepted", tradeAccepted.get());
            tradeStats.put("ordered", dbCreatedOrders);
            tradeStats.put("confirmedPaid", dbPaidOrders);
            tradeStats.put("fullSuccessRate", (double) tradeAccepted.get() / TRADE_PLANNED);
            tradeStats.put("p50Ms", percentile(latMs, 50));
            tradeStats.put("p95Ms", percentile(latMs, 95));
            tradeStats.put("p99Ms", percentile(latMs, 99));
            tradeStats.put("acceptThroughputRps", round2(acceptRps));
            tradeStats.put("orderDeliveryThroughputRps", round2(orderRps));
            tradeStats.put("rejected429", tradeRej429.get());
            tradeStats.put("rejected503", tradeRej503.get());
            tradeStats.put("rejected4xxOther", tradeRej4xx.get());
            tradeStats.put("error5xx", tradeErr5xx.get());
            tradeStats.put("clientTimeout", tradeTimeout.get());
            tradeStats.put("scheduleLateCountGt10ms", Arrays.stream(lateArr).filter(v -> v > 10).count());
            tradeStats.put("scheduleLateP95Ms", percentile(lateArr, 95));
            tradeStats.put("hikariAcquireMeanMs", round2(hikariAcquireMeanMs));
            tradeStats.put("hikariAcquireMaxMs", round2(hikariAcquireMaxMs));

            Map<String, Object> mcpStats = new LinkedHashMap<>();
            mcpStats.put("planned", runInterference ? MCP_PLANNED : 0);
            mcpStats.put("ok", mcpOk.get());
            mcpStats.put("rateLimited429", mcp429.get());
            mcpStats.put("concurrencyLimited503", mcp503.get());
            mcpStats.put("toolBusinessError", mcpBizErr.get());
            mcpStats.put("protocolOrHttpError", mcpProtoErr.get());
            mcpStats.put("clientTimeout", mcpTimeout.get());
            mcpStats.put("unsent", mcpUnsent.get());

            Map<String, Object> modelStats = new LinkedHashMap<>();
            modelStats.put("planned", runInterference ? MODEL_PLANNED : 0);
            modelStats.put("slowSuccess", modelSlowOk.get());
            modelStats.put("rateLimited429", model429.get());
            modelStats.put("concurrencyLimited503", model503.get());
            modelStats.put("deadlineTimeout", modelDeadlineTo.get());
            modelStats.put("activeModelError", modelActiveErr.get());
            modelStats.put("unsent", modelUnsent.get());

            Map<String, Object> consistency = new LinkedHashMap<>();
            consistency.put("drainElapsedMs", drainMs);
            consistency.put("residualAccepted", residualAccepted);
            consistency.put("residualOutbox", residualOutbox);
            consistency.put("dbTotalRequests", dbTotalReq);
            consistency.put("dbSucceededRequests", dbSucceededReq);
            consistency.put("dbCreatedOrders", dbCreatedOrders);
            consistency.put("dbPaidOrders", dbPaidOrders);
            consistency.put("dbAvailable", dbAvailable);
            consistency.put("redisRemaining", redisRem);
            consistency.put("pendingReservationActions", pendingResActions);
            consistency.put("orphanCharges", orphanCharges);
            consistency.put("inventoryEquationPassed", inventoryEq);
            consistency.put("ordersMatchAccepted", ordersMatchAccepted);
            consistency.put("allPassed", allConsistent);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("round", roundNo);
            result.put("mode", mode);
            result.put("isolationEnabled", isolationEnabled);
            result.put("sendPhaseElapsedMs", sendPhaseElapsedMs);
            result.put("trade", tradeStats);
            result.put("mcp", mcpStats);
            result.put("model", modelStats);
            result.put("consistency", consistency);

            System.out.printf(
                "M3_ROUND_%d [%s] tradeAccepted=%d/%d p50=%dms p95=%dms p99=%dms rps=%.1f | mcpOk=%d mcp429=%d mcp503=%d | modOk=%d mod429=%d mod503=%d | consistent=%s%n",
                roundNo, mode, tradeAccepted.get(), TRADE_PLANNED,
                percentile(latMs, 50), percentile(latMs, 95), percentile(latMs, 99), acceptRps,
                mcpOk.get(), mcp429.get(), mcp503.get(),
                modelSlowOk.get(), model429.get(), model503.get(), allConsistent
            );
            return result;
        }
    }

    private String classifyMcpCall(McpSyncClient client, String tool, Map<String, Object> args) {
        try {
            McpSchema.CallToolResult res = client.callTool(new McpSchema.CallToolRequest(tool, args));
            if (!Boolean.TRUE.equals(res.isError())) {
                return "OK";
            }
            if (!res.content().isEmpty() && res.content().get(0) instanceof McpSchema.TextContent tc) {
                JsonNode err = JSON.readTree(tc.text());
                String code = err.path("error").asText("");
                int status = err.path("status").asInt(0);
                if ("AGENT_RATE_LIMITED".equals(code) || status == 429) return "RATE_429";
                if ("AGENT_CONCURRENCY_LIMITED".equals(code) || status == 503) return "CONC_503";
                return "BIZ_ERR";
            }
            return "BIZ_ERR";
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage());
            if (msg.contains("Timeout") || msg.contains("timed out")) return "TIMEOUT";
            return "PROTO_ERR";
        }
    }

    private static final String BENCH_AUTH_SECRET = "m3-bench-secret-0123456789-0123456789-0123456789";

    private int sendTradePost(
        HttpClient http, String baseUrl, long userId, String bearerToken, String csrf, String reqKey, long activityId
    ) throws Exception {
        String body = "{\"requestId\":\"" + reqKey + "\",\"activityId\":" + activityId + "}";
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/v2/requests"))
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + bearerToken)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        return resp.statusCode();
    }

    private void addUser(
        List<Object[]> accounts, List<Object[]> sessions,
        Map<Long, String> tokenMap, Map<Long, String> csrfMap,
        long uid, String uname, Timestamp now, Timestamp exp
    ) throws Exception {
        long expSec = Instant.now().getEpochSecond() + 3600;
        String payload = uid + ":user:" + expSec;
        javax.crypto.Mac hmac = javax.crypto.Mac.getInstance("HmacSHA256");
        hmac.init(new javax.crypto.spec.SecretKeySpec(BENCH_AUTH_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hmac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        String bearer = payload + "." + sig;
        accounts.add(new Object[]{ uid, uname, uname, "unused_hash", now });
        tokenMap.put(uid, bearer);
        csrfMap.put(uid, "unused");
    }

    private static void sleepUntilNs(long targetNs) throws InterruptedException {
        long rem = targetNs - System.nanoTime();
        if (rem <= 0) return;
        long ms = rem / 1_000_000L;
        int ns = (int) (rem % 1_000_000L);
        Thread.sleep(ms, ns);
    }

    private static long percentile(long[] sorted, int pct) {
        if (sorted.length == 0) return 0;
        int idx = (int) Math.ceil((pct / 100.0) * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> computeGroupMedian(List<Map<String, Object>> group) {
        var out = new LinkedHashMap<String, Object>();
        out.put("rounds", group.size());
        out.put("tradeAcceptedMedian", medianLong(group, "trade", "accepted"));
        out.put("tradeOrderedMedian", medianLong(group, "trade", "ordered"));
        out.put("tradeP50MsMedian", medianLong(group, "trade", "p50Ms"));
        out.put("tradeP95MsMedian", medianLong(group, "trade", "p95Ms"));
        out.put("tradeP99MsMedian", medianLong(group, "trade", "p99Ms"));
        out.put("tradeAcceptRpsMedian", medianDouble(group, "trade", "acceptThroughputRps"));
        out.put("hikariAcquireMeanMsMedian", medianDouble(group, "trade", "hikariAcquireMeanMs"));
        out.put("mcpOkMedian", medianLong(group, "mcp", "ok"));
        out.put("mcpRateLimited429Median", medianLong(group, "mcp", "rateLimited429"));
        out.put("mcpConcurrency503Median", medianLong(group, "mcp", "concurrencyLimited503"));
        out.put("modelSlowOkMedian", medianLong(group, "model", "slowSuccess"));
        out.put("modelRateLimited429Median", medianLong(group, "model", "rateLimited429"));
        out.put("modelConcurrency503Median", medianLong(group, "model", "concurrencyLimited503"));
        return out;
    }

    @SuppressWarnings("unchecked")
    private long medianLong(List<Map<String, Object>> group, String section, String key) {
        long[] vals = group.stream().mapToLong(r -> ((Number) ((Map<String, Object>) r.get(section)).get(key)).longValue()).sorted().toArray();
        return vals[vals.length / 2];
    }

    @SuppressWarnings("unchecked")
    private double medianDouble(List<Map<String, Object>> group, String section, String key) {
        double[] vals = group.stream().mapToDouble(r -> ((Number) ((Map<String, Object>) r.get(section)).get(key)).doubleValue()).sorted().toArray();
        return vals[vals.length / 2];
    }

    @SuppressWarnings("unchecked")
    private void appendCsvRow(StringBuilder sb, Map<String, Object> r) {
        Map<String, Object> t = (Map<String, Object>) r.get("trade");
        Map<String, Object> m = (Map<String, Object>) r.get("mcp");
        Map<String, Object> mod = (Map<String, Object>) r.get("model");
        Map<String, Object> c = (Map<String, Object>) r.get("consistency");
        sb.append(r.get("round")).append(',').append(r.get("mode")).append(',')
            .append(t.get("planned")).append(',').append(t.get("sent")).append(',').append(t.get("unsent")).append(',')
            .append(t.get("accepted")).append(',').append(t.get("ordered")).append(',').append(t.get("confirmedPaid")).append(',')
            .append(String.format("%.4f", ((Number) t.get("fullSuccessRate")).doubleValue())).append(',')
            .append(t.get("p50Ms")).append(',').append(t.get("p95Ms")).append(',').append(t.get("p99Ms")).append(',')
            .append(t.get("acceptThroughputRps")).append(',').append(t.get("orderDeliveryThroughputRps")).append(',')
            .append(t.get("error5xx")).append(',').append(t.get("rejected429")).append(',').append(t.get("rejected503")).append(',')
            .append(t.get("clientTimeout")).append(',').append(t.get("scheduleLateP95Ms")).append(',')
            .append(m.get("planned")).append(',').append(m.get("ok")).append(',').append(m.get("rateLimited429")).append(',')
            .append(m.get("concurrencyLimited503")).append(',').append(m.get("toolBusinessError")).append(',')
            .append(m.get("protocolOrHttpError")).append(',').append(m.get("clientTimeout")).append(',').append(m.get("unsent")).append(',')
            .append(mod.get("planned")).append(',').append(mod.get("slowSuccess")).append(',').append(mod.get("rateLimited429")).append(',')
            .append(mod.get("concurrencyLimited503")).append(',').append(mod.get("deadlineTimeout")).append(',')
            .append(mod.get("activeModelError")).append(',').append(mod.get("unsent")).append(',')
            .append(c.get("drainElapsedMs")).append(',').append(c.get("residualAccepted")).append(',')
            .append(c.get("allPassed")).append('\n');
    }
}
