package com.fintech.sanctions.evaluation;

/**
 * Per-category match summary at the matcher's configured decision threshold.
 * For positive categories, {@code hitRate} equals recall; for negative categories, it equals false-positive rate.
 */
public record CategoryBreakdown(
        PerturbationCategory category,
        boolean positiveCategory,
        int totalCases,
        int matchedCount,
        double hitRate
) {
}
