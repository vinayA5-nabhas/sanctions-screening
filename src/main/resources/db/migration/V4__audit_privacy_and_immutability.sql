-- Separate personal/subject fields from the immutable hash-chained audit ledger.
-- An erasure request deletes the row here while keeping audit_ledger hashes intact.
CREATE TABLE screening_subjects (
    subject_ref         UUID         PRIMARY KEY,
    request_fingerprint CHAR(64)     NOT NULL,
    raw_name            TEXT         NOT NULL,
    dob_year            INTEGER,
    nationality         TEXT,
    country             TEXT,
    entity_type         VARCHAR(32),
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

-- Link each audit_ledger record to its pseudonymous subject_ref (no raw PII in audit_ledger)
ALTER TABLE audit_ledger
    ADD COLUMN subject_ref UUID NOT NULL;

CREATE INDEX idx_audit_ledger_subject_ref
    ON audit_ledger (subject_ref);

-- Enforce append-only immutability on audit_ledger at the database level
-- (In production, also restrict the application DB role to INSERT and SELECT only.)
CREATE OR REPLACE FUNCTION prevent_audit_ledger_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'audit_ledger is append-only; % operations are prohibited', TG_OP;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_audit_ledger_append_only
    BEFORE UPDATE OR DELETE ON audit_ledger
    FOR EACH ROW
    EXECUTE FUNCTION prevent_audit_ledger_mutation();
