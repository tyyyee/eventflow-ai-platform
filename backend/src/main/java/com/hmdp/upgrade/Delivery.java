package com.hmdp.upgrade;

import static com.hmdp.upgrade.PipelineMetrics.Stage.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import java.sql.Timestamp;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class Delivery {
    @Autowired(required = false)
    private PipelineMetrics telemetry = new PipelineMetrics();

    private final JdbcTemplate db;
    private final Transactions tx;
    private final Trading trading;
    private final OrderMessages messages;
    private final ObjectMapper json;
    private final Admission admission;
    private final Reservations reservations;
    private final String topic;
    private final boolean jobs;

    @Value("${upgrade.core32.enabled:false}")
    private boolean core32;

    @Value("${upgrade.relay-batch:20}")
    private int relayBatch = 20;

    @Value("${upgrade.relay-window:1}")
    private int relayWindow = 1;

    @Value("${upgrade.relay-delay-ms:100}")
    private long relayDelay = 100;

    @Value("${upgrade.repair-delay-ms:1000}")
    private long repairDelay = 1000;

    @Value("${upgrade.compact-transactions:true}")
    private boolean compactTransactions = true;

    @Value("${upgrade.group:qupiao-orders-v2}")
    private String group;

    @Autowired(required = false)
    private Faults faults;

    private record Pending(Map<String, Object> row, CompletableFuture<Void> sent) {}

    public Delivery(
        JdbcTemplate db,
        Transactions tx,
        Trading trading,
        OrderMessages messages,
        ObjectMapper json,
        Admission admission,
        Reservations reservations,
        @Value("${upgrade.topic}") String topic,
        @Value("${upgrade.jobs:true}") boolean jobs
    ) {
        this.db = db;
        this.tx = tx;
        this.trading = trading;
        this.messages = messages;
        this.json = json;
        this.admission = admission;
        this.reservations = reservations;
        this.topic = topic;
        this.jobs = jobs;
    }

    @PostConstruct
    void validateSettings() {
        if (relayBatch < 1 || relayBatch > 500 || relayWindow < 1 || relayWindow > 8
            || relayDelay < 10 || repairDelay < 10) {
            throw new IllegalArgumentException("invalid bounded delivery settings");
        }
    }

    Map<String, Object> settings() {
        return Map.of(
            "batch", relayBatch,
            "sendWindow", relayWindow,
            "relayDelayMs", relayDelay,
            "repairDelayMs", repairDelay
        );
    }

    @PostConstruct
    void subscribe() {
        if (jobs && !core32) {
            messages.subscribe(topic, group, this::consume);
        }
    }

    public Map<String, Object> claim() {
        return telemetry.measure(OUTBOX_CLAIM, () -> tx.run(() -> {
            var rows = db.queryForList(
                "SELECT * FROM ux_outbox WHERE sent_at IS NULL AND next_at<=CURRENT_TIMESTAMP(3) "
                    + "AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP(3)) "
                    + "ORDER BY next_at LIMIT 1 FOR UPDATE SKIP LOCKED"
            );
            if (rows.isEmpty()) {
                return null;
            }
            var row = rows.get(0);
            String owner = Trading.uuid();
            db.update(
                "UPDATE ux_outbox SET owner=?,lease_until=?,attempts=attempts+1 WHERE id=?",
                owner,
                Timestamp.from(trading.now().plusSeconds(15)),
                row.get("id")
            );
            row.put("owner", owner);
            return row;
        }));
    }

    public boolean acknowledge(String id, String owner) {
        return db.update(
            "UPDATE ux_outbox SET sent_at=CURRENT_TIMESTAMP(3),owner=NULL,lease_until=NULL WHERE id=? AND owner=? AND sent_at IS NULL",
            id,
            owner
        ) == 1;
    }

    @Scheduled(fixedDelayString = "${upgrade.relay-delay-ms:100}")
    public void relay() {
        if (!jobs || core32) {
            return;
        }
        telemetry.measure(RELAY_CYCLE, () -> {
            relayBatch();
            return null;
        });
    }

    private void relayBatch() {
        var pending = new ArrayDeque<Pending>();
        boolean failed = false;
        for (int i = 0; i < relayBatch && !failed; i++) {
            Map<String, Object> row = claim();
            if (row == null) {
                break;
            }
            try {
                pending.addLast(publish(row));
            } catch (Exception error) {
                retry(row, error);
                failed = true;
            }
            if (pending.size() >= relayWindow) {
                failed = !complete(pending.removeFirst()) || failed;
            }
        }
        // Already-published messages must each be acknowledged or made retryable.
        // No unbounded executor/queue; at most relayWindow futures are retained.
        while (!pending.isEmpty()) {
            complete(pending.removeFirst());
        }
    }

    private Pending publish(Map<String, Object> row) throws Exception {
        telemetry.age(OUTBOX_AGE, ((Timestamp) row.get("created_at")).getTime());
        var event = new Trading.Event(
            1,
            (String) row.get("id"),
            (String) row.get("request_id"),
            ((Number) row.get("activity_id")).longValue()
        );
        String body = json.writeValueAsString(event);
        long began = System.nanoTime();
        try {
            var future = messages.send(topic, "" + event.activityId(), body);
            future.whenComplete((result, error) -> telemetry.record(MQ_SEND, System.nanoTime() - began, error == null));
            return new Pending(row, future);
        } catch (RuntimeException error) {
            telemetry.record(MQ_SEND, System.nanoTime() - began, false);
            throw error;
        }
    }

    private boolean complete(Pending pending) {
        var row = pending.row();
        try {
            pending.sent().get(6, TimeUnit.SECONDS);
            if (faults != null) {
                faults.hit("send-before-mark");
            }
            acknowledge((String) row.get("id"), (String) row.get("owner"));
            return true;
        } catch (Exception error) {
            retry(row, error);
            return false;
        }
    }

    private void retry(Map<String, Object> row, Exception error) {
        if (error instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
        int attempt = ((Number) row.get("attempts")).intValue();
        long delay = Math.min(60, 1L << Math.min(6, attempt));
        db.update(
            "UPDATE ux_outbox SET owner=NULL,lease_until=NULL,next_at=? WHERE id=? AND owner=? AND sent_at IS NULL",
            Timestamp.from(trading.now().plusSeconds(delay)),
            row.get("id"),
            row.get("owner")
        );
    }

    public void consume(OrderMessages.Received record) throws Exception {
        Trading.Event event;
        try {
            event = json.readValue(record.body(), Trading.Event.class);
            if (event == null || event.schemaVersion() != 1 || event.activityId() <= 0
                || event.eventId() == null || event.requestId() == null
                || !Long.toString(event.activityId()).equals(record.key())) {
                throw new IllegalArgumentException();
            }
        } catch (Exception malformed) {
            isolate(record, "INVALID_EVENT");
            return;
        }
        telemetry.age(MQ_RECORD_AGE, record.timestamp());
        Trading.Request result;
        try {
            result = trading.process(event);
        } catch (Problem invalid) {
            if (invalid.status != 400 && invalid.status != 404) {
                throw invalid;
            }
            isolate(record, invalid.code);
            return;
        }
        String reason = compactTransactions
            ? result.reason()
            : telemetry.measure(
                SQL_POST_COMMIT_READ,
                () -> (String) db.queryForMap("SELECT reason FROM ux_request WHERE id=?", event.requestId()).get("reason")
            );
        if ("SOLD_OUT".equals(reason)) {
            try {
                admission.soldOut(event.activityId());
            } catch (DataAccessException unavailable) {
                // Optional short-lived hint.
            }
        }
        // The transaction already persisted reservation actions. Redis repair runs
        // independently; an outage must not hold message acknowledgement hostage.
        if (faults != null) {
            faults.hit("commit-before-ack");
        }
    }

    private void isolate(OrderMessages.Received record, String reason) {
        tx.run(() -> {
            MqPoison.persist(db, record, reason);
            return null;
        });
    }

    public List<Map<String, Object>> quarantined() {
        return db.queryForList(
            "SELECT id,topic,broker,queue_id,offset_id,reason,created_at FROM ux_mq_poison ORDER BY created_at DESC LIMIT 100"
        );
    }

    public void replay(long actor, String event) {
        tx.run(() -> {
            if (db.update(
                "UPDATE ux_outbox SET sent_at=NULL,owner=NULL,lease_until=NULL,next_at=CURRENT_TIMESTAMP(3) WHERE id=?",
                event
            ) != 1) {
                throw new Problem(404, "EVENT_NOT_FOUND");
            }
            db.update(
                "INSERT INTO ux_audit(id,actor,action,target,created_at) VALUES(?,?,'REPLAY',?,CURRENT_TIMESTAMP(3))",
                Trading.uuid(),
                actor,
                event
            );
            return null;
        });
    }

    @Scheduled(fixedDelay = 1000)
    public void expire() {
        if (!jobs || core32) {
            return;
        }
        trading.expireRequests();
        telemetry.measure(RECONCILE_CYCLE, () -> reservations.reconcileStale());
    }

    @Scheduled(fixedDelayString = "${upgrade.repair-delay-ms:1000}")
    public void repair() {
        if (jobs && !core32) {
            telemetry.measure(REPAIR_CYCLE, () -> reservations.drainActions());
        }
    }
}
