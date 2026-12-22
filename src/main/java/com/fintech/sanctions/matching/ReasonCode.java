package com.fintech.sanctions.matching;

/**
 * Explainable reason codes emitted alongside every match and screening decision
 * so compliance reviewers and auditors can trace which signals drove the score.
 */
public enum ReasonCode {
    EXACT_NORMALIZED_MATCH,
    EXACT_SORTED_TOKEN_MATCH,
    FUZZY_JARO_WINKLER_MATCH,
    TOKEN_SUBSET_MATCH,
    PHONETIC_KEY_MATCH,
    BEIDER_MORSE_MATCH,
    PRIMARY_NAME_MATCH,
    STRONG_ALIAS_MATCH,
    WEAK_ALIAS_MATCH,
    DOB_YEAR_MATCH,
    DOB_YEAR_MISMATCH,
    NATIONALITY_MATCH,
    COUNTRY_MATCH,
    NO_CANDIDATES_FOUND,
    BELOW_THRESHOLD
}
