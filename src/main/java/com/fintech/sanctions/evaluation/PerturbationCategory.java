package com.fintech.sanctions.evaluation;

/**
 * Categorizes each labeled benchmark case in the evaluation harness so precision/recall reports
 * expose exactly which match classes succeed or fail (e.g., exact vs typos vs transliterations).
 */
public enum PerturbationCategory {
    EXACT(true),
    DIACRITICS_AND_PUNCTUATION(true),
    REORDERED_TOKENS(true),
    TRANSLITERATION_VARIANT(true),
    TYPO(true),
    DROPPED_TOKEN(true),
    NEGATIVE_COMMON(false),
    NEGATIVE_HARD(false);

    private final boolean positive;

    PerturbationCategory(boolean positive) {
        this.positive = positive;
    }

    public boolean isPositive() {
        return positive;
    }
}
