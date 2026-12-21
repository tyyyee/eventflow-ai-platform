-- Decouple high-concurrency intake table ux_request from physical FK lock on hot ux_activity row.
-- In InnoDB (both RC and RR), INSERT INTO ux_request with a physical FK acquires an implicit
-- S,REC_NOT_GAP lock on ux_activity, blocking behind the order consumer's ux_activity FOR UPDATE lock.
-- Referential integrity remains enforced by Trading.activityRead(), ux_reservation_epoch FK,
-- Trading.invariants(), and ux_order's physical FK on ux_activity(id).
SET @ux_request_activity_fk = (
    SELECT CONSTRAINT_NAME
    FROM information_schema.KEY_COLUMN_USAGE
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'ux_request'
      AND COLUMN_NAME = 'activity_id'
      AND REFERENCED_TABLE_NAME = 'ux_activity'
    LIMIT 1
);
SET @drop_fk_sql = IF(
    @ux_request_activity_fk IS NOT NULL,
    CONCAT('ALTER TABLE ux_request DROP FOREIGN KEY `', @ux_request_activity_fk, '`'),
    'SELECT 1'
);
PREPARE drop_ux_request_activity_fk FROM @drop_fk_sql;
EXECUTE drop_ux_request_activity_fk;
DEALLOCATE PREPARE drop_ux_request_activity_fk;
