package com.fintech.sanctions.evaluation;

/**
 * Confusion matrix and classification metrics computed at a single score threshold.
 */
public record ThresholdMetrics(
        double threshold,
        int truePositives,
        int falsePositives,
        int falseNegatives,
        int trueNegatives,
        double precision,
        double recall,
        double f1
) {
}
