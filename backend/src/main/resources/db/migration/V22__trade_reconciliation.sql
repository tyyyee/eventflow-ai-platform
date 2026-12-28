CREATE TABLE ux_trade_reconcile_cursor (
    mode VARCHAR(16) NOT NULL,
    partition_id INT NOT NULL,
    last_id VARCHAR(64) NOT NULL DEFAULT '',
    owner VARCHAR(36) NULL,
    lease_until TIMESTAMP(3) NULL,
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (mode, partition_id)
);

CREATE TABLE ux_trade_reconcile_issue (
    mode VARCHAR(16) NOT NULL,
    user_id BIGINT NOT NULL,
    request_id VARCHAR(64) NOT NULL,
    kind VARCHAR(128) NOT NULL,
    status VARCHAR(24) NOT NULL,
    detail VARCHAR(512) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    error_code VARCHAR(120) NULL,
    first_seen TIMESTAMP(3) NOT NULL,
    last_seen TIMESTAMP(3) NOT NULL,
    resolved_at TIMESTAMP(3) NULL,
    PRIMARY KEY (mode, user_id, request_id, kind)
);

CREATE INDEX ux_reconcile_issue_status ON ux_trade_reconcile_issue(mode, status, last_seen);
