package com.eventflow;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Reproducible real-MySQL Flyway verification for M0 (V1..V22 empty migration, V21 snapshot upgrade,
 * checksum preservation, historical row preservation, and live reconciliation smoke checks).
 * Run via backend/scripts/verify-m0-migration.ps1.
 */
@EnabledIfEnvironmentVariable(named = "M0_MIGRATION_VERIFY", matches = "true")
class M0MigrationVerificationTest {
    private static Map<String, Integer> checksums(Flyway flyway) {
        var map = new LinkedHashMap<String, Integer>();
        for (MigrationInfo info : flyway.info().applied()) {
            map.put(info.getVersion().getVersion(), info.getChecksum());
        }
        return map;
    }

    private static void verifySchema(JdbcTemplate db, String label) {
        Integer tables = db.queryForObject(
            "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('ux_trade_reconcile_cursor','ux_trade_reconcile_issue')",
            Integer.class
        );
        Integer idx = db.queryForObject(
            "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='ux_trade_reconcile_issue' AND index_name='ux_reconcile_issue_status'",
            Integer.class
        );
        Integer reqActivityFk = db.queryForObject(
            "SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='ux_request' AND COLUMN_NAME='activity_id' AND REFERENCED_TABLE_NAME='ux_activity'",
            Integer.class
        );
        Integer orderActivityFk = db.queryForObject(
            "SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='ux_order' AND COLUMN_NAME='activity_id' AND REFERENCED_TABLE_NAME='ux_activity'",
            Integer.class
        );
        Integer epochActivityFk = db.queryForObject(
            "SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='ux_reservation_epoch' AND COLUMN_NAME='activity_id' AND REFERENCED_TABLE_NAME='ux_activity'",
            Integer.class
        );
        assertEquals(2, tables, label + " reconcile tables");
        assertTrue(idx != null && idx >= 1, label + " ux_reconcile_issue_status index");
        assertEquals(0, reqActivityFk, label + " ux_request -> ux_activity FK must stay dropped");
        assertEquals(1, orderActivityFk, label + " ux_order -> ux_activity FK must stay present");
        assertEquals(1, epochActivityFk, label + " ux_reservation_epoch -> ux_activity FK must stay present");
    }

