package com.fintech.sanctions.matching;

import java.util.List;

/**
 * Lightweight, read-only screening output produced by {@link ScreeningService#evaluateWithoutAudit}
 * for the offline evaluation harness so benchmark sweeps do not pollute the immutable audit ledger.
 */
public record ScreeningEvaluation(
        long snapshotId,
        String matcherConfigVersion,
        ScreeningDecision decision,
        double topScore,
        List<ScreeningMatch> matches,
        List<ReasonCode> reasonCodes
) {
}
