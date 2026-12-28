package com.eventflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TradeMandatesTest {
    private static final String TEST_AUTH_SECRET = "test-only-0123456789-0123456789-0123456789";

    JdbcTemplate db;
    DataSource rawDataSource;
    Transactions tx;
    Trading trading;
    Payments payments;
    MandateLedger ledger;
    InMemoryReservations reservations;
    Admission admission;
    TradeMandates mandates;
    Waitlists waitlists;
    final AtomicInteger stockMirror = new AtomicInteger();
    final List<String> capturedSql = java.util.Collections.synchronizedList(new ArrayList<>());

    /** Lightweight deterministic in-memory Reservations substitute for fast H2 concurrency tests. */
    static final class InMemoryReservations extends Reservations {
        final ConcurrentHashMap<Long, AtomicInteger> stock = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, String> epochs = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, String> states = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, String> userLocks = new ConcurrentHashMap<>();
        final JdbcTemplate jdbc;
        volatile boolean throwTimeoutOnReserve = false;

        InMemoryReservations(JdbcTemplate jdbc) {
            super(null, jdbc, null, null);
            this.jdbc = jdbc;
        }

        void initActivity(long activityId, int avail) {
            stock.put(activityId, new AtomicInteger(avail));
            String epoch = "ep-" + activityId;
            epochs.put(activityId, epoch);
            jdbc.update("DELETE FROM ux_reservation_epoch WHERE activity_id=?", activityId);
            jdbc.update("INSERT INTO ux_reservation_epoch(activity_id,epoch) VALUES(?,?)", activityId, epoch);
        }

        @Override
        Result reserve(long activity, long user, String requestKey, Instant deadline) {
            if (throwTimeoutOnReserve) {
                throw new Problem(503, "RESERVATION_UNAVAILABLE");
            }
            String epoch = epochs.get(activity);
            if (epoch == null) {
                throw new Problem(503, "RESERVATION_RECOVERY_REQUIRED");
            }
            String field = activity + ":" + user + ":" + requestKey;
            String existing = states.get(field);
            if (existing != null) {
                return switch (existing) {
                    case "1" -> new Result(Decision.REPLAY_PENDING, false, epoch);
                    case "2" -> new Result(Decision.REPLAY_CONFIRMED, false, epoch);
                    case "3" -> new Result(Decision.REPLAY_RELEASED, false, epoch);
                    case "4" -> new Result(Decision.REPLAY_RESTORED, false, epoch);
                    default -> throw new IllegalStateException(existing);
                };
            }
            String userKey = activity + ":" + user;
            if (userLocks.containsKey(userKey)) {
                return new Result(Decision.ALREADY_PURCHASED, false, epoch);
            }
            AtomicInteger s = stock.get(activity);
            while (true) {
                int cur = s.get();
                if (cur <= 0) {
                    return new Result(Decision.SOLD_OUT, false, epoch);
                }
                if (s.compareAndSet(cur, cur - 1)) {
                    states.put(field, "1");
                    userLocks.put(userKey, requestKey);
                    return new Result(Decision.ADMITTED, true, epoch);
                }
            }
        }

        @Override
        void releaseNow(long activity, long user, String requestKey, String epoch) {
            String field = activity + ":" + user + ":" + requestKey;
            String prev = states.put(field, "3");
            if ("1".equals(prev)) {
                stock.get(activity).incrementAndGet();
                userLocks.remove(activity + ":" + user, requestKey);
            }
        }

        void applyAction(long activity, long user, String requestKey, String action) {
            String field = activity + ":" + user + ":" + requestKey;
            String cur = states.getOrDefault(field, "0");
            if ("CONFIRM".equals(action) && "1".equals(cur)) {
                states.put(field, "2");
            } else if (("RELEASE".equals(action) || "RELEASE_KEEP".equals(action)) && "1".equals(cur)) {
                states.put(field, "3");
                stock.get(activity).incrementAndGet();
                if ("RELEASE".equals(action)) {
                    userLocks.remove(activity + ":" + user, requestKey);
                }
            } else if ("RESTORE".equals(action) && ("1".equals(cur) || "2".equals(cur))) {
                states.put(field, "4");
                stock.get(activity).incrementAndGet();
            }
        }

        @Override
        int drainActions() {
            var rows = jdbc.queryForList(
                "SELECT a.id,a.action,r.user_id,r.request_key,r.activity_id FROM ux_reservation_action a JOIN ux_request r ON r.id=a.request_id WHERE a.applied_at IS NULL"
            );
            int n = 0;
            for (var r : rows) {
                applyAction(
                    ((Number) r.get("activity_id")).longValue(),
                    ((Number) r.get("user_id")).longValue(),
                    r.get("request_key").toString(),
                    r.get("action").toString()
                );
                n += jdbc.update("UPDATE ux_reservation_action SET applied_at=CURRENT_TIMESTAMP(3),attempts=attempts+1 WHERE id=? AND applied_at IS NULL", r.get("id"));
            }
            return n;
        }

        @Override
        int remaining(long activity) {
            AtomicInteger s = stock.get(activity);
            return s == null ? -1 : s.get();
        }

        @Override
        String state(long activity, long user, String requestKey) {
            return states.get(activity + ":" + user + ":" + requestKey);
        }
    }

    static DataSource spyDataSource(DataSource delegate, List<String> sqlLog) {
        return (DataSource) Proxy.newProxyInstance(
            TradeMandatesTest.class.getClassLoader(),
            new Class<?>[]{DataSource.class},
            (proxy, method, args) -> {
                Object res = method.invoke(delegate, args);
                if ("getConnection".equals(method.getName()) && res instanceof Connection conn) {
                    return Proxy.newProxyInstance(
                        TradeMandatesTest.class.getClassLoader(),
                        new Class<?>[]{Connection.class},
                        (cp, cm, ca) -> {
                            if (("prepareStatement".equals(cm.getName()) || "prepareCall".equals(cm.getName()))
                                && ca != null && ca.length > 0 && ca[0] instanceof String s) {
                                sqlLog.add(s);
                            }
                        try {
                            Object cr = cm.invoke(conn, ca);
                            if (cr instanceof Statement st && !(cr instanceof PreparedStatement)) {
                                return Proxy.newProxyInstance(
                                    TradeMandatesTest.class.getClassLoader(),
                                    new Class<?>[]{Statement.class},
                                    (sp, sm, sa) -> {
                                        if (sm.getName().startsWith("execute") && sa != null && sa.length > 0 && sa[0] instanceof String s) {
                                            sqlLog.add(s);
                                        }
                                        try {
                                            return sm.invoke(st, sa);
                                        } catch (java.lang.reflect.InvocationTargetException ite) {
                                            throw ite.getCause();
                                        }
                                    }
                                );
                            }
                            return cr;
                        } catch (java.lang.reflect.InvocationTargetException ite) {
                            throw ite.getCause();
                        }
                        }
                    );
                }
                return res;
            }
        );
    }

    @BeforeEach
    void setup() {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        var rawDs = new DriverManagerDataSource(url, "sa", "");
        new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/V1__upgrade.sql"),
            new ClassPathResource("db/migration/V2__customer_sessions_and_storefront.sql"),
            new ClassPathResource("db/migration/V3__reservation_actions.sql"),
            new ClassPathResource("db/migration/V7__reservation_epoch.sql"),
            new ClassPathResource("db/migration/V11__payment_and_close_tasks.sql"),
            new ClassPathResource("db/migration/V16__rocketmq_delivery.sql"),
            new ClassPathResource("db/migration/V22__trade_reconciliation.sql")
        ).execute(rawDs);
        // V6 mixes multi-column ALTER ux_storefront (unsupported by H2 2.2) with CREATE TABLE ux_waitlist;
        // load the ux_waitlist DDL directly here while full V1..V23 Flyway runs on real MySQL 8.0.31.
        var initJdbc = new JdbcTemplate(rawDs);
        initJdbc.execute("""
            CREATE TABLE ux_waitlist (
              id VARCHAR(36) PRIMARY KEY,
              activity_id BIGINT NOT NULL,
              user_id BIGINT NOT NULL,
              state VARCHAR(24) NOT NULL,
              request_key VARCHAR(64) NOT NULL,
              promoted_request_id VARCHAR(36),
              created_at TIMESTAMP(3) NOT NULL,
              updated_at TIMESTAMP(3) NOT NULL,
              UNIQUE(activity_id, user_id),
              UNIQUE(request_key),
              UNIQUE(promoted_request_id),
              FOREIGN KEY(activity_id) REFERENCES ux_activity(id),
              FOREIGN KEY(user_id) REFERENCES ux_account(id),
              FOREIGN KEY(promoted_request_id) REFERENCES ux_request(id),
              CHECK(state IN ('WAITING','PROMOTING','PROMOTED','CANCELLED','EXPIRED'))
            )
            """);
        initJdbc.execute("CREATE INDEX ux_waitlist_ready ON ux_waitlist(activity_id, state, created_at, id)");
        // Load V23 on H2 2.2 by stripping MySQL's trailing STORED keyword on the generated column;
        // real MySQL 8.0.31 executes the exact unmodified V23__agent_authorized_commerce.sql via Flyway.
        try (var in = new ClassPathResource("db/migration/V23__agent_authorized_commerce.sql").getInputStream()) {
            String v23Sql = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                .lines()
                .filter(l -> !l.stripLeading().startsWith("--"))
                .collect(java.util.stream.Collectors.joining("\n"))
                .replace(") STORED,", "),");
            for (String stmt : v23Sql.split(";")) {
                String trimmed = stmt.trim();
                if (!trimmed.isEmpty()) {
                    initJdbc.execute(trimmed);
                }
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        capturedSql.clear();
        rawDataSource = rawDs;
        DataSource ds = spyDataSource(rawDs, capturedSql);
        db = new JdbcTemplate(ds);
        tx = new Transactions(new DataSourceTransactionManager(ds));
        trading = new Trading(db, tx);
        ReflectionTestUtils.setField(trading, "closeTasks", new CloseTasks(db));
        payments = new Payments(db, tx, trading);
        ledger = new MandateLedger(db);
        reservations = new InMemoryReservations(db);
        admission = mock(Admission.class);
        mandates = new TradeMandates(db, tx, trading, reservations, admission, payments, ledger);
        mandates.configure(true, false, true, 30, 10);
        waitlists = new Waitlists(db, tx, reservations, admission, trading, true);
        ReflectionTestUtils.setField(waitlists, "tradeMandates", mandates);
        seedBase(1L, 0, 18000, 100);
        seedUsers(1, 2, 3, 4, 5, 10, 11, 12);
    }

    void seedUsers(long... ids) {
        Instant now = Instant.now();
        for (long id : ids) {
            db.update(
                "INSERT INTO ux_account(id,username,display_name,password_hash,created_at) VALUES(?,?,?,'hash',?)",
                id, "user" + id, "User" + id, Timestamp.from(now)
            );
        }
    }

    void seedBase(long activityId, int available, int priceCents, int capacity) {
        Instant now = Instant.now();
        db.update(
            "INSERT INTO ux_activity(id,capacity,available,price_cents,starts_at,ends_at,process_until) VALUES(?,?,?,?,?,?,?)",
            activityId, capacity, available, priceCents,
            Timestamp.from(now.minusSeconds(60)),
            Timestamp.from(now.plusSeconds(3600)),
            Timestamp.from(now.plusSeconds(4200))
        );
        reservations.initActivity(activityId, available);
        stockMirror.set(available);
    }

    void releaseTickets(long activityId, int count) {
        db.update("UPDATE ux_activity SET available=available+? WHERE id=?", count, activityId);
        reservations.stock.get(activityId).addAndGet(count);
    }

    void consumePendingOutbox(String requestId) {
        var ev = db.queryForMap("SELECT id,request_id,activity_id FROM ux_outbox WHERE request_id=?", requestId);
        trading.process(new Trading.Event(1, ev.get("id").toString(), requestId, ((Number) ev.get("activity_id")).longValue()));
    }

    Timestamp pastSeconds(long seconds) {
        return Timestamp.from(Instant.now().minusSeconds(seconds));
    }

    void setActivityStock(long activityId, int avail) {
        db.update("UPDATE ux_activity SET available=? WHERE id=?", avail, activityId);
        reservations.stock.get(activityId).set(avail);
    }

    void recoverExec(String execId) {
        db.update("UPDATE ux_auth_execution SET next_retry_at=?,lease_until=NULL,lease_owner=NULL WHERE execution_id=?", pastSeconds(1), execId);
        mandates.sweepExpiriesAndRecover();
    }

    long acquireLiveLease(String authId, String execId, String owner) {
        db.update("UPDATE ux_auth_execution SET next_retry_at=?,lease_until=NULL,lease_owner=NULL WHERE execution_id=?", pastSeconds(1), execId);
        Long fence = mandates.takeOverLease(authId, execId, owner);
        assertNotNull(fence, "expected live lease for " + execId);
        return fence;
    }

    @Test
    void core32DisablesMandateBeansAndDefaultFlagRejectsDraftConfirm() {
        new ApplicationContextRunner()
            .withBean(JdbcTemplate.class, () -> db)
            .withBean(Transactions.class, () -> tx)
            .withBean(Trading.class, () -> trading)
            .withBean(Reservations.class, () -> reservations)
            .withBean(Admission.class, () -> admission)
            .withBean(Payments.class, () -> payments)
            .withBean(MandateLedger.class, () -> ledger)
            .withBean(TradeMandates.class)
            .withBean(TradeMandateApi.class)
            .withPropertyValues("upgrade.core32.enabled=true")
            .run(ctx -> {
                assertFalse(ctx.containsBean("tradeMandates"));
                assertFalse(ctx.containsBean("tradeMandateApi"));
            });

        mandates.configure(false, false, true, 30, 10);
        Problem p = assertThrows(Problem.class, () -> mandates.createDraft(1, "draft_key_01", 1, 20000, Instant.now().plusSeconds(600)));
        assertEquals(404, p.status);
        assertEquals("MANDATES_DISABLED", p.code);
    }

    @Test
    void draftIdempotencyOpenSlotAndTimezoneCanonicalization() {
        Instant expUtc = Instant.now().plusSeconds(900).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        Instant expCst = OffsetDateTime.ofInstant(expUtc, ZoneOffset.ofHours(8)).toInstant();

        var d1 = mandates.createDraft(1, "create_key_001", 1, 20000, expUtc);
        var d2 = mandates.createDraft(1, "create_key_001", 1, 20000, expCst);
        assertEquals(d1.id(), d2.id());
        assertEquals("PENDING_CONFIRM", d1.state());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_waitlist WHERE authorization_id=?", Integer.class, d1.id()));

        // Same key, different budget -> IDEMPOTENCY_CONFLICT.
        Problem conflict = assertThrows(Problem.class, () -> mandates.createDraft(1, "create_key_001", 1, 19999, expUtc));
        assertEquals("IDEMPOTENCY_CONFLICT", conflict.code);

        // Different key, same open slot, same params -> returns existing; diff params -> MANDATE_EXISTS.
        var d3 = mandates.createDraft(1, "create_key_002", 1, 20000, expCst);
        assertEquals(d1.id(), d3.id());
        Problem exists = assertThrows(Problem.class, () -> mandates.createDraft(1, "create_key_003", 1, 21000, expUtc));
        assertEquals("MANDATE_EXISTS", exists.code);

        // Uppercase key and reserved prefixes rejected.
        assertEquals("INVALID_CREATE_KEY", assertThrows(Problem.class, () -> mandates.createDraft(2, "BadKey_001", 1, 20000, expUtc)).code);
        assertEquals("INVALID_CREATE_KEY", assertThrows(Problem.class, () -> mandates.createDraft(2, "agt_r_12345678", 1, 20000, expUtc)).code);

        // Overdue draft gets expired cleanly on next createDraft.
        db.update("UPDATE ux_trade_authorization SET expires_at=? WHERE id=?", pastSeconds(1), d1.id());
        var dNew = mandates.createDraft(1, "create_key_004", 1, 25000, expUtc);
        assertNotEquals(d1.id(), dNew.id());
        assertEquals("EXPIRED", db.queryForObject("SELECT state FROM ux_trade_authorization WHERE id=?", String.class, d1.id()));
    }

    @Test
    void historicalEligibilityHandlesFailedInFlightAndClosedOrder() {
        Instant exp = Instant.now().plusSeconds(600);
        // User 1: prior REJECTED request with applied RELEASE and no order/charge -> ALLOWED.
        db.update(
            "INSERT INTO ux_request(id,user_id,request_key,activity_id,payload_hash,state,reason,created_at,deadline,completed_at) VALUES('req-old-1',1,'old_rej_key_01',1,'h','REJECTED','SOLD_OUT',CURRENT_TIMESTAMP(3),?,CURRENT_TIMESTAMP(3))",
            Timestamp.from(exp)
        );
        db.update(
            "INSERT INTO ux_reservation_action(id,request_id,action,next_at,applied_at,created_at) VALUES('act-old-1','req-old-1','RELEASE',CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3))"
        );
        assertEquals("PENDING_CONFIRM", mandates.createDraft(1, "hist_ok_key_01", 1, 20000, exp).state());

        // User 2: prior ACCEPTED in-flight request -> REQUEST_IN_FLIGHT.
        db.update(
            "INSERT INTO ux_request(id,user_id,request_key,activity_id,payload_hash,state,created_at,deadline) VALUES('req-inf-2',2,'old_inf_key_02',1,'h','ACCEPTED',CURRENT_TIMESTAMP(3),?)",
            Timestamp.from(exp)
        );
        assertEquals("REQUEST_IN_FLIGHT", assertThrows(Problem.class, () -> mandates.createDraft(2, "hist_inf_key_02", 1, 20000, exp)).code);

        // User 3: prior CANCELLED order -> ALREADY_PURCHASED.
        db.update(
            "INSERT INTO ux_request(id,user_id,request_key,activity_id,payload_hash,state,created_at,deadline,completed_at) VALUES('req-cls-3',3,'old_cls_key_03',1,'h','SUCCEEDED',CURRENT_TIMESTAMP(3),?,CURRENT_TIMESTAMP(3))",
            Timestamp.from(exp)
        );
        db.update(
            "INSERT INTO ux_order(id,request_id,activity_id,user_id,price_cents,state,confirm_until,created_at) VALUES('ord-cls-3','req-cls-3',1,3,18000,'CANCELLED',?,CURRENT_TIMESTAMP(3))",
            Timestamp.from(exp)
        );
        assertEquals("ALREADY_PURCHASED", assertThrows(Problem.class, () -> mandates.createDraft(3, "hist_cls_key_03", 1, 20000, exp)).code);
    }

    @Test
    void confirmRevokeAuthCsrfVersionAndBypassGuards() throws Exception {
        var accounts = mock(Accounts.class);
        when(accounts.authenticate("tok-u1")).thenReturn(new Accounts.Session(new Accounts.User("1", "user1", "U1"), "csrf-u1", Instant.now().plusSeconds(600)));
        when(accounts.authenticate("tok-u2")).thenReturn(new Accounts.Session(new Accounts.User("2", "user2", "U2"), "csrf-u2", Instant.now().plusSeconds(600)));
        var auth = new Auth(TEST_AUTH_SECRET);
        ReflectionTestUtils.setField(auth, "accounts", accounts);
        var mvc = MockMvcBuilders.standaloneSetup(new TradeMandateApi(mandates))
            .setControllerAdvice(new Errors())
            .addFilters(auth)
            .build();

        var draft = mandates.createDraft(1, "api_draft_key_01", 1, 20000, Instant.now().plusSeconds(600));
        // Unauthenticated
        mvc.perform(get("/v2/account/purchase-mandates/" + draft.id())).andExpect(status().isUnauthorized());
        // Cross-user read
        mvc.perform(get("/v2/account/purchase-mandates/" + draft.id()).cookie(new Cookie("life_session", "tok-u2")))
            .andExpect(status().isNotFound());
        // Missing CSRF
        mvc.perform(post("/v2/account/purchase-mandates/" + draft.id() + "/confirm")
                .cookie(new Cookie("life_session", "tok-u1"))
                .contentType("application/json")
                .content("{\"version\":0}"))
            .andExpect(status().isForbidden());
        // Stale version
        mvc.perform(post("/v2/account/purchase-mandates/" + draft.id() + "/confirm")
                .cookie(new Cookie("life_session", "tok-u1"))
                .header("X-CSRF-Token", "csrf-u1")
                .contentType("application/json")
                .content("{\"version\":9}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.error").value("VERSION_CONFLICT"));
        // Valid confirm
        mvc.perform(post("/v2/account/purchase-mandates/" + draft.id() + "/confirm")
                .cookie(new Cookie("life_session", "tok-u1"))
                .header("X-CSRF-Token", "csrf-u1")
                .contentType("application/json")
                .content("{\"version\":0}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.state").value("ACTIVE"))
            .andExpect(jsonPath("$.waitlistState").value("WAITING"));
        // Repeat confirm -> idempotent, still 1 waitlist row
        var replayed = mandates.confirm(1, draft.id(), 0);
        assertEquals("ACTIVE", replayed.state());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_waitlist WHERE authorization_id=?", Integer.class, draft.id()));

        // Bypass guard: ordinary waitlist cancel rejects delegated row.
        String wlId = db.queryForObject("SELECT id FROM ux_waitlist WHERE authorization_id=?", String.class, draft.id());
        assertEquals("MANDATE_MANAGED_WAITLIST", assertThrows(Problem.class, () -> waitlists.cancel(1, wlId)).code);
        assertEquals("WAITLIST_EXISTS", assertThrows(Problem.class, () -> waitlists.join(1, 1)).code);

        // Bypass guard: Api.purchase rejects reserved prefixes (case-insensitive).
        var api = new Api(trading, admission, mock(ShopCache.class), mock(Delivery.class), db, mock(BenchmarkReservation.class), reservations, false);
        for (String bad : List.of("agt_r_12345678", "AGT_R_12345678", "agt_c_12345678", "agt_w_12345678")) {
            var http = new org.springframework.mock.web.MockHttpServletRequest();
            http.setAttribute("identity", new Auth.Identity(1, false));
            assertEquals("RESERVED_PREFIX", assertThrows(Problem.class, () -> api.purchase(new Api.Purchase(bad, 1), http)).code);
        }

        // Bypass guard: manual confirm/cancel/pay/sandbox-receipt blocked on delegated request/order.
        releaseTickets(1, 1);
        var claimed = mandates.claim(draft.id(), "owner-guard");
        assertNotNull(claimed);
        mandates.drive(claimed.executionId(), "owner-guard", claimed.fence());
        String reqId = db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, claimed.executionId());
        consumePendingOutbox(reqId);
        assertEquals("MANDATE_MANAGED_ORDER", assertThrows(Problem.class, () -> trading.transitionExternal(1, reqId, "confirm")).code);
        assertEquals("MANDATE_MANAGED_ORDER", assertThrows(Problem.class, () -> trading.transitionExternal(1, reqId, "cancel")).code);
        assertEquals("MANDATE_MANAGED_PAYMENT", assertThrows(Problem.class, () -> payments.create(1, reqId)).code);
        assertEquals("RESERVED_PREFIX", assertThrows(Problem.class, () -> payments.received(1, "pay-x", "agt_c_12345678", 18000)).code);
        assertEquals("RESERVED_PREFIX", assertThrows(Problem.class, () -> payments.received(1, "pay-x", "AGT_C_12345678", 18000)).code);
    }

    @Test
    void b2HundredThreadsRaceSingleMandatePlusDuplicateReplay() throws Exception {
        var draft = mandates.createDraft(1, "b2_mandate_001", 1, 20000, Instant.now().plusSeconds(600));
        mandates.confirm(1, draft.id(), draft.version());
        releaseTickets(1, 100);

        int threads = 100;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<Future<TradeMandates.Claimed>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final String owner = "worker-" + i;
            futures.add(pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return mandates.claim(draft.id(), owner);
            }));
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));

        List<TradeMandates.Claimed> winners = new ArrayList<>();
        for (var f : futures) {
            var c = f.get();
            if (c != null) {
                winners.add(c);
            }
        }
        assertEquals(1, winners.size());
        var win = winners.get(0);
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_auth_execution WHERE authorization_id=?", Integer.class, draft.id()));

        // Drive to ACCEPTED -> consume outbox -> drive to CONSUMED.
        mandates.drive(win.executionId(), win.leaseOwner(), win.fence());
        String reqId = db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, win.executionId());
        consumePendingOutbox(reqId);
        // Replay outbox message.
        consumePendingOutbox(reqId);
        reservations.drainActions();
        recoverExec(win.executionId());
        // Replay receipt & recovery sweep.
        String payId = db.queryForObject("SELECT payment_id FROM ux_auth_execution WHERE execution_id=?", String.class, win.executionId());
        payments.receivedFromMandateLedger(1, payId, win.channelId(), 18000, reqId, 1L);
        mandates.sweepExpiriesAndRecover();

        var view = mandates.get(1, draft.id());
        assertEquals("CONSUMED", view.state());
        assertEquals(1, view.usedCount());
        assertEquals(18000, view.amountCents());
        assertEquals("CONFIRMED", view.orderState());
        assertEquals("PAID", view.paymentState());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_auth_execution WHERE authorization_id=?", Integer.class, draft.id()));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_order WHERE activity_id=1", Integer.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE outcome='CHARGED'", Integer.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_payment_receipt WHERE outcome='APPLIED'", Integer.class));
        assertEquals(99, db.queryForObject("SELECT available FROM ux_activity WHERE id=1", Integer.class));
    }

    @Test
    void b3FallbackOverBudgetStaleOwnerAndManualConflict() {
        // 1. Over-budget at processLocked -> REJECTED/OVER_BUDGET -> NO_TRADE -> ACTIVE + WAITING keeping created_at.
        var m1 = mandates.createDraft(1, "b3_budget_001", 1, 18000, Instant.now().plusSeconds(600));
        m1 = mandates.confirm(1, m1.id(), m1.version());
        Timestamp origCreated = db.queryForObject("SELECT created_at FROM ux_waitlist WHERE authorization_id=?", Timestamp.class, m1.id());
        releaseTickets(1, 2);
        var c1 = mandates.claim(m1.id(), "w1");
        assertNotNull(c1);
        // Simulate price jumping above budget right after claim but before intake -> definite OVER_BUDGET release & requeue.
        db.update("UPDATE ux_activity SET price_cents=21000 WHERE id=1");
        mandates.drive(c1.executionId(), "w1", c1.fence());
        reservations.drainActions();
        mandates.drive(c1.executionId(), "w1", c1.fence());
        var afterBudget = mandates.get(1, m1.id());
        assertEquals("ACTIVE", afterBudget.state());
        assertEquals(0, afterBudget.usedCount());
        assertEquals("WAITING", afterBudget.waitlistState());
        assertEquals(origCreated, db.queryForObject("SELECT created_at FROM ux_waitlist WHERE authorization_id=?", Timestamp.class, m1.id()));
        assertEquals(2, reservations.remaining(1));
        db.update("UPDATE ux_activity SET price_cents=18000 WHERE id=1");

        // Reset to sold-out before creating subsequent mandates m2, m3, m4.
        setActivityStock(1, 0);

        // 2. Manual purchase wins before mandate accepts -> CONFLICT, manual order untouched & never paid.
        var m2 = mandates.createDraft(2, "b3_conflict_02", 1, 20000, Instant.now().plusSeconds(600));
        m2 = mandates.confirm(2, m2.id(), m2.version());
        releaseTickets(1, 1);
        var manualReq = trading.accept(2, "manual_user2_01", 1, true);
        var m2After = mandates.claim(m2.id(), "w2");
        assertNull(m2After);
        assertEquals("CONFLICT", mandates.get(2, m2.id()).state());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_payment WHERE request_id=?", Integer.class, manualReq.id()));
        assertEquals("PENDING_CONFIRM", trading.order(2, manualReq.id()).get("state"));

        // 3. Redis timeout stays EXECUTING/CLAIMED (not NO_TRADE).
        setActivityStock(1, 0);
        var m3 = mandates.createDraft(3, "b3_timeout_03", 1, 20000, Instant.now().plusSeconds(600));
        m3 = mandates.confirm(3, m3.id(), m3.version());
        releaseTickets(1, 1);
        var c3 = mandates.claim(m3.id(), "w3");
        assertNotNull(c3);
        reservations.throwTimeoutOnReserve = true;
        mandates.drive(c3.executionId(), "w3", c3.fence());
        reservations.throwTimeoutOnReserve = false;
        assertEquals("EXECUTING", mandates.get(3, m3.id()).state());
        assertEquals("CLAIMED", db.queryForObject("SELECT state FROM ux_auth_execution WHERE execution_id=?", String.class, c3.executionId()));

        // 4. Stale owner paused before accept -> lease expired & fence bumped -> stale owner cannot accept!
        db.update("UPDATE ux_auth_execution SET lease_owner='w3',lease_until=?,next_retry_at=? WHERE execution_id=?", pastSeconds(5), pastSeconds(1), c3.executionId());
        Long newFence = mandates.takeOverLease(m3.id(), c3.executionId(), "w3-new");
        assertEquals(2L, newFence);
        // Old owner wakes up and attempts drive with fence=1 -> completely ignored!
        mandates.drive(c3.executionId(), "w3", 1L);
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_request WHERE request_key=?", Integer.class, c3.requestKey()));
        // New owner completes cleanly.
        mandates.drive(c3.executionId(), "w3-new", newFence);
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_request WHERE request_key=?", Integer.class, c3.requestKey()));

        // 5. Reserved prefix vs snapshot mismatch -> REJECTED/MANDATE_SNAPSHOT_MISMATCH -> REVIEW.
        setActivityStock(1, 0);
        var m4 = mandates.createDraft(4, "b3_mismatch_04", 1, 20000, Instant.now().plusSeconds(600));
        m4 = mandates.confirm(4, m4.id(), m4.version());
        releaseTickets(1, 1);
        var c4 = mandates.claim(m4.id(), "w4");
        assertNotNull(c4);
        mandates.drive(c4.executionId(), "w4", c4.fence());
        String r4 = db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, c4.executionId());
        db.update("UPDATE ux_request SET mandate_max_amount_cents=NULL WHERE id=?", r4);
        consumePendingOutbox(r4);
        assertEquals("MANDATE_SNAPSHOT_MISMATCH", db.queryForObject("SELECT reason FROM ux_request WHERE id=?", String.class, r4));
        reservations.drainActions();
        recoverExec(c4.executionId());
        assertEquals("REVIEW", mandates.get(4, m4.id()).state());
    }

    @Test
    void b4RevokeVsChargeRace100IterationsEach() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 100 iterations: revoke wins authorization lock BEFORE charge decision -> 0 new charges!
            for (int i = 0; i < 100; i++) {
                long act = 2000 + i;
                seedBase(act, 0, 10000, 10);
                var m = mandates.createDraft(1, "b4_rev_" + String.format("%04d", i), act, 15000, Instant.now().plusSeconds(600));
                m = mandates.confirm(1, m.id(), m.version());
                releaseTickets(act, 1);
                var c = mandates.claim(m.id(), "w-rev-" + i);
                mandates.drive(c.executionId(), c.leaseOwner(), c.fence());
                String reqId = db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, c.executionId());
                consumePendingOutbox(reqId);

                long ver = mandates.get(1, m.id()).version();
                String mid = m.id();
                CountDownLatch revoked = new CountDownLatch(1);
                mandates.setFaultInjector(new TradeMandates.FaultInjector() {
                    @Override
                    public void beforeChargeDecision(String executionId) {
                        try {
                            revoked.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                });
                final int revIdx = i;
                long fenceRev = acquireLiveLease(m.id(), c.executionId(), "w-rev-chg-" + revIdx);
                Future<?> fCharge = pool.submit(() -> mandates.drive(c.executionId(), "w-rev-chg-" + revIdx, fenceRev));
                var rv = mandates.revoke(1, mid, ver);
                assertTrue(rv.cancelRequested());
                revoked.countDown();
                fCharge.get(10, TimeUnit.SECONDS);
                mandates.setFaultInjector(null);

                reservations.drainActions();
                recoverExec(c.executionId());
                assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=?", Integer.class, c.channelId()));
                assertEquals("REVOKED", mandates.get(1, mid).state());
                assertEquals(1, db.queryForObject("SELECT available FROM ux_activity WHERE id=?", Integer.class, act));
            }

            // 100 iterations: charge commits BEFORE revoke acquires lock -> CHARGED=1, converges to CONSUMED (CHARGED_BEFORE_REVOKE)!
            for (int i = 0; i < 100; i++) {
                long act = 3000 + i;
                seedBase(act, 0, 10000, 10);
                var m = mandates.createDraft(1, "b4_chg_" + String.format("%04d", i), act, 15000, Instant.now().plusSeconds(600));
                m = mandates.confirm(1, m.id(), m.version());
                releaseTickets(act, 1);
                var c = mandates.claim(m.id(), "w-chg-" + i);
                mandates.drive(c.executionId(), c.leaseOwner(), c.fence());
                String reqId = db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, c.executionId());
                consumePendingOutbox(reqId);

                CountDownLatch charged = new CountDownLatch(1);
                CountDownLatch revokeCommitted = new CountDownLatch(1);
                ledger.setFaultInjector(new MandateLedger.FaultInjector() {
                    @Override
                    public void afterCommit(MandateLedger.ChargeRecord record) {
                        charged.countDown();
                        try {
                            revokeCommitted.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                });
                final int chgIdx = i;
                long fenceChg = acquireLiveLease(m.id(), c.executionId(), "w-chg-run-" + chgIdx);
                Future<?> fCharge = pool.submit(() -> mandates.drive(c.executionId(), "w-chg-run-" + chgIdx, fenceChg));
                assertTrue(charged.await(5, TimeUnit.SECONDS));
                mandates.revoke(1, m.id(), mandates.get(1, m.id()).version());
                revokeCommitted.countDown();
                fCharge.get(10, TimeUnit.SECONDS);
                ledger.setFaultInjector(null);

                recoverExec(c.executionId());
                assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=? AND outcome='CHARGED'", Integer.class, c.channelId()));
                var finalView = mandates.get(1, m.id());
                assertEquals("CONSUMED", finalView.state());
                assertEquals(1, finalView.usedCount());
                assertTrue(finalView.cancelRequested());
                assertEquals("CHARGED_BEFORE_REVOKE", finalView.reason());
            }
        } finally {
            mandates.setFaultInjector(null);
            ledger.setFaultInjector(null);
            pool.shutdownNow();
        }
    }

    @Test
    void b5CrashAndRecoverLostChargeResponseAndLateCloseRefund() {
        // Scenario 1: charge commits, response dropped -> UNKNOWN -> "支付结果核实中" -> recovers to CONSUMED (1 charge, 1 receipt).
        var m1 = mandates.createDraft(1, "b5_lost_resp_01", 1, 20000, Instant.now().plusSeconds(600));
        m1 = mandates.confirm(1, m1.id(), m1.version());
        releaseTickets(1, 2);
        var c1 = mandates.claim(m1.id(), "w5a");
        mandates.drive(c1.executionId(), "w5a", c1.fence());
        String r1 = db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, c1.executionId());
        consumePendingOutbox(r1);

        ledger.setFaultInjector(new MandateLedger.FaultInjector() {
            @Override
            public void afterCommit(MandateLedger.ChargeRecord record) {
                throw new MandateLedger.ChargeResponseLostException(record);
            }
        });
        long f1 = acquireLiveLease(m1.id(), c1.executionId(), "w5a-pay");
        mandates.drive(c1.executionId(), "w5a-pay", f1);
        ledger.setFaultInjector(null);

        var duringUnknown = mandates.get(1, m1.id());
        assertEquals("EXECUTING", duringUnknown.state());
        assertEquals("VERIFYING", duringUnknown.paymentState());
        assertEquals("支付结果核实中", duringUnknown.notice());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=?", Integer.class, c1.channelId()));

        // Recover via independent sweeper (NOT user message) + duplicate receipt replay.
        mandates.sweepExpiriesAndRecover();
        var afterRecover = mandates.get(1, m1.id());
        assertEquals("CONSUMED", afterRecover.state());
        assertEquals(1, afterRecover.usedCount());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=?", Integer.class, c1.channelId()));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_payment_receipt WHERE channel_id=? AND outcome='APPLIED'", Integer.class, c1.channelId()));

        // Scenario 2: charge commits, order closed concurrently before receipt -> REFUND_PENDING -> single sandbox refund -> REFUNDED.
        setActivityStock(1, 0);
        var m2 = mandates.createDraft(2, "b5_late_refund_02", 1, 20000, Instant.now().plusSeconds(600));
        m2 = mandates.confirm(2, m2.id(), m2.version());
        releaseTickets(1, 1);
        var c2 = mandates.claim(m2.id(), "w5b");
        mandates.drive(c2.executionId(), "w5b", c2.fence());
        String r2 = db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, c2.executionId());
        consumePendingOutbox(r2);

        ledger.setFaultInjector(new MandateLedger.FaultInjector() {
            @Override
            public void afterCommit(MandateLedger.ChargeRecord record) {
                // Close order right after charge commits and before merchant receives receipt.
                trading.transition(2, r2, "cancel");
                throw new MandateLedger.ChargeResponseLostException(record);
            }
        });
        long f2 = acquireLiveLease(m2.id(), c2.executionId(), "w5b-pay");
        mandates.drive(c2.executionId(), "w5b-pay", f2);
        ledger.setFaultInjector(null);

        mandates.sweepExpiriesAndRecover();
        assertEquals("REFUND_PENDING", db.queryForObject("SELECT state FROM ux_auth_execution WHERE execution_id=?", String.class, c2.executionId()));
        assertEquals("REFUND_PENDING", mandates.get(2, m2.id()).refundState());

        payments.refunds();
        payments.refunds();
        reservations.drainActions();
        recoverExec(c2.executionId());

        var refunded = mandates.get(2, m2.id());
        assertEquals("REFUNDED", refunded.state());
        assertEquals("REFUNDED", refunded.refundState());
        assertEquals(0, refunded.usedCount());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_refund WHERE channel_id=?", Integer.class, c2.channelId()));
        assertEquals(1, db.queryForObject("SELECT available FROM ux_activity WHERE id=1", Integer.class));
    }

    @Test
    void b6UnknownRevokeTenUnreadableToReviewAndAmountMismatch() {
        var m = mandates.createDraft(1, "b6_unknown_001", 1, 20000, Instant.now().plusSeconds(600));
        m = mandates.confirm(1, m.id(), m.version());
        releaseTickets(1, 1);
        var c = mandates.claim(m.id(), "w6");
        mandates.drive(c.executionId(), "w6", c.fence());
        String r = db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, c.executionId());
        consumePendingOutbox(r);
        // Move to PAYING (payment created, no charge row).
        mandates.setFaultInjector(new TradeMandates.FaultInjector() {
            @Override
            public void beforeChargeDecision(String executionId) {
                throw new RuntimeException("simulated interrupt before charge");
            }
        });
        long f6 = acquireLiveLease(m.id(), c.executionId(), "w6-pay");
        mandates.drive(c.executionId(), "w6-pay", f6);
        mandates.setFaultInjector(null);

        // Channel unreadable 10 times; revoke arrives while UNKNOWN.
        ledger.setFaultInjector(new MandateLedger.FaultInjector() {
            @Override
            public void beforeLookup(String channelId) {
                throw new MandateLedger.ChargeUnreadableException("timeout");
            }
        });
        recoverExec(c.executionId());
        var rev = mandates.revoke(1, m.id(), mandates.get(1, m.id()).version());
        assertEquals("EXECUTING", rev.state());
        assertTrue(rev.cancelRequested());
        assertEquals("VERIFYING", rev.paymentState());

        for (int attempt = 2; attempt <= 10; attempt++) {
            recoverExec(c.executionId());
        }
        ledger.setFaultInjector(null);
        assertEquals("REVIEW", mandates.get(1, m.id()).state());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_auth_execution WHERE authorization_id=?", Integer.class, m.id()));
        // REVIEW holds open_slot=1, preventing a second mandate for same user+activity.
        assertEquals("MANDATE_EXISTS", assertThrows(Problem.class, () -> mandates.createDraft(1, "b6_blocked_02", 1, 21000, Instant.now().plusSeconds(600))).code);

        // Separate check: channel ledger amount mismatch -> REVIEW.
        setActivityStock(1, 0);
        var m2 = mandates.createDraft(2, "b6_amt_bad_02", 1, 20000, Instant.now().plusSeconds(600));
        m2 = mandates.confirm(2, m2.id(), m2.version());
        releaseTickets(1, 1);
        var c2 = mandates.claim(m2.id(), "w6b");
        mandates.drive(c2.executionId(), "w6b", c2.fence());
        String r2 = db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, c2.executionId());
        consumePendingOutbox(r2);
        String p2 = payments.createForMandate(2, r2).get("id").toString();
        db.update("INSERT INTO ux_sandbox_charge(channel_id,execution_id,payment_id,amount_cents,outcome,created_at) VALUES(?,?,?,17999,'CHARGED',CURRENT_TIMESTAMP(3))",
            c2.channelId(), c2.executionId(), p2);
        db.update("UPDATE ux_auth_execution SET payment_id=?,state='PAYING',next_retry_at=?,lease_until=NULL,lease_owner=NULL WHERE execution_id=?", p2, pastSeconds(1), c2.executionId());
        mandates.sweepExpiriesAndRecover();
        assertEquals("REVIEW", mandates.get(2, m2.id()).state());
        assertEquals("CHANNEL_LEDGER_MISMATCH", mandates.get(2, m2.id()).reason());
    }

    @Test
    void b7MixedQueueNoHeadBlockingAndNoStockRevokeAndExpiryAndDrain() {
        // User 1: over-budget delegated mandate at head.
        var m1 = mandates.createDraft(1, "b7_over_0001", 1, 10000, Instant.now().plusSeconds(600));
        m1 = mandates.confirm(1, m1.id(), m1.version());
        // User 2: ordinary waitlist behind user 1.
        var w2 = waitlists.join(2, 1);
        // User 3: eligible delegated mandate behind user 2.
        var m3 = mandates.createDraft(3, "b7_ok_000003", 1, 20000, Instant.now().plusSeconds(600));
        m3 = mandates.confirm(3, m3.id(), m3.version());
        // User 4: no-stock revoke exits queue.
        var m4 = mandates.createDraft(4, "b7_rev_00004", 1, 20000, Instant.now().plusSeconds(600));
        m4 = mandates.confirm(4, m4.id(), m4.version());
        mandates.revoke(4, m4.id(), m4.version());
        assertEquals("CANCELLED", db.queryForObject("SELECT state FROM ux_waitlist WHERE authorization_id=?", String.class, m4.id()));
        // User 5: no-stock expiry exits queue without stock release.
        var m5 = mandates.createDraft(5, "b7_exp_00005", 1, 20000, Instant.now().plusSeconds(600));
        m5 = mandates.confirm(5, m5.id(), m5.version());
        db.update("UPDATE ux_trade_authorization SET expires_at=? WHERE id=?", pastSeconds(1), m5.id());
        mandates.sweepExpiriesAndRecover();
        assertEquals("EXPIRED", mandates.get(5, m5.id()).state());
        assertEquals("EXPIRED", db.queryForObject("SELECT state FROM ux_waitlist WHERE authorization_id=?", String.class, m5.id()));

        // Release 2 tickets: over-budget head (user 1) must be skipped, user 2 and user 3 promoted!
        releaseTickets(1, 2);
        int picked = waitlists.promoteSharedBatch(20);
        assertEquals(2, picked);
        assertEquals("WAITING", mandates.get(1, m1.id()).waitlistState());
        assertEquals("PROMOTED", waitlists.get(2, w2.id()).state());
        assertEquals("PROMOTED", mandates.get(3, m3.id()).waitlistState());

        // Ordinary 30s reset never touches delegated rows.
        db.update("UPDATE ux_waitlist SET updated_at=? WHERE authorization_id=?", pastSeconds(60), m3.id());
        waitlists.promote();
        assertEquals("PROMOTED", mandates.get(3, m3.id()).waitlistState());

        // Drain when disabled: disable new mandates, enable drain -> existing m3 still completes, new draft rejected.
        String r3 = db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE authorization_id=?", String.class, m3.id());
        String e3 = db.queryForObject("SELECT execution_id FROM ux_auth_execution WHERE authorization_id=?", String.class, m3.id());
        consumePendingOutbox(r3);
        mandates.configure(false, true, true, 30, 10);
        assertEquals("MANDATES_DISABLED", assertThrows(Problem.class, () -> mandates.createDraft(10, "b7_dis_00010", 1, 20000, Instant.now().plusSeconds(600))).code);
        recoverExec(e3);
        // With enabled=false, new charge must NOT happen; order is closed cleanly instead (design 5.3).
        reservations.drainActions();
        recoverExec(e3);
        assertEquals("CLOSED", mandates.get(3, m3.id()).state());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE execution_id=?", Integer.class, e3));
    }

    @Test
    void b8OrdinaryOrderConsumerExecutesZeroAuthTableSql() {
        releaseTickets(1, 1);
        var req = trading.accept(10, "normal_order_10", 1, false);
        capturedSql.clear();
        consumePendingOutbox(req.id());
        assertEquals("SUCCEEDED", trading.result(10, req.id()).state());
        assertTrue(capturedSql.stream().noneMatch(s -> s.toLowerCase().contains("ux_trade_authorization")),
            "Normal order consumer must never query ux_trade_authorization: " + capturedSql);
        assertTrue(capturedSql.stream().noneMatch(s -> s.toLowerCase().contains("ux_auth_execution")),
            "Normal order consumer must never query ux_auth_execution: " + capturedSql);
        assertTrue(capturedSql.stream().noneMatch(s -> s.toLowerCase().contains("ux_sandbox_charge")),
            "Normal order consumer must never query ux_sandbox_charge: " + capturedSql);
        assertEquals(Set.of("CONFIRMED", "PENDING_CONFIRM").contains(trading.order(10, req.id()).get("state")), true);
    }

    private record PayingSetup(String mandateId, String execId, String reqId, String payId, String channelId) {}

    private PayingSetup preparePayingMandate(long activityId, long userId, String keyPrefix, int priceCents, int maxBudget) {
        seedBase(activityId, 0, priceCents, 10);
        var m = mandates.createDraft(userId, keyPrefix, activityId, maxBudget, Instant.now().plusSeconds(600));
        m = mandates.confirm(userId, m.id(), m.version());
        releaseTickets(activityId, 1);
        var c = mandates.claim(m.id(), "w-" + keyPrefix);
        assertNotNull(c);
        mandates.drive(c.executionId(), c.leaseOwner(), c.fence());
        String reqId = db.queryForObject("SELECT request_id FROM ux_auth_execution WHERE execution_id=?", String.class, c.executionId());
        consumePendingOutbox(reqId);
        reservations.drainActions();
        String payId = payments.createForMandate(userId, reqId).get("id").toString();
        String orderId = db.queryForObject("SELECT id FROM ux_order WHERE request_id=?", String.class, reqId);
        db.update(
            "UPDATE ux_auth_execution SET order_id=?,payment_id=?,amount_cents=?,state='PAYING',lease_owner=NULL,lease_until=NULL,next_retry_at=? WHERE execution_id=?",
            orderId, payId, priceCents, pastSeconds(1), c.executionId()
        );
        return new PayingSetup(m.id(), c.executionId(), reqId, payId, c.channelId());
    }

    private void runWithRowLockWait(
        String lockSql,
        Object lockArg,
        PayingSetup setup,
        String owner,
        Runnable mutateExpiryBeforeDrive,
        long holdMs
    ) throws Exception {
        CountDownLatch enteredDecision = new CountDownLatch(1);
        mandates.setFaultInjector(new TradeMandates.FaultInjector() {
            @Override
            public void beforeChargeDecision(String executionId) {
                enteredDecision.countDown();
            }
        });
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection blocker = rawDataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement ps = blocker.prepareStatement(lockSql)) {
                ps.setObject(1, lockArg);
                try (var rs = ps.executeQuery()) {
                    assertTrue(rs.next(), "blocker must lock target row");
                }
            }
            mutateExpiryBeforeDrive.run();
            long fence = acquireLiveLease(setup.mandateId(), setup.execId(), owner);
            Future<?> worker = pool.submit(() -> mandates.drive(setup.execId(), owner, fence));
            assertTrue(enteredDecision.await(5, TimeUnit.SECONDS), "worker must enter charge decision");
            // Confirm worker is genuinely waiting on the row lock past the expiry deadline.
            Thread.sleep(holdMs);
            blocker.rollback();
            worker.get(10, TimeUnit.SECONDS);
        } finally {
            mandates.setFaultInjector(null);
            pool.shutdownNow();
        }
    }

    @Test
    void m1R1ExpiryOrLeaseTimeoutDuringLockWaitBlocksCharge() throws Exception {
        // (a) Lock ux_payment; authorization expires during lock wait (exact Codex repro) -> 0 charges.
        var s1 = preparePayingMandate(4101, 1, "r1_pay_auth_01", 18000, 20000);
        runWithRowLockWait(
            "SELECT id FROM ux_payment WHERE id=? FOR UPDATE",
            s1.payId(), s1, "w-r1-a",
            () -> db.update("UPDATE ux_trade_authorization SET expires_at=? WHERE id=?",
                Timestamp.from(trading.now().plusMillis(350)), s1.mandateId()),
            650
        );
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=?", Integer.class, s1.channelId()),
            "M1-R1(a): expired auth during payment lock wait must not charge");
        assertNotEquals("CONSUMED", mandates.get(1, s1.mandateId()).state());

        // (b) Lock ux_activity; authorization expires during lock wait -> 0 charges.
        var s2 = preparePayingMandate(4102, 1, "r1_act_auth_02", 18000, 20000);
        runWithRowLockWait(
            "SELECT id FROM ux_activity WHERE id=? FOR UPDATE",
            4102L, s2, "w-r1-b",
            () -> db.update("UPDATE ux_trade_authorization SET expires_at=? WHERE id=?",
                Timestamp.from(trading.now().plusMillis(350)), s2.mandateId()),
            650
        );
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=?", Integer.class, s2.channelId()),
            "M1-R1(b): expired auth during activity lock wait must not charge");

        // (c) Lock ux_activity; order confirm_until expires during lock wait -> 0 charges.
        var s3 = preparePayingMandate(4103, 1, "r1_act_ord_03", 18000, 20000);
        runWithRowLockWait(
            "SELECT id FROM ux_activity WHERE id=? FOR UPDATE",
            4103L, s3, "w-r1-c",
            () -> db.update("UPDATE ux_order SET confirm_until=? WHERE request_id=?",
                Timestamp.from(trading.now().plusMillis(350)), s3.reqId()),
            650
        );
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=?", Integer.class, s3.channelId()),
            "M1-R1(c): expired order during activity lock wait must not charge");

        // (d) Lock ux_payment; execution lease expires during lock wait -> old owner exits, 0 charges.
        var s4 = preparePayingMandate(4104, 1, "r1_pay_lse_04", 18000, 20000);
        CountDownLatch entered4 = new CountDownLatch(1);
        mandates.setFaultInjector(new TradeMandates.FaultInjector() {
            @Override
            public void beforeChargeDecision(String executionId) {
                entered4.countDown();
            }
        });
        ExecutorService p4 = Executors.newSingleThreadExecutor();
        try (Connection blocker = rawDataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement ps = blocker.prepareStatement("SELECT id FROM ux_payment WHERE id=? FOR UPDATE")) {
                ps.setString(1, s4.payId());
                try (var rs = ps.executeQuery()) { assertTrue(rs.next()); }
            }
            long fence4 = acquireLiveLease(s4.mandateId(), s4.execId(), "w-r1-d");
            db.update("UPDATE ux_auth_execution SET lease_until=? WHERE execution_id=?",
                Timestamp.from(trading.now().plusMillis(350)), s4.execId());
            Future<?> w4 = p4.submit(() -> mandates.drive(s4.execId(), "w-r1-d", fence4));
            assertTrue(entered4.await(5, TimeUnit.SECONDS));
            Thread.sleep(650);
            blocker.rollback();
            w4.get(10, TimeUnit.SECONDS);
        } finally {
            mandates.setFaultInjector(null);
            p4.shutdownNow();
        }
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=?", Integer.class, s4.channelId()),
            "M1-R1(d): stale lease after payment lock wait must not charge");
        assertEquals("PAYING", db.queryForObject("SELECT state FROM ux_auth_execution WHERE execution_id=?", String.class, s4.execId()));

        // (e) Control: brief lock wait well within deadlines -> succeeds cleanly.
        var s5 = preparePayingMandate(4105, 1, "r1_ctrl_ok_05", 18000, 20000);
        runWithRowLockWait(
            "SELECT id FROM ux_payment WHERE id=? FOR UPDATE",
            s5.payId(), s5, "w-r1-e",
            () -> {},
            120
        );
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=? AND outcome='CHARGED'", Integer.class, s5.channelId()));
        assertEquals("CONSUMED", mandates.get(1, s5.mandateId()).state());

        // (f) Control: charge already committed, response lost, THEN auth expires -> recovery still converges to CONSUMED.
        var s6 = preparePayingMandate(4106, 1, "r1_ctrl_rec_06", 18000, 20000);
        ledger.setFaultInjector(new MandateLedger.FaultInjector() {
            @Override
            public void afterCommit(MandateLedger.ChargeRecord record) {
                throw new MandateLedger.ChargeResponseLostException(record);
            }
        });
        long fence6 = acquireLiveLease(s6.mandateId(), s6.execId(), "w-r1-f");
        mandates.drive(s6.execId(), "w-r1-f", fence6);
        ledger.setFaultInjector(null);
        db.update("UPDATE ux_trade_authorization SET expires_at=? WHERE id=?", pastSeconds(5), s6.mandateId());
        recoverExec(s6.execId());
        assertEquals("CONSUMED", mandates.get(1, s6.mandateId()).state());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=? AND outcome='CHARGED'", Integer.class, s6.channelId()));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_payment_receipt WHERE channel_id=? AND outcome='APPLIED'", Integer.class, s6.channelId()));
    }

    @Test
    void m1R2MismatchedPaymentBindingBlocksChargeAndRecoveryWithoutTouchingManualOrder() {
        // Case A: empty charge ledger + execution.payment_id corrupted to point to same-user same-amount manual order on activity 4202.
        var sA = preparePayingMandate(4201, 1, "r2_empty_0001", 18000, 20000);
        seedBase(4202, 5, 18000, 10);
        var manualA = trading.accept(1, "manual_r2_a_01", 4202, true);
        String manualPayA = payments.create(1, manualA.id()).get("id").toString();

        db.update("UPDATE ux_auth_execution SET payment_id=? WHERE execution_id=?", manualPayA, sA.execId());
        recoverExec(sA.execId());

        assertEquals("REVIEW", mandates.get(1, sA.mandateId()).state());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=?", Integer.class, sA.channelId()),
            "M1-R2(A): must not write charge for mismatched payment");
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_payment_receipt WHERE payment_id=?", Integer.class, manualPayA),
            "M1-R2(A): must not write receipt on manual payment");
        assertEquals("PENDING_CONFIRM", trading.order(1, manualA.id()).get("state"),
            "M1-R2(A): unrelated manual order must stay PENDING_CONFIRM");
        assertEquals("OPEN", payments.get(1, manualPayA).get("state"));
        assertEquals("PENDING_CONFIRM", trading.order(1, sA.reqId()).get("state"));

        // Case B: pre-existing CHARGED ledger row + corrupted payment_id pointing to manual order on activity 4204 -> REVIEW, preserve ledger, no receipt, manual order untouched.
        var sB = preparePayingMandate(4203, 1, "r2_charged_02", 18000, 20000);
        seedBase(4204, 5, 18000, 10);
        var manualB = trading.accept(1, "manual_r2_b_02", 4204, true);
        String manualPayB = payments.create(1, manualB.id()).get("id").toString();

        db.update("UPDATE ux_auth_execution SET payment_id=?,state='UNKNOWN' WHERE execution_id=?", manualPayB, sB.execId());
        db.update("INSERT INTO ux_sandbox_charge(channel_id,execution_id,payment_id,amount_cents,outcome,created_at) VALUES(?,?,?,18000,'CHARGED',CURRENT_TIMESTAMP(3))",
            sB.channelId(), sB.execId(), manualPayB);
        recoverExec(sB.execId());

        assertEquals("REVIEW", mandates.get(1, sB.mandateId()).state());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_sandbox_charge WHERE channel_id=? AND outcome='CHARGED'", Integer.class, sB.channelId()),
            "M1-R2(B): original charge ledger row must be preserved without re-charging");
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_payment_receipt WHERE payment_id=?", Integer.class, manualPayB),
            "M1-R2(B): must not write erroneous receipt on manual payment");
        assertEquals("PENDING_CONFIRM", trading.order(1, manualB.id()).get("state"),
            "M1-R2(B): unrelated manual order must stay PENDING_CONFIRM");
        assertEquals("OPEN", payments.get(1, manualPayB).get("state"));
        assertEquals("PENDING_CONFIRM", trading.order(1, sB.reqId()).get("state"));

        // Case B2: direct receipt-transaction guard rejects mismatched expectedRequestId / expectedActivityId before touching order/receipt.
        assertEquals("PAYMENT_REQUEST_MISMATCH", assertThrows(Problem.class,
            () -> payments.receivedFromMandateLedger(1, manualPayA, "agt_c_direct_r2_guard", 18000, sA.reqId(), 4201L)).code);
        assertEquals("PAYMENT_ACTIVITY_MISMATCH", assertThrows(Problem.class,
            () -> payments.receivedFromMandateLedger(1, manualPayA, "agt_c_direct_r2_act", 18000, manualA.id(), 4201L)).code);
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ux_payment_receipt WHERE payment_id=?", Integer.class, manualPayA));
        assertEquals("PENDING_CONFIRM", trading.order(1, manualA.id()).get("state"));

        // Case C: control with correct binding + lost response recovers cleanly to CONSUMED.
        var sC = preparePayingMandate(4205, 1, "r2_ctrl_ok_03", 18000, 20000);
        ledger.setFaultInjector(new MandateLedger.FaultInjector() {
            @Override
            public void afterCommit(MandateLedger.ChargeRecord record) {
                throw new MandateLedger.ChargeResponseLostException(record);
            }
        });
        long fenceC = acquireLiveLease(sC.mandateId(), sC.execId(), "w-r2-ctrl");
        mandates.drive(sC.execId(), "w-r2-ctrl", fenceC);
        ledger.setFaultInjector(null);
        recoverExec(sC.execId());
        assertEquals("CONSUMED", mandates.get(1, sC.mandateId()).state());
        assertEquals("CONFIRMED", trading.order(1, sC.reqId()).get("state"));
        assertEquals("PENDING_CONFIRM", trading.order(1, manualA.id()).get("state"));
        assertEquals("PENDING_CONFIRM", trading.order(1, manualB.id()).get("state"));
    }
}