    @Test
    void emptyAndV21SnapshotMigrateToV22WithIntactChecksumsAndLiveReconciliation() {
        String emptyUrl = System.getenv("M0_EMPTY_URL");
        String snapUrl = System.getenv("M0_SNAP_URL");
        String user = System.getenv("M0_DB_USER");
        String pass = System.getenv("M0_DB_PASS");
        assertNotNull(emptyUrl, "M0_EMPTY_URL is required");
        assertNotNull(snapUrl, "M0_SNAP_URL is required");
        assertNotNull(user, "M0_DB_USER is required");
        assertNotNull(pass, "M0_DB_PASS is required");

        // 1. Empty DB -> V1..V22
        var emptyDs = new DriverManagerDataSource(emptyUrl, user, pass);
        var emptyFlyway = Flyway.configure().dataSource(emptyDs).load();
        var emptyRes = emptyFlyway.migrate();
        assertEquals(22, emptyRes.migrationsExecuted);
        assertEquals(22, emptyFlyway.info().applied().length);
        verifySchema(new JdbcTemplate(emptyDs), "EMPTY->V22");
        var emptyChecksums = checksums(emptyFlyway);

        // 2. V21 snapshot -> populate realistic history -> upgrade to V22
        var snapDs = new DriverManagerDataSource(snapUrl, user, pass);
        var v21Flyway = Flyway.configure().dataSource(snapDs).target("21").load();
        assertEquals(21, v21Flyway.migrate().migrationsExecuted);
        var beforeChecksums = checksums(v21Flyway);

        var db = new JdbcTemplate(snapDs);
        var tx = new Transactions(new DataSourceTransactionManager(snapDs));
        var trading = new Trading(db, tx);
        ReflectionTestUtils.setField(trading, "closeTasks", new CloseTasks(db));
        var payments = new Payments(db, tx, trading);

        Instant now = Instant.now();
        db.update(
            "INSERT INTO ux_account(id,username,display_name,password_hash,created_at) VALUES(5001,'m0user','M0User','hash',?)",
            Timestamp.from(now)
        );
        db.update(
            "INSERT INTO ux_activity(id,capacity,available,price_cents,starts_at,ends_at,process_until) VALUES(9001,10,10,1990,?,?,?)",
            Timestamp.from(now.minusSeconds(60)),
            Timestamp.from(now.plusSeconds(3600)),
            Timestamp.from(now.plusSeconds(3900))
        );
        db.update(
            "INSERT INTO ux_assistant_session(id,user_id,state_json,created_at,updated_at) VALUES('sess-m0',5001,'{}',?,?)",
            Timestamp.from(now), Timestamp.from(now)
        );
        db.update(
            "INSERT INTO ux_assistant_run(id,session_id,user_id,request_key,message,status,mode,checkpoint_json,created_at,deadline) VALUES('run-m0','sess-m0',5001,'m0_run_key_1','hello','SUCCEEDED','stub','{}',?,?)",
            Timestamp.from(now), Timestamp.from(now.plusSeconds(60))
        );
        db.update(
            "INSERT INTO ux_waitlist(id,activity_id,user_id,state,request_key,created_at,updated_at) VALUES('wl-m0',9001,5001,'WAITING','wl_m0_key_001',?,?)",
            Timestamp.from(now), Timestamp.from(now)
        );
        var reqPaid = trading.accept(5001, "m0_order_paid_1", 9001, true);
        var pay = payments.create(5001, reqPaid.id());
        payments.received(5001, pay.get("id").toString(), "m0_chan_paid_001", 1990);

        var reqStale = trading.accept(5002, "m0_stale_outbox_1", 9001, false);
        db.update("UPDATE ux_request SET created_at=? WHERE id=?", Timestamp.from(now.minusSeconds(60)), reqStale.id());
        db.update("DELETE FROM ux_outbox WHERE request_id=?", reqStale.id());

        var v22Flyway = Flyway.configure().dataSource(snapDs).load();
        assertEquals(1, v22Flyway.migrate().migrationsExecuted);
        assertEquals(22, v22Flyway.info().applied().length);
        var afterChecksums = checksums(v22Flyway);
        for (var entry : beforeChecksums.entrySet()) {
            assertEquals(entry.getValue(), afterChecksums.get(entry.getKey()), "V" + entry.getKey() + " checksum changed");
            assertEquals(entry.getValue(), emptyChecksums.get(entry.getKey()), "V" + entry.getKey() + " differs from empty DB");
        }
        verifySchema(db, "V21->V22");
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_assistant_session WHERE id='sess-m0'", Integer.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_assistant_run WHERE id='run-m0'", Integer.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_waitlist WHERE id='wl-m0' AND state='WAITING'", Integer.class));
        assertEquals("CONFIRMED", db.queryForObject("SELECT state FROM ux_order WHERE request_id=?", String.class, reqPaid.id()));

        // 3. Live MySQL reconciliation checks (repair -> recheck -> resolve + MANUAL guard + R1 paid-without-receipt guard)
        var source = new LegacyTradeReconciliation(db, tx, trading, null);
        var audit = new TradeReconciliation(db, List.of(source));
        audit.sweep(source, 0, 50);
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ux_outbox WHERE request_id=?", Integer.class, reqStale.id()));
        assertEquals(
            "REPAIR_PENDING",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='OUTBOX_MISSING'", String.class, reqStale.id())
        );
        audit.sweep(source, 0, 50);
        assertEquals(
            "RESOLVED",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='OUTBOX_MISSING'", String.class, reqStale.id())
        );
        assertEquals(
            "WAITING",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='OUTBOX_PENDING'", String.class, reqStale.id())
        );

        // R1 live MySQL check: anomalous PAID payment without receipt + expired PENDING_CONFIRM order must NOT close or restore stock.
        var reqPaidNoReceipt = trading.accept(5003, "m0_paid_noreceipt_1", 9001, true);
        var pay2 = payments.create(5003, reqPaidNoReceipt.id());
        db.update("UPDATE ux_payment SET state='PAID' WHERE id=?", pay2.get("id"));
        db.update("UPDATE ux_order SET confirm_until=? WHERE request_id=?", Timestamp.from(now.minusSeconds(5)), reqPaidNoReceipt.id());
        int availBefore = db.queryForObject("SELECT available FROM ux_activity WHERE id=9001", Integer.class);
        audit.sweep(source, 0, 50);
        audit.sweep(source, 0, 50);
        assertEquals("PENDING_CONFIRM", trading.order(5003, reqPaidNoReceipt.id()).get("state"));
        assertEquals(availBefore, db.queryForObject("SELECT available FROM ux_activity WHERE id=9001", Integer.class));
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='PAID_WITHOUT_RECEIPT'", String.class, reqPaidNoReceipt.id())
        );

        // Manual stock mismatch does not overwrite stock.
        db.update("UPDATE ux_activity SET available=6 WHERE id=9001");
        audit.sweep(source, 0, 50);
        assertEquals(
            "MANUAL",
            db.queryForObject("SELECT status FROM ux_trade_reconcile_issue WHERE request_id=? AND kind='STOCK_TOTAL_MISMATCH'", String.class, reqPaid.id())
        );
        assertEquals(6, db.queryForObject("SELECT available FROM ux_activity WHERE id=9001", Integer.class));
        System.out.println("V22_CHECKSUM=" + afterChecksums.get("22"));
    }
}
