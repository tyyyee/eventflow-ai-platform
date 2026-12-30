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
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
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
 * M3 Formal Mixed-Traffic Isolation Benchmark (Round 2 — C-R1, C-R2, C-R3 fixed).
 * Runs against REAL MySQL 8.0.31, REAL Redis, REAL RocketMQ 5.3.2, and REAL embedded Tomcat + official MCP Java SDK.
 *
 * Methodology fixes over Round 1 (678d88e):
 * - C-R1: Separate warmup drain before formal window; bounded drain waits for hot-activity ACCEPTED=0,
 *   Outbox unsent=0, AND ux_reservation_action applied_at IS NULL=0; per-request terminal reconciliation
 *   + Redis remaining == DB available included in allPassed.
 * - C-R2: Single monotonic clock t0Ns; records planned, actualSend, permitWait, requestLatency,
 *   planToResponse, and inWindow (<=30s) per request (saved to redacted CSV); trade throughput and
 *   drain timer are measured strictly independently of MCP/model pool shutdown and client close;
 *   checks awaitTermination return values explicitly.
 * - C-R3: Aligns each formal 30s window strictly inside ONE natural minute bucket (sec <= 15 at start)
 *   so AgentIsolationGuard per-minute windows never straddle a :00 boundary; records exact bucket IDs;
 *   reports both pooled total and round-median rejection rates with exact arithmetic.
 */
@EnabledIfEnvironmentVariable(named = "M3_BENCH", matches = "true")
class M3MixedTrafficBenchmarkTest {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final String BENCH_AUTH_SECRET = "m3-bench-secret-0123456789-0123456789-0123456789";

    private static final int DURATION_SEC = 30;
    private static final int TRADE_RPS = 40;
    private static final int TRADE_PLANNED = TRADE_RPS * DURATION_SEC;
    private static final int TRADE_INFLIGHT_CAP = 16;
    private static final int MCP_RPS = 60;
    private static final int MCP_PLANNED = MCP_RPS * DURATION_SEC;
    private static final int MCP_INFLIGHT_CAP = 32;
    private static final int MODEL_RPS = 8;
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
    record TradeSample(
        int seq, long plannedMs, long actualSendMs, long responseMs,
        long permitWaitMs, long reqLatMs, long planToRespMs,
        boolean inWindow, int httpStatus, String outcome
    ) {}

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
            "../docs/verification/2026-12-29-agent-authorized-commerce/m3-raw-r2"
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

        // Step 0: Standalone C2 calibration round to validate clock, minute bucket, reservation actions, and per-request checks
        Map<String, Object> c2Calibration = executeRound(
            0, "C2", mysqlHost, mysqlPort, "m3_cal_" + runId, dbUser, dbPass,
            redisPort, redisPass, redisDb, rmqNamesrv, runId, mcpSequence, modelSequence
        );
        Files.writeString(evidenceDir().resolve("c2-calibration-round.json"), JSON.writeValueAsString(c2Calibration), StandardCharsets.UTF_8);
        assertTrue((Boolean) ((Map<?, ?>) c2Calibration.get("consistency")).get("allPassed"),
            "C2 calibration round failed consistency: " + c2Calibration.get("consistency"));
        assertTrue((Boolean) ((Map<?, ?>) c2Calibration.get("window")).get("singleMinuteBucket"),
            "C2 calibration round must stay inside a single natural minute bucket");
        assertTrue(((Number) ((Map<?, ?>) c2Calibration.get("mcp")).get("rateLimited429")).intValue() > 0,
            "C2 calibration round must record MCP 429 rejections");
        assertTrue(((Number) ((Map<?, ?>) c2Calibration.get("model")).get("concurrencyLimited503")).intValue() > 0,
            "C2 calibration round must record Model 503 rejections");
        Thread.sleep(1500);

