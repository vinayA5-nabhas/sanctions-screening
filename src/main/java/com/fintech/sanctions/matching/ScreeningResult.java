package com.fintech.sanctions.matching;

import com.fintech.sanctions.audit.AuditReceipt;

import java.util.List;

/**
 * Complete explainable screening response returned to callers.
 * Records the active {@code snapshotId}, {@code matcherConfigVersion}, decision breakdown,
 * and the tamper-evident {@link AuditReceipt} written to the audit ledger.
 */
public record ScreeningResult(
        long snapshotId,
        String matcherConfigVersion,
        ScreeningDecision decision,
        double topScore,
        List<ScreeningMatch> matches,
        List<ReasonCode> reasonCodes,
        AuditReceipt audit
) {
}
