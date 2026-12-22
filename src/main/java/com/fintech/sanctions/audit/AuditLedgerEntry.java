package com.fintech.sanctions.audit;

import com.fintech.sanctions.matching.ScreeningDecision;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Read model representing a single immutable, hash-chained row in {@code audit_ledger}.
 * Holds only the pseudonymous {@code subjectRef}, {@code requestFingerprint}, and decision details (no raw PII).
 */
public record AuditLedgerEntry(
        long seqNo,
        UUID subjectRef,
        String requestFingerprint,
        long snapshotId,
        String matcherConfigVersion,
        ScreeningDecision decision,
        BigDecimal topScore,
        String matchedUid,
        List<String> reasonCodes,
        String prevHash,
        String entryHash,
        Instant createdAt
) {
}
