package com.fintech.sanctions.matching;

/**
 * Transparent numeric breakdown showing how a candidate's final score was computed
 * from its base name match, alias weighting, and secondary identifier adjustments.
 */
public record MatchScoreBreakdown(
        double baseNameScore,
        double aliasAdjustment,
        double secondaryAdjustment,
        double finalScore
) {
}
