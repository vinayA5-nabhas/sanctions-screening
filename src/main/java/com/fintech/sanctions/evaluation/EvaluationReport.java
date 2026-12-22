package com.fintech.sanctions.evaluation;

import java.util.List;

/**
 * Complete output of an evaluation harness run, including headline metrics at the configured
 * decision threshold, a full precision-recall threshold sweep, and per-category breakdowns.
 */
public record EvaluationReport(
        String matcherConfigVersion,
        long snapshotId,
        int totalCases,
        int positiveCases,
        int negativeCases,
        double configuredThreshold,
        ThresholdMetrics atConfiguredThreshold,
        List<ThresholdMetrics> prCurve,
        List<CategoryBreakdown> categoryBreakdowns
) {
}
