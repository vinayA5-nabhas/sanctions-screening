package com.fintech.sanctions.evaluation;

import com.fintech.sanctions.matching.ScreeningQuery;

/**
 * Single ground-truth labeled case used to measure matcher precision and recall.
 *
 * @param caseId        deterministic identifier for tracing individual errors
 * @param query         screening input submitted to the matcher
 * @param expectedMatch {@code true} if the query should trigger a {@code POTENTIAL_MATCH}
 * @param expectedUid   expected OFAC {@code uid} for positive cases, or {@code null} for negatives
 * @param category      perturbation or negative class for granular error analysis
 */
public record LabeledEvalCase(
        String caseId,
        ScreeningQuery query,
        boolean expectedMatch,
        String expectedUid,
        PerturbationCategory category
) {
}
