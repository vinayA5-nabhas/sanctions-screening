package com.fintech.sanctions.matching;

/**
 * Deterministic screening outcome returned by the matching engine.
 * The service recommends {@link #POTENTIAL_MATCH} for human compliance review and never auto-blocks.
 */
public enum ScreeningDecision {
    NO_MATCH,
    POTENTIAL_MATCH
}
