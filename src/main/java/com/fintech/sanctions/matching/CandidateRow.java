package com.fintech.sanctions.matching;

import java.util.List;

/**
 * Joined database projection of a candidate name in {@code sanctions_names} and its parent
 * entity attributes in {@code sanctions_entries} for a single active snapshot.
 */
public record CandidateRow(
        long entryId,
        String uid,
        String entryType,
        List<String> programs,
        List<Integer> dobYears,
        List<String> nationalities,
        List<String> countries,
        String nameType,
        String aliasStrength,
        String rawName,
        String normalizedName,
        String sortedTokens,
        String phoneticKey,
        String beiderMorseKey
) {
}
