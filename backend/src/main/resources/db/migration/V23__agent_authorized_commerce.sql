-- M1: Agent-authorized waitlist commerce (single-DB LEGACY mode, feature-flagged default OFF).
-- No FK from ux_trade_authorization to hot ux_activity row.
-- Existing V1-V22 tables keep intact checksums; normal requests leave mandate_max_amount_cents NULL.

CREATE TABLE ux_trade_authorization (
    id VARCHAR(36) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    activity_id BIGINT NOT NULL,
    create_key VARCHAR(64) NOT NULL,
    payload_hash CHAR(64) NOT NULL,
    quantity TINYINT NOT NULL DEFAULT 1,
    currency CHAR(3) NOT NULL DEFAULT 'CNY',
    max_amount_cents INT NOT NULL,
    state VARCHAR(24) NOT NULL DEFAULT 'PENDING_CONFIRM',
    reason VARCHAR(64) NULL,
    used_count TINYINT NOT NULL DEFAULT 0,
    attempt_count INT NOT NULL DEFAULT 0,
    version BIGINT NOT NULL DEFAULT 0,
    active_execution_id VARCHAR(36) NULL,
    confirmed_at TIMESTAMP(3) NULL,
    cancel_requested_at TIMESTAMP(3) NULL,
    finished_at TIMESTAMP(3) NULL,
    expires_at TIMESTAMP(3) NOT NULL,
    next_retry_at TIMESTAMP(3) NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    open_slot TINYINT GENERATED ALWAYS AS (
        CASE WHEN state IN ('PENDING_CONFIRM', 'ACTIVE', 'EXECUTING', 'REVIEW') THEN 1 ELSE NULL END
    ) STORED,
    CONSTRAINT ux_auth_user_create_uk UNIQUE (user_id, create_key),
    CONSTRAINT ux_auth_open_slot_uk UNIQUE (user_id, activity_id, open_slot),
    CONSTRAINT ux_auth_qty_chk CHECK (quantity = 1),
    CONSTRAINT ux_auth_ccy_chk CHECK (currency = 'CNY'),
    CONSTRAINT ux_auth_max_amt_chk CHECK (max_amount_cents > 0),
    CONSTRAINT ux_auth_state_chk CHECK (state IN (
        'PENDING_CONFIRM', 'ACTIVE', 'EXECUTING', 'REVIEW',
        'CONSUMED', 'REVOKED', 'EXPIRED', 'CONFLICT', 'CLOSED', 'REFUNDED'
    )),
    CONSTRAINT ux_auth_used_chk CHECK (used_count IN (0, 1)),
    CONSTRAINT ux_auth_used_state_chk CHECK (
        (used_count = 1 AND state = 'CONSUMED') OR (used_count = 0 AND state <> 'CONSUMED')
    ),
    CONSTRAINT ux_auth_attempt_chk CHECK (attempt_count >= 0),
    CONSTRAINT ux_auth_version_chk CHECK (version >= 0)
);

CREATE INDEX ux_auth_state_expires ON ux_trade_authorization(state, expires_at, id);
CREATE INDEX ux_auth_state_retry ON ux_trade_authorization(state, next_retry_at, id);

CREATE TABLE ux_auth_execution (
    execution_id VARCHAR(36) PRIMARY KEY,
    authorization_id VARCHAR(36) NOT NULL,
    attempt_no INT NOT NULL,
    request_key VARCHAR(64) NOT NULL,
    channel_id VARCHAR(64) NOT NULL,
    request_id VARCHAR(36) NULL,
    order_id VARCHAR(36) NULL,
    payment_id VARCHAR(36) NULL,
    amount_cents INT NULL,
    state VARCHAR(24) NOT NULL DEFAULT 'CLAIMED',
    reason VARCHAR(64) NULL,
    lease_owner VARCHAR(36) NULL,
    lease_until TIMESTAMP(3) NULL,
    fence BIGINT NOT NULL DEFAULT 1,
    retry_count INT NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMP(3) NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    finished_at TIMESTAMP(3) NULL,
    CONSTRAINT ux_exec_auth_fk FOREIGN KEY (authorization_id) REFERENCES ux_trade_authorization(id),
    CONSTRAINT ux_exec_attempt_uk UNIQUE (authorization_id, attempt_no),
    CONSTRAINT ux_exec_req_key_uk UNIQUE (request_key),
    CONSTRAINT ux_exec_channel_uk UNIQUE (channel_id),
    CONSTRAINT ux_exec_req_id_uk UNIQUE (request_id),
    CONSTRAINT ux_exec_order_id_uk UNIQUE (order_id),
    CONSTRAINT ux_exec_payment_id_uk UNIQUE (payment_id),
    CONSTRAINT ux_exec_attempt_chk CHECK (attempt_no >= 1),
    CONSTRAINT ux_exec_amt_chk CHECK (amount_cents IS NULL OR amount_cents >= 0),
    CONSTRAINT ux_exec_state_chk CHECK (state IN (
        'CLAIMED', 'ACCEPTED', 'ORDERED', 'PAYING', 'UNKNOWN', 'REFUND_PENDING', 'REVIEW',
        'NO_TRADE', 'CONFLICT', 'CLOSED', 'APPLIED', 'REFUNDED'
    )),
    CONSTRAINT ux_exec_lease_pair_chk CHECK (
        (lease_owner IS NULL AND lease_until IS NULL) OR (lease_owner IS NOT NULL AND lease_until IS NOT NULL)
    ),
    CONSTRAINT ux_exec_fence_chk CHECK (fence >= 1),
    CONSTRAINT ux_exec_retry_chk CHECK (retry_count >= 0)
);

CREATE INDEX ux_auth_exec_ready ON ux_auth_execution(state, next_retry_at, lease_until, execution_id);

ALTER TABLE ux_request ADD COLUMN mandate_max_amount_cents INT NULL;
ALTER TABLE ux_request ADD CONSTRAINT ux_req_mandate_max_chk CHECK (mandate_max_amount_cents IS NULL OR mandate_max_amount_cents > 0);

ALTER TABLE ux_waitlist ADD COLUMN authorization_id VARCHAR(36) NULL;
ALTER TABLE ux_waitlist ADD CONSTRAINT ux_waitlist_auth_uk UNIQUE (authorization_id);
ALTER TABLE ux_waitlist ADD CONSTRAINT ux_waitlist_auth_fk FOREIGN KEY (authorization_id) REFERENCES ux_trade_authorization(id);

-- Append-only simulated provider charge ledger. Distinct from ux_payment_receipt so
-- "provider charged, callback/response lost" is reproducible and queryable.
CREATE TABLE ux_sandbox_charge (
    channel_id VARCHAR(64) PRIMARY KEY,
    execution_id VARCHAR(36) NOT NULL,
    payment_id VARCHAR(36) NOT NULL,
    amount_cents INT NOT NULL,
    outcome VARCHAR(16) NOT NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CONSTRAINT ux_charge_exec_uk UNIQUE (execution_id),
    CONSTRAINT ux_charge_payment_uk UNIQUE (payment_id),
    CONSTRAINT ux_charge_exec_fk FOREIGN KEY (execution_id) REFERENCES ux_auth_execution(execution_id),
    CONSTRAINT ux_charge_payment_fk FOREIGN KEY (payment_id) REFERENCES ux_payment(id),
    CONSTRAINT ux_charge_amt_chk CHECK (amount_cents >= 0),
    CONSTRAINT ux_charge_outcome_chk CHECK (outcome IN ('CHARGED', 'DECLINED'))
);
