package com.fintech.sanctions.matching;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Versioned matcher configuration controlling decision thresholds, fuzzy candidate retrieval limits,
 * weak-alias weighting, unmatched-token penalties, and secondary identifier score adjustments.
 * The {@code configVersion} value is recorded on every screening response and audit ledger entry.
 */
@ConfigurationProperties(prefix = "sanctions.matcher")
public record MatcherProperties(
        String configVersion,
        double potentialMatchThreshold,
        double sortedTokenBaseScore,
        double weakAliasPenalty,
        double dobMatchBonus,
        double dobMismatchPenalty,
        double nationalityMatchBonus,
        double countryMatchBonus,
        int maxMatchesReturned,
        double trigramSimilarityThreshold,
        int maxCandidatesPerQuery,
        double unmatchedTokenPenalty,
        double minFuzzyScoreToReturn
) {
}
