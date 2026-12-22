package com.fintech.sanctions.matching;

/**
 * Immutable representation of a normalized sanctions name prepared for indexing and matching.
 *
 * @param normalizedName transliterated, diacritic-stripped, lowercase, noise-reduced string
 * @param sortedTokens   alphabetically sorted tokens for order-independent comparison
 * @param phoneticKey    primary Double Metaphone key derived from the normalized tokens
 * @param beiderMorseKey Beider-Morse phonetic key for cross-language transliteration variants
 */
public record NormalizedName(
        String normalizedName,
        String sortedTokens,
        String phoneticKey,
        String beiderMorseKey
) {
}
