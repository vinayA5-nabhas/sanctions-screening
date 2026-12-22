-- Synthetic customer portfolio enrolled in ongoing sanctions monitoring
CREATE TABLE monitored_customers (
    id                   BIGSERIAL    PRIMARY KEY,
    external_customer_id VARCHAR(64)  NOT NULL UNIQUE,
    full_name            TEXT         NOT NULL,
    dob_year             INTEGER,
    nationality          TEXT,
    country              TEXT,
    entity_type          VARCHAR(32),
    active               BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_monitored_customers_active
    ON monitored_customers (active)
    WHERE active = TRUE;

-- Alerts generated when ongoing re-screening matches a stored customer against ADDED/CHANGED diff entries
CREATE TABLE rescreening_alerts (
    id               BIGSERIAL     PRIMARY KEY,
    snapshot_id      BIGINT        NOT NULL REFERENCES snapshots(id) ON DELETE CASCADE,
    customer_id      BIGINT        NOT NULL REFERENCES monitored_customers(id) ON DELETE CASCADE,
    matched_uid      VARCHAR(64)   NOT NULL,
    diff_change_type VARCHAR(16)   NOT NULL CHECK (diff_change_type IN ('ADDED', 'CHANGED')),
    score            NUMERIC(5,4)  NOT NULL,
    reason_codes     JSONB         NOT NULL DEFAULT '[]'::jsonb,
    audit_seq_no     BIGINT        NOT NULL REFERENCES audit_ledger(seq_no),
    status           VARCHAR(24)   NOT NULL DEFAULT 'OPEN'
                     CHECK (status IN ('OPEN', 'CONFIRMED_HIT', 'FALSE_POSITIVE')),
    reviewer_note    TEXT,
    created_at       TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    reviewed_at      TIMESTAMPTZ,
    UNIQUE (snapshot_id, customer_id, matched_uid)
);

CREATE INDEX idx_rescreening_alerts_status_created
    ON rescreening_alerts (status, created_at DESC);

CREATE INDEX idx_rescreening_alerts_snapshot
    ON rescreening_alerts (snapshot_id);
