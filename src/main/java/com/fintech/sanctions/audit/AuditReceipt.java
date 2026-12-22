package com.fintech.sanctions.audit;

import java.time.Instant;
import java.util.UUID;

/**
 * Compact tamper-evident receipt returned on every screening response so callers can
 * correlate decisions with the immutable {@code audit_ledger} and request PII erasure via {@code subjectRef}.
 */
public record AuditReceipt(
        long seqNo,
        UUID subjectRef,
        String entryHash,
        Instant recordedAt
) {
}
