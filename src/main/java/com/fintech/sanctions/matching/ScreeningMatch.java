package com.fintech.sanctions.matching;

import java.util.List;

/**
 * Single scored sanctions candidate returned in a screening response, deduplicated by OFAC {@code uid}.
 */
public record ScreeningMatch(
        String uid,
        String entryType,
        String matchedName,
        String matchedNameType,
        String aliasStrength,
        double score,
        List<String> programs,
        List<ReasonCode> reasonCodes,
        MatchScoreBreakdown breakdown
) {
}
