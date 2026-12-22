CREATE EXTENSION IF NOT EXISTS pg_trgm;
CREATE EXTENSION IF NOT EXISTS fuzzystrmatch;

-- 1. Versioned snapshots of OFAC feeds
CREATE TABLE snapshots (
    id                  BIGSERIAL PRIMARY KEY,
    source_name         VARCHAR(64)  NOT NULL,
    source_url          TEXT         NOT NULL,
    published_at        TIMESTAMPTZ,
    ingested_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    activated_at        TIMESTAMPTZ,
    raw_sha256          CHAR(64)     NOT NULL,
    expected_sha256     CHAR(64),
    declared_count      INTEGER,
    parsed_count        INTEGER      NOT NULL DEFAULT 0,
    status              VARCHAR(16)  NOT NULL
                        CHECK (status IN ('STAGING', 'ACTIVE', 'SUPERSEDED', 'FAILED')),
    failure_reason      TEXT
);

-- Guarantees at most one ACTIVE snapshot at any point in time
CREATE UNIQUE INDEX idx_snapshots_single_active
    ON snapshots (status)
    WHERE status = 'ACTIVE';

-- 2. Sanctioned entities scoped to a snapshot
CREATE TABLE sanctions_entries (
    id                  BIGSERIAL PRIMARY KEY,
    snapshot_id         BIGINT       NOT NULL REFERENCES snapshots(id) ON DELETE CASCADE,
    uid                 VARCHAR(64)  NOT NULL,
    entry_type          VARCHAR(32)  NOT NULL,
    programs            TEXT[]       NOT NULL DEFAULT '{}',
    dob_years           INTEGER[]    NOT NULL DEFAULT '{}',
    nationalities       TEXT[]       NOT NULL DEFAULT '{}',
    countries           TEXT[]       NOT NULL DEFAULT '{}',
    content_hash        CHAR(64)     NOT NULL,
    raw_metadata        JSONB        NOT NULL DEFAULT '{}'::jsonb,
    UNIQUE (snapshot_id, uid)
);

CREATE INDEX idx_sanctions_entries_snapshot_uid
    ON sanctions_entries (snapshot_id, uid);

-- 3. Searchable primary names and aliases
CREATE TABLE sanctions_names (
    id                  BIGSERIAL PRIMARY KEY,
    entry_id            BIGINT       NOT NULL REFERENCES sanctions_entries(id) ON DELETE CASCADE,
    snapshot_id         BIGINT       NOT NULL REFERENCES snapshots(id) ON DELETE CASCADE,
    uid                 VARCHAR(64)  NOT NULL,
    name_type           VARCHAR(16)  NOT NULL CHECK (name_type IN ('PRIMARY', 'ALIAS')),
    alias_strength      VARCHAR(16),
    raw_name            TEXT         NOT NULL,
    normalized_name     TEXT         NOT NULL,
    sorted_tokens       TEXT         NOT NULL,
    phonetic_key        VARCHAR(64)  NOT NULL
);

CREATE INDEX idx_sanctions_names_trgm
    ON sanctions_names USING GIN (normalized_name gin_trgm_ops);

CREATE INDEX idx_sanctions_names_snapshot_phonetic
    ON sanctions_names (snapshot_id, phonetic_key);

CREATE INDEX idx_sanctions_names_snapshot_exact
    ON sanctions_names (snapshot_id, normalized_name);

-- 4. Snapshot-to-snapshot diffs for ongoing monitoring
CREATE TABLE snapshot_diffs (
    id                  BIGSERIAL PRIMARY KEY,
    from_snapshot_id    BIGINT       REFERENCES snapshots(id) ON DELETE CASCADE,
    to_snapshot_id      BIGINT       NOT NULL REFERENCES snapshots(id) ON DELETE CASCADE,
    uid                 VARCHAR(64)  NOT NULL,
    change_type         VARCHAR(16)  NOT NULL CHECK (change_type IN ('ADDED', 'REMOVED', 'CHANGED')),
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    UNIQUE (to_snapshot_id, uid)
);

-- 5. Single-row serialization lock for hash-chained audit writes
CREATE TABLE audit_chain_head (
    id                  SMALLINT PRIMARY KEY CHECK (id = 1),
    last_seq_no         BIGINT       NOT NULL,
    last_hash           CHAR(64)     NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

INSERT INTO audit_chain_head (id, last_seq_no, last_hash)
VALUES (1, 0, repeat('0', 64));

-- 6. Append-only, hash-chained audit ledger (no raw PII stored)
CREATE TABLE audit_ledger (
    seq_no                  BIGINT       PRIMARY KEY,
    request_fingerprint     CHAR(64)     NOT NULL,
    snapshot_id             BIGINT       NOT NULL REFERENCES snapshots(id),
    matcher_config_version  VARCHAR(32)  NOT NULL,
    decision                VARCHAR(24)  NOT NULL
                            CHECK (decision IN ('NO_MATCH', 'POTENTIAL_MATCH')),
    top_score               NUMERIC(5,4) NOT NULL,
    matched_uid             VARCHAR(64),
    reason_codes            JSONB        NOT NULL DEFAULT '[]'::jsonb,
    prev_hash               CHAR(64)     NOT NULL,
    entry_hash              CHAR(64)     NOT NULL UNIQUE,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_audit_ledger_created_at
    ON audit_ledger (created_at);