        // Step 1: Formal 9 rounds in balanced order: C0,C1,C2 -> C1,C2,C0 -> C2,C0,C1
        List<Map<String, Object>> allRounds = new ArrayList<>();
        StringBuilder csv = new StringBuilder();
        csv.append("round,mode,single_min_bucket,trade_planned,trade_sent,trade_unsent,trade_accepted,trade_in_30s,trade_after_30s,trade_ordered,trade_paid,trade_full_success_rate,trade_req_p50_ms,trade_req_p95_ms,trade_req_p99_ms,trade_p2r_p95_ms,trade_permit_wait_p95_ms,trade_sched_late_p95_ms,trade_window_rps,trade_phase_rps,trade_err5xx,trade_rej429,trade_rej503,trade_timeout,mcp_planned,mcp_ok,mcp_429,mcp_503,mcp_rej_rate,mcp_unsent,model_planned,model_slow_ok,model_429,model_503,model_rej_rate,model_deadline_to,model_active_err,model_unsent,drain_ms,drain_res_acc,drain_res_outbox,drain_res_actions,redis_rem,db_avail,consistent\n");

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
            assertTrue((Boolean) ((Map<?, ?>) roundResult.get("consistency")).get("allPassed"),
                "Round " + roundNo + " (" + mode + ") failed consistency check: " + roundResult.get("consistency"));
            Thread.sleep(1500);
        }

        Map<String, Object> medians = new LinkedHashMap<>();
        for (String m : List.of("C0", "C1", "C2")) {
            List<Map<String, Object>> group = allRounds.stream().filter(r -> m.equals(r.get("mode"))).toList();
            medians.put(m, computeGroupSummary(group));
        }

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
        frozen.put("minuteBucketAligned", true);
        frozen.put("modelLoadSource", "SYNTHETIC_SLOW_MODEL_STUB (direct AssistantRuntime, not HTTP session, not real external LLM)");

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("runId", runId);
        summary.put("methodologyVersion", "M3-R2 (C-R1, C-R2, C-R3 fixed)");
        summary.put("order", BALANCED_ORDER);
        summary.put("frozenParams", frozen);
        summary.put("c2Calibration", c2Calibration);
        summary.put("groupSummaries", medians);
        summary.put("rounds", allRounds);

        Files.writeString(evidenceDir().resolve("mixed-traffic-summary.json"), JSON.writeValueAsString(summary), StandardCharsets.UTF_8);
        Files.writeString(evidenceDir().resolve("mixed-traffic-rounds.csv"), csv.toString(), StandardCharsets.UTF_8);
        System.out.println("M3_R2_BENCHMARK_COMPLETED runId=" + runId + " rounds=9");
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
                "--upgrade.auth-secret=" + BENCH_AUTH_SECRET,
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

    /**
     * C-R3: Aligns start of the formal 30s window so sec-of-minute <= 15,
     * guaranteeing the entire 30s window stays strictly inside a single natural minute bucket.
     */
    private static void alignInsideSingleMinuteBucket() throws InterruptedException {
        while (true) {
            long nowMs = System.currentTimeMillis();
            long secInMin = (nowMs / 1000L) % 60L;
            if (secInMin <= 15L) {
                return;
            }
            long waitMs = (60L - secInMin) * 1000L - (nowMs % 1000L) + 150L;
            Thread.sleep(Math.min(waitMs, 5000L));
        }
    }

    private Map<String, Object> executeRound(
        int roundNo, String mode, String mysqlHost, int mysqlPort, String dbName, String dbUser, String dbPass,
        String redisPort, String redisPass, String redisDb, String rmqNamesrv, String runId,
        List<McpEvent> mcpSeq, List<ModelEvent> modelSeq
    ) throws Exception {
        boolean isolationEnabled = !"C1".equals(mode);
        boolean runInterference = !"C0".equals(mode);
        String topicPrefix = "m3r2-" + runId + "-r" + roundNo;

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

            List<Object[]> accounts = new ArrayList<>(1308);
            Map<Long, String> userToken = new LinkedHashMap<>();
            Timestamp tsNow = Timestamp.from(now);
            for (long u = 9001; u <= 9100; u++) addUser(accounts, userToken, u, "w_" + u, tsNow);
            for (long u = 10001; u <= 10000 + TRADE_PLANNED; u++) addUser(accounts, userToken, u, "t_" + u, tsNow);
            for (long u = 20001; u <= 20000 + AGENT_USER_COUNT; u++) addUser(accounts, userToken, u, "a_" + u, tsNow);
            db.batchUpdate("INSERT INTO ux_account(id,username,display_name,password_hash,created_at) VALUES(?,?,?,?,?)", accounts);

            String[] agentAuthIds = new String[AGENT_USER_COUNT];
            for (int i = 0; i < AGENT_USER_COUNT; i++) {
                long uid = 20001L + i;
                var d = mandates.createDraft(uid, "m3r2-seed-" + roundNo + "-" + i, 9003L, 50000, now.plus(12, ChronoUnit.HOURS));
                agentAuthIds[i] = d.id();
            }

            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

            // Warmup on separate activity 9001 (60 requests) and drain warmup completely BEFORE formal window (C-R1)
            for (int i = 0; i < 60; i++) {
                long wu = 9001L + i;
                int wCode = sendTradePost(http, baseUrl, userToken.get(wu), "warm-" + roundNo + "-" + i, WARMUP_ACTIVITY_ID);
                if (i == 0) {
                    assertTrue(wCode == 202 || wCode == 200, "Warmup POST /v2/requests must be 202/200, got " + wCode);
                }
            }
            long warmDrainStart = System.currentTimeMillis();
            while (System.currentTimeMillis() - warmDrainStart < 15_000L) {
                int wAcc = db.queryForObject("SELECT COUNT(*) FROM ux_request WHERE activity_id=? AND state='ACCEPTED'", Integer.class, WARMUP_ACTIVITY_ID);
                int wAct = db.queryForObject(
                    "SELECT COUNT(*) FROM ux_reservation_action a JOIN ux_request r ON r.id=a.request_id WHERE r.activity_id=? AND a.applied_at IS NULL",
                    Integer.class, WARMUP_ACTIVITY_ID
                );
                if (wAcc == 0 && wAct == 0) break;
                reservations.drainActions();
                Thread.sleep(100);
            }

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

            // C-R3: Align start of formal 30s window strictly inside a single natural minute bucket
            alignInsideSingleMinuteBucket();
            long startEpochSec = Instant.now().getEpochSecond();
            long startMinuteBucket = startEpochSec / 60L;

            AtomicInteger tradeSent = new AtomicInteger();
            AtomicInteger tradeUnsent = new AtomicInteger();
            AtomicInteger tradeAccepted = new AtomicInteger();
            AtomicInteger tradeAcceptedInWindow = new AtomicInteger();
            AtomicInteger tradeAcceptedAfterWindow = new AtomicInteger();
            AtomicInteger tradeRej429 = new AtomicInteger();
            AtomicInteger tradeRej503 = new AtomicInteger();
            AtomicInteger tradeRej4xx = new AtomicInteger();
            AtomicInteger tradeErr5xx = new AtomicInteger();
            AtomicInteger tradeTimeout = new AtomicInteger();
            ConcurrentLinkedQueue<TradeSample> tradeSamples = new ConcurrentLinkedQueue<>();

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

            final long t0Ns = System.nanoTime();
            final long windowEndNs = t0Ns + DURATION_SEC * 1_000_000_000L;
            CountDownLatch tradeDispatchDone = new CountDownLatch(1);
            CountDownLatch interferenceDispatchDone = new CountDownLatch(runInterference ? 2 : 0);

            Thread tradeDispatcher = new Thread(() -> {
                try {
                    for (int i = 0; i < TRADE_PLANNED; i++) {
                        long plannedOffsetNs = (i * 1_000_000_000L) / TRADE_RPS;
                        long targetNs = t0Ns + plannedOffsetNs;
                        sleepUntilNs(targetNs);
                        long acqStartNs = System.nanoTime();
                        if (!tradeInflight.tryAcquire(500, TimeUnit.MILLISECONDS)) {
                            tradeUnsent.incrementAndGet();
                            tradeSamples.add(new TradeSample(
                                i, plannedOffsetNs / 1_000_000L, -1, -1, 500, -1, -1, false, 0, "UNSENT"
                            ));
                            continue;
                        }
                        final int idx = i;
                        final long plannedMs = plannedOffsetNs / 1_000_000L;
                        tradeSent.incrementAndGet();
                        tradePool.submit(() -> {
                            long sendStartNs = System.nanoTime();
                            long permitWaitMs = Math.max(0L, (sendStartNs - acqStartNs) / 1_000_000L);
                            long actualSendMs = Math.max(0L, (sendStartNs - t0Ns) / 1_000_000L);
                            try {
                                long uid = 10001L + idx;
                                String key = "m3r2-r" + roundNo + "-u" + uid;
                                int code = sendTradePost(http, baseUrl, userToken.get(uid), key, HOT_ACTIVITY_ID);
                                long respEndNs = System.nanoTime();
                                long reqLatMs = (respEndNs - sendStartNs) / 1_000_000L;
                                long p2rMs = Math.max(0L, (respEndNs - targetNs) / 1_000_000L);
                                long respOffsetMs = (respEndNs - t0Ns) / 1_000_000L;
                                boolean inWin = respEndNs <= windowEndNs;
                                String out;
                                if (code == 202 || code == 200) {
                                    tradeAccepted.incrementAndGet();
                                    if (inWin) tradeAcceptedInWindow.incrementAndGet();
                                    else tradeAcceptedAfterWindow.incrementAndGet();
                                    out = "ACCEPTED";
                                } else if (code == 429) { tradeRej429.incrementAndGet(); out = "REJ_429"; }
                                else if (code == 503) { tradeRej503.incrementAndGet(); out = "REJ_503"; }
                                else if (code >= 400 && code < 500) { tradeRej4xx.incrementAndGet(); out = "REJ_4XX"; }
                                else { tradeErr5xx.incrementAndGet(); out = "ERR_5XX"; }
                                tradeSamples.add(new TradeSample(idx, plannedMs, actualSendMs, respOffsetMs, permitWaitMs, reqLatMs, p2rMs, inWin, code, out));
                            } catch (Exception e) {
                                long respEndNs = System.nanoTime();
                                tradeTimeout.incrementAndGet();
                                tradeSamples.add(new TradeSample(
                                    idx, plannedMs, actualSendMs, (respEndNs - t0Ns) / 1_000_000L, permitWaitMs,
                                    (respEndNs - sendStartNs) / 1_000_000L, Math.max(0L, (respEndNs - targetNs) / 1_000_000L),
                                    respEndNs <= windowEndNs, 0, "TIMEOUT"
                                ));
                            } finally {
                                tradeInflight.release();
                            }
                        });
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    tradeDispatchDone.countDown();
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
                    interferenceDispatchDone.countDown();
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
                                    "m3r2-sess-" + uid,
                                    uid,
                                    "推荐活动 CASE:" + ev.modelCase().name(),
                                    "m3-owner",
                                    "synthetic-slow",
                                    Instant.now().plusMillis(deadlineMs),
                                    new AssistantData.Checkpoint(),
                                    "m3r2-mod-" + roundNo + "-" + turnIdx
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
                    interferenceDispatchDone.countDown();
                }
            }, "m3-model-dispatch");

            tradeDispatcher.start();
            if (runInterference) {
                mcpDispatcher.start();
                modelDispatcher.start();
            }

            // C-R2: Measure trade completion & drain clock STRICTLY independently of MCP/model pool tail!
            assertTrue(tradeDispatchDone.await(60, TimeUnit.SECONDS), "tradeDispatcher timed out");
            tradePool.shutdown();
            assertTrue(tradePool.awaitTermination(30, TimeUnit.SECONDS), "tradePool failed to terminate cleanly");
            long tradeDoneNs = System.nanoTime();
            long endEpochSec = Instant.now().getEpochSecond();
            long endMinuteBucket = endEpochSec / 60L;

            // Start drain clock IMMEDIATELY upon trade completion (BEFORE waiting for MCP/model cleanup!)
            long drainStartNs = tradeDoneNs;
            int preDrainAccepted = db.queryForObject("SELECT COUNT(*) FROM ux_request WHERE activity_id=? AND state='ACCEPTED'", Integer.class, HOT_ACTIVITY_ID);
            int preDrainOutbox = db.queryForObject("SELECT COUNT(*) FROM ux_outbox WHERE activity_id=? AND sent_at IS NULL", Integer.class, HOT_ACTIVITY_ID);
            int preDrainActions = db.queryForObject(
                "SELECT COUNT(*) FROM ux_reservation_action a JOIN ux_request r ON r.id=a.request_id WHERE r.activity_id=? AND a.applied_at IS NULL",
                Integer.class, HOT_ACTIVITY_ID
            );

            int residualAccepted = preDrainAccepted;
            int residualOutbox = preDrainOutbox;
            int residualActions = preDrainActions;
            while ((System.nanoTime() - drainStartNs) < 30_000_000_000L) {
                residualAccepted = db.queryForObject("SELECT COUNT(*) FROM ux_request WHERE activity_id=? AND state='ACCEPTED'", Integer.class, HOT_ACTIVITY_ID);
                residualOutbox = db.queryForObject("SELECT COUNT(*) FROM ux_outbox WHERE activity_id=? AND sent_at IS NULL", Integer.class, HOT_ACTIVITY_ID);
                residualActions = db.queryForObject(
                    "SELECT COUNT(*) FROM ux_reservation_action a JOIN ux_request r ON r.id=a.request_id WHERE r.activity_id=? AND a.applied_at IS NULL",
                    Integer.class, HOT_ACTIVITY_ID
                );
                if (residualAccepted == 0 && residualOutbox == 0 && residualActions == 0) break;
                if (residualActions > 0) {
                    reservations.drainActions();
                }
                Thread.sleep(100);
            }
            long drainMs = (System.nanoTime() - drainStartNs) / 1_000_000L;

            // Now cleanly finish interference pools & close MCP clients (after drain clock already stopped)
            assertTrue(interferenceDispatchDone.await(60, TimeUnit.SECONDS), "interference dispatch timed out");
            mcpPool.shutdown();
            modelPool.shutdown();
            assertTrue(mcpPool.awaitTermination(30, TimeUnit.SECONDS), "mcpPool failed to terminate cleanly");
            assertTrue(modelPool.awaitTermination(30, TimeUnit.SECONDS), "modelPool failed to terminate cleanly");
            if (runInterference) {
                for (int u = 0; u < AGENT_USER_COUNT; u++) {
                    for (int c = 0; c < 2; c++) {
                        try { mcpClients[u][c].closeGracefully(); } catch (Exception ignored) {}
                    }
                }
            }

            // C-R1: Full per-request terminal reconciliation on HOT_ACTIVITY_ID (request -> order -> reservation_action -> Redis)
            int dbTotalReq = db.queryForObject("SELECT COUNT(*) FROM ux_request WHERE activity_id=?", Integer.class, HOT_ACTIVITY_ID);
            int dbSucceededReq = db.queryForObject("SELECT COUNT(*) FROM ux_request WHERE activity_id=? AND state='SUCCEEDED'", Integer.class, HOT_ACTIVITY_ID);
            int dbCreatedOrders = db.queryForObject("SELECT COUNT(*) FROM ux_order WHERE activity_id=?", Integer.class, HOT_ACTIVITY_ID);
            int dbPaidOrders = db.queryForObject("SELECT COUNT(*) FROM ux_order WHERE activity_id=? AND state='CONFIRMED'", Integer.class, HOT_ACTIVITY_ID);
            int dbActiveOrders = db.queryForObject("SELECT COUNT(*) FROM ux_order WHERE activity_id=? AND state IN ('PENDING_CONFIRM','CONFIRMED')", Integer.class, HOT_ACTIVITY_ID);
            int dbAvailable = db.queryForObject("SELECT available FROM ux_activity WHERE id=?", Integer.class, HOT_ACTIVITY_ID);
            int perReqMissingOrders = db.queryForObject(
                "SELECT COUNT(*) FROM ux_request r LEFT JOIN ux_order o ON o.request_id=r.id WHERE r.activity_id=? AND r.state='SUCCEEDED' AND o.id IS NULL",
                Integer.class, HOT_ACTIVITY_ID
            );
            int totalPendingActionsAll = db.queryForObject("SELECT COUNT(*) FROM ux_reservation_action WHERE applied_at IS NULL", Integer.class);
            int orphanCharges = db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge", Integer.class);
            int redisRem = reservations.remaining(HOT_ACTIVITY_ID);

            boolean inventoryEq = (dbAvailable + dbActiveOrders == HOT_CAPACITY);
            boolean ordersMatchAccepted = (dbCreatedOrders == tradeAccepted.get() && dbSucceededReq == tradeAccepted.get() && perReqMissingOrders == 0);
            boolean redisMatchesDb = (redisRem == dbAvailable);
            boolean noResiduals = (residualAccepted == 0 && residualOutbox == 0 && residualActions == 0 && totalPendingActionsAll == 0);
            boolean allConsistent = inventoryEq && ordersMatchAccepted && redisMatchesDb && noResiduals && orphanCharges == 0;

            // Save per-request redacted timing CSV (C-R2)
            List<TradeSample> sortedSamples = new ArrayList<>(tradeSamples);
            sortedSamples.sort(Comparator.comparingInt(TradeSample::seq));
            StringBuilder sampleCsv = new StringBuilder("seq,planned_ms,actual_send_ms,response_ms,permit_wait_ms,req_lat_ms,plan_to_resp_ms,in_window,http_status,outcome\n");
            for (TradeSample s : sortedSamples) {
                sampleCsv.append(s.seq()).append(',').append(s.plannedMs()).append(',').append(s.actualSendMs()).append(',')
                    .append(s.responseMs()).append(',').append(s.permitWaitMs()).append(',').append(s.reqLatMs()).append(',')
                    .append(s.planToRespMs()).append(',').append(s.inWindow()).append(',').append(s.httpStatus()).append(',')
                    .append(s.outcome()).append('\n');
            }
            String sampleFile = (roundNo == 0 ? "c2-calibration" : ("round-" + roundNo + "-" + mode)) + "-trade-samples.csv";
            Files.writeString(evidenceDir().resolve(sampleFile), sampleCsv.toString(), StandardCharsets.UTF_8);

            long[] reqLatArr = sortedSamples.stream().filter(s -> "ACCEPTED".equals(s.outcome())).mapToLong(TradeSample::reqLatMs).sorted().toArray();
            long[] p2rArr = sortedSamples.stream().filter(s -> "ACCEPTED".equals(s.outcome())).mapToLong(TradeSample::planToRespMs).sorted().toArray();
            long[] permitArr = sortedSamples.stream().filter(s -> !"UNSENT".equals(s.outcome())).mapToLong(TradeSample::permitWaitMs).sorted().toArray();
            long[] lateArr = sortedSamples.stream().filter(s -> !"UNSENT".equals(s.outcome())).mapToLong(s -> Math.max(0L, s.actualSendMs() - s.plannedMs())).sorted().toArray();

            long tradePhaseElapsedMs = (tradeDoneNs - t0Ns) / 1_000_000L;
            double windowRps = tradeAcceptedInWindow.get() / (double) DURATION_SEC;
            double tradePhaseRps = tradeAccepted.get() / (tradePhaseElapsedMs / 1000.0);

            Timer hikariAcquire = meters.find("hikaricp.connections.acquire").timer();
            double hikariAcquireMeanMs = hikariAcquire == null ? 0.0 : hikariAcquire.mean(TimeUnit.MILLISECONDS);
            double hikariAcquireMaxMs = hikariAcquire == null ? 0.0 : hikariAcquire.max(TimeUnit.MILLISECONDS);

            double mcpRejRate = runInterference ? (mcp429.get() + mcp503.get()) / (double) MCP_PLANNED : 0.0;
            double modelRejRate = runInterference ? (model429.get() + model503.get()) / (double) MODEL_PLANNED : 0.0;

            Map<String, Object> windowInfo = new LinkedHashMap<>();
            windowInfo.put("startEpochSec", startEpochSec);
            windowInfo.put("endEpochSec", endEpochSec);
            windowInfo.put("startMinuteBucket", startMinuteBucket);
            windowInfo.put("endMinuteBucket", endMinuteBucket);
            windowInfo.put("singleMinuteBucket", startMinuteBucket == endMinuteBucket);
            windowInfo.put("tradePhaseElapsedMs", tradePhaseElapsedMs);

            Map<String, Object> tradeStats = new LinkedHashMap<>();
            tradeStats.put("planned", TRADE_PLANNED);
            tradeStats.put("sent", tradeSent.get());
            tradeStats.put("unsent", tradeUnsent.get());
            tradeStats.put("accepted", tradeAccepted.get());
            tradeStats.put("acceptedIn30sWindow", tradeAcceptedInWindow.get());
            tradeStats.put("acceptedAfter30sWindow", tradeAcceptedAfterWindow.get());
            tradeStats.put("ordered", dbCreatedOrders);
            tradeStats.put("confirmedPaid", dbPaidOrders);
            tradeStats.put("fullSuccessRate", round4((double) tradeAccepted.get() / TRADE_PLANNED));
            tradeStats.put("reqLatencyP50Ms", percentile(reqLatArr, 50));
            tradeStats.put("reqLatencyP95Ms", percentile(reqLatArr, 95));
            tradeStats.put("reqLatencyP99Ms", percentile(reqLatArr, 99));
            tradeStats.put("planToRespP50Ms", percentile(p2rArr, 50));
            tradeStats.put("planToRespP95Ms", percentile(p2rArr, 95));
            tradeStats.put("planToRespP99Ms", percentile(p2rArr, 99));
            tradeStats.put("permitWaitP95Ms", percentile(permitArr, 95));
            tradeStats.put("scheduleLateP95Ms", percentile(lateArr, 95));
            tradeStats.put("windowAcceptRps", round2(windowRps));
            tradeStats.put("tradePhaseAcceptRps", round2(tradePhaseRps));
            tradeStats.put("rejected429", tradeRej429.get());
            tradeStats.put("rejected503", tradeRej503.get());
            tradeStats.put("rejected4xxOther", tradeRej4xx.get());
            tradeStats.put("error5xx", tradeErr5xx.get());
            tradeStats.put("clientTimeout", tradeTimeout.get());
            tradeStats.put("hikariAcquireMeanMs", round2(hikariAcquireMeanMs));
            tradeStats.put("hikariAcquireMaxMs", round2(hikariAcquireMaxMs));
            tradeStats.put("samplesCsv", sampleFile);

            Map<String, Object> mcpStats = new LinkedHashMap<>();
            mcpStats.put("planned", runInterference ? MCP_PLANNED : 0);
            mcpStats.put("ok", mcpOk.get());
            mcpStats.put("rateLimited429", mcp429.get());
            mcpStats.put("concurrencyLimited503", mcp503.get());
            mcpStats.put("rejectionRate", round4(mcpRejRate));
            mcpStats.put("toolBusinessError", mcpBizErr.get());
            mcpStats.put("protocolOrHttpError", mcpProtoErr.get());
            mcpStats.put("clientTimeout", mcpTimeout.get());
            mcpStats.put("unsent", mcpUnsent.get());

            Map<String, Object> modelStats = new LinkedHashMap<>();
            modelStats.put("planned", runInterference ? MODEL_PLANNED : 0);
            modelStats.put("slowSuccess", modelSlowOk.get());
            modelStats.put("rateLimited429", model429.get());
            modelStats.put("concurrencyLimited503", model503.get());
            modelStats.put("rejectionRate", round4(modelRejRate));
            modelStats.put("deadlineTimeout", modelDeadlineTo.get());
            modelStats.put("activeModelError", modelActiveErr.get());
            modelStats.put("unsent", modelUnsent.get());

            Map<String, Object> consistency = new LinkedHashMap<>();
            consistency.put("preDrainAccepted", preDrainAccepted);
            consistency.put("preDrainOutbox", preDrainOutbox);
            consistency.put("preDrainActions", preDrainActions);
            consistency.put("drainElapsedMs", drainMs);
            consistency.put("residualAccepted", residualAccepted);
            consistency.put("residualOutbox", residualOutbox);
            consistency.put("residualHotActions", residualActions);
            consistency.put("residualAllActions", totalPendingActionsAll);
            consistency.put("dbTotalRequests", dbTotalReq);
            consistency.put("dbSucceededRequests", dbSucceededReq);
            consistency.put("dbCreatedOrders", dbCreatedOrders);
            consistency.put("dbPaidOrders", dbPaidOrders);
            consistency.put("perRequestMissingOrders", perReqMissingOrders);
            consistency.put("dbAvailable", dbAvailable);
            consistency.put("redisRemaining", redisRem);
            consistency.put("orphanCharges", orphanCharges);
            consistency.put("inventoryEquationPassed", inventoryEq);
            consistency.put("ordersMatchAccepted", ordersMatchAccepted);
            consistency.put("redisMatchesDbAvailable", redisMatchesDb);
            consistency.put("noResiduals", noResiduals);
            consistency.put("allPassed", allConsistent);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("round", roundNo);
            result.put("mode", mode);
            result.put("isolationEnabled", isolationEnabled);
            result.put("window", windowInfo);
            result.put("trade", tradeStats);
            result.put("mcp", mcpStats);
            result.put("model", modelStats);
            result.put("consistency", consistency);

            System.out.printf(
                "M3R2_ROUND_%d [%s] singleMin=%s acc=%d(in30s=%d) reqP50/95/99=%d/%d/%dms p2rP95=%dms winRps=%.2f drain=%dms resAct=%d | mcpOk=%d rej=%d(%.2f%%) | modOk=%d rej=%d(%.2f%%) | consistent=%s%n",
                roundNo, mode, (startMinuteBucket == endMinuteBucket),
                tradeAccepted.get(), tradeAcceptedInWindow.get(),
                percentile(reqLatArr, 50), percentile(reqLatArr, 95), percentile(reqLatArr, 99),
                percentile(p2rArr, 95), windowRps, drainMs, residualActions,
                mcpOk.get(), mcp429.get() + mcp503.get(), mcpRejRate * 100.0,
                modelSlowOk.get(), model429.get() + model503.get(), modelRejRate * 100.0,
                allConsistent
            );
            return result;
        }
    }

    private String classifyMcpCall(McpSyncClient client, String tool, Map<String, Object> args) {
        try {
            McpSchema.CallToolResult res = client.callTool(new McpSchema.CallToolRequest(tool, args));
            if (!Boolean.TRUE.equals(res.isError())) return "OK";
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

    private int sendTradePost(HttpClient http, String baseUrl, String bearerToken, String reqKey, long activityId) throws Exception {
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

    private void addUser(List<Object[]> accounts, Map<Long, String> tokenMap, long uid, String uname, Timestamp now) throws Exception {
        long expSec = Instant.now().getEpochSecond() + 3600;
        String payload = uid + ":user:" + expSec;
        Mac hmac = Mac.getInstance("HmacSHA256");
        hmac.init(new SecretKeySpec(BENCH_AUTH_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding().encodeToString(hmac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        accounts.add(new Object[]{ uid, uname, uname, "unused_hash", now });
        tokenMap.put(uid, payload + "." + sig);
    }

    private static void sleepUntilNs(long targetNs) throws InterruptedException {
        long rem = targetNs - System.nanoTime();
        if (rem <= 0) return;
        Thread.sleep(rem / 1_000_000L, (int) (rem % 1_000_000L));
    }

    private static long percentile(long[] sorted, int pct) {
        if (sorted.length == 0) return 0;
        int idx = (int) Math.ceil((pct / 100.0) * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
    }

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private static double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }

    @SuppressWarnings("unchecked")
    private Map<String, Object> computeGroupSummary(List<Map<String, Object>> group) {
        var out = new LinkedHashMap<String, Object>();
        out.put("rounds", group.size());
        out.put("tradeAcceptedMedian", medianLong(group, "trade", "accepted"));
        out.put("tradeIn30sMedian", medianLong(group, "trade", "acceptedIn30sWindow"));
        out.put("tradeReqP50MsMedian", medianLong(group, "trade", "reqLatencyP50Ms"));
        out.put("tradeReqP95MsMedian", medianLong(group, "trade", "reqLatencyP95Ms"));
        out.put("tradeReqP99MsMedian", medianLong(group, "trade", "reqLatencyP99Ms"));
        out.put("tradePlanToRespP95MsMedian", medianLong(group, "trade", "planToRespP95Ms"));
        out.put("tradeWindowRpsMedian", medianDouble(group, "trade", "windowAcceptRps"));
        out.put("tradePhaseRpsMedian", medianDouble(group, "trade", "tradePhaseAcceptRps"));
        out.put("drainElapsedMsMedian", medianLong(group, "consistency", "drainElapsedMs"));
        out.put("hikariAcquireMeanMsMedian", medianDouble(group, "trade", "hikariAcquireMeanMs"));

        long mcpPlanSum = sumLong(group, "mcp", "planned");
        long mcpRejSum = sumLong(group, "mcp", "rateLimited429") + sumLong(group, "mcp", "concurrencyLimited503");
        long modPlanSum = sumLong(group, "model", "planned");
        long modRejSum = sumLong(group, "model", "rateLimited429") + sumLong(group, "model", "concurrencyLimited503");
        out.put("mcpPooledRejectionRate", mcpPlanSum == 0 ? 0.0 : round4((double) mcpRejSum / mcpPlanSum));
        out.put("mcpRoundMedianRejectionRate", medianDouble(group, "mcp", "rejectionRate"));
        out.put("modelPooledRejectionRate", modPlanSum == 0 ? 0.0 : round4((double) modRejSum / modPlanSum));
        out.put("modelRoundMedianRejectionRate", medianDouble(group, "model", "rejectionRate"));
        return out;
    }

    @SuppressWarnings("unchecked")
    private long sumLong(List<Map<String, Object>> group, String section, String key) {
        return group.stream().mapToLong(r -> ((Number) ((Map<String, Object>) r.get(section)).get(key)).longValue()).sum();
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
        Map<String, Object> w = (Map<String, Object>) r.get("window");
        Map<String, Object> t = (Map<String, Object>) r.get("trade");
        Map<String, Object> m = (Map<String, Object>) r.get("mcp");
        Map<String, Object> mod = (Map<String, Object>) r.get("model");
        Map<String, Object> c = (Map<String, Object>) r.get("consistency");
        sb.append(r.get("round")).append(',').append(r.get("mode")).append(',').append(w.get("singleMinuteBucket")).append(',')
            .append(t.get("planned")).append(',').append(t.get("sent")).append(',').append(t.get("unsent")).append(',')
            .append(t.get("accepted")).append(',').append(t.get("acceptedIn30sWindow")).append(',').append(t.get("acceptedAfter30sWindow")).append(',')
            .append(t.get("ordered")).append(',').append(t.get("confirmedPaid")).append(',').append(t.get("fullSuccessRate")).append(',')
            .append(t.get("reqLatencyP50Ms")).append(',').append(t.get("reqLatencyP95Ms")).append(',').append(t.get("reqLatencyP99Ms")).append(',')
            .append(t.get("planToRespP95Ms")).append(',').append(t.get("permitWaitP95Ms")).append(',').append(t.get("scheduleLateP95Ms")).append(',')
            .append(t.get("windowAcceptRps")).append(',').append(t.get("tradePhaseAcceptRps")).append(',')
            .append(t.get("error5xx")).append(',').append(t.get("rejected429")).append(',').append(t.get("rejected503")).append(',').append(t.get("clientTimeout")).append(',')
            .append(m.get("planned")).append(',').append(m.get("ok")).append(',').append(m.get("rateLimited429")).append(',').append(m.get("concurrencyLimited503")).append(',')
            .append(m.get("rejectionRate")).append(',').append(m.get("unsent")).append(',')
            .append(mod.get("planned")).append(',').append(mod.get("slowSuccess")).append(',').append(mod.get("rateLimited429")).append(',').append(mod.get("concurrencyLimited503")).append(',')
            .append(mod.get("rejectionRate")).append(',').append(mod.get("deadlineTimeout")).append(',').append(mod.get("activeModelError")).append(',').append(mod.get("unsent")).append(',')
            .append(c.get("drainElapsedMs")).append(',').append(c.get("residualAccepted")).append(',').append(c.get("residualOutbox")).append(',').append(c.get("residualHotActions")).append(',')
            .append(c.get("redisRemaining")).append(',').append(c.get("dbAvailable")).append(',').append(c.get("allPassed")).append('\n');
    }
}
