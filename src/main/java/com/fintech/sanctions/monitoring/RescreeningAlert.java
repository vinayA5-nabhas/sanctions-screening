package com.fintech.sanctions.monitoring;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Review alert created when ongoing diff-based re-screening flags a stored customer as a
 * {@code POTENTIAL_MATCH} against an {@code ADDED} or {@code CHANGED} sanctions entry.
 */
public record RescreeningAlert(
        long id,
        long snapshotId,
        long customerId,
        String externalCustomerId,
        String matchedUid,
        String diffChangeType,
        BigDecimal score,
        List<String> reasonCodes,
        long auditSeqNo,
        AlertStatus status,
        String reviewerNote,
        Instant createdAt,
        Instant reviewedAt
) {
}
