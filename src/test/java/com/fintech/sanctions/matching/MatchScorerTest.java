package com.fintech.sanctions.matching;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link MatchScorer}, verifying exact, token-sorted, fuzzy Jaro-Winkler,
 * token-subset, hard-negative separation, weak-alias penalties, secondary adjustments, and UID deduplication.
 */
class MatchScorerTest {

    private final MatcherProperties properties = new MatcherProperties(
            "v2.0-fuzzy", 0.85, 0.95, 0.12, 0.05, 0.15, 0.03, 0.02, 10, 0.35, 100, 0.20, 0.50);
    private final NameNormalizer normalizer = new NameNormalizer();
    private final MatchScorer scorer = new MatchScorer(properties);

    @Test
    void scoresExactPrimaryMatchAndSecondaryMismatchAdjustments() {
        CandidateRow viktor = candidate("10001", "INDIVIDUAL", "PRIMARY", null, "Viktor Petrov", List.of(1975), List.of("Russia"));

        // Exact name + matching DOB + matching nationality clamps cleanly to 1.0
        ScreeningQuery exactQuery = new ScreeningQuery("Viktor Petrov", 1975, "Russia", null, null);
        List<ScreeningMatch> exact = scorer.scoreAndRank(exactQuery, normalizer.normalize(exactQuery.rawName()), List.of(viktor));
        assertThat(exact).hasSize(1);
        assertThat(exact.getFirst().score()).isEqualTo(1.0);
        assertThat(exact.getFirst().reasonCodes()).contains(
                ReasonCode.EXACT_NORMALIZED_MATCH,
                ReasonCode.PRIMARY_NAME_MATCH,
                ReasonCode.DOB_YEAR_MATCH,
                ReasonCode.NATIONALITY_MATCH);

        // Reordered tokens (0.95) + DOB mismatch (-0.15) -> 0.80 (drops below 0.85 threshold)
        ScreeningQuery mismatchDob = new ScreeningQuery("Petrov, Viktor", 1990, null, null, null);
        List<ScreeningMatch> reordered = scorer.scoreAndRank(
                mismatchDob, normalizer.normalize(mismatchDob.rawName()), List.of(viktor));
        assertThat(reordered.getFirst().score()).isEqualTo(0.80);
        assertThat(reordered.getFirst().reasonCodes()).contains(
                ReasonCode.EXACT_SORTED_TOKEN_MATCH,
                ReasonCode.DOB_YEAR_MISMATCH);
    }

    @Test
    void scoresTyposTransliterationsAndDroppedTokensWhileRejectingHardNegatives() {
        CandidateRow viktor = candidate("10001", "INDIVIDUAL", "PRIMARY", null, "Viktor Petrov", List.of(1975), List.of("Russia"));
        CandidateRow bank = candidate("10005", "ENTITY", "PRIMARY", null, "BANK MELLI IRAN", List.of(), List.of());

        // Single-character typo should score well above the 0.85 threshold
        ScreeningQuery typo = new ScreeningQuery("Vitkor Petrov", null, null, null, null);
        List<ScreeningMatch> typoMatches = scorer.scoreAndRank(typo, normalizer.normalize(typo.rawName()), List.of(viktor));
        assertThat(typoMatches.getFirst().score()).isGreaterThanOrEqualTo(0.90);
        assertThat(typoMatches.getFirst().reasonCodes()).contains(ReasonCode.FUZZY_JARO_WINKLER_MATCH);

        // Dropped middle token ("Bank Iran" -> "BANK MELLI IRAN") triggers TOKEN_SUBSET_MATCH
        ScreeningQuery dropped = new ScreeningQuery("Bank Iran", null, null, null, null);
        List<ScreeningMatch> subsetMatches = scorer.scoreAndRank(dropped, normalizer.normalize(dropped.rawName()), List.of(bank));
        assertThat(subsetMatches.getFirst().score()).isGreaterThanOrEqualTo(0.90);
        assertThat(subsetMatches.getFirst().reasonCodes()).contains(ReasonCode.TOKEN_SUBSET_MATCH);

        // Hard negative ("Viktor Ivanov" vs "Viktor Petrov") must stay below 0.85 threshold
        ScreeningQuery hardNegative = new ScreeningQuery("Viktor Ivanov", null, null, null, null);
        List<ScreeningMatch> negativeMatches = scorer.scoreAndRank(
                hardNegative, normalizer.normalize(hardNegative.rawName()), List.of(viktor));
        assertThat(negativeMatches).isNotEmpty();
        assertThat(negativeMatches.getFirst().score()).isLessThan(0.85);
    }

    @Test
    void penalizesWeakAliasAndDeduplicatesMultipleNamesForSameUid() {
        CandidateRow primary = candidate("10001", "INDIVIDUAL", "PRIMARY", null, "Viktor Petrov", List.of(1975), List.of("Russia"));
        CandidateRow strongAlias = candidate("10001", "INDIVIDUAL", "ALIAS", "STRONG", "Виктор Петров", List.of(1975), List.of("Russia"));
        CandidateRow weakAlias = candidate("10009", "INDIVIDUAL", "ALIAS", "WEAK", "Vitya", List.of(1975), List.of("Russia"));

        // Primary and strong alias share UID 10001 -> deduplicated into one match preferring PRIMARY
        ScreeningQuery q1 = new ScreeningQuery("Viktor Petrov", null, null, null, null);
        List<ScreeningMatch> deduped = scorer.scoreAndRank(
                q1, normalizer.normalize(q1.rawName()), List.of(strongAlias, primary));
        assertThat(deduped).hasSize(1);
        assertThat(deduped.getFirst().matchedNameType()).isEqualTo("PRIMARY");

        // Weak alias receives configured weak-alias penalty (1.0 - 0.12 = 0.88)
        ScreeningQuery q2 = new ScreeningQuery("Vitya", null, null, null, null);
        List<ScreeningMatch> weakResult = scorer.scoreAndRank(
                q2, normalizer.normalize(q2.rawName()), List.of(weakAlias));
        assertThat(weakResult.getFirst().score()).isEqualTo(0.88);
        assertThat(weakResult.getFirst().reasonCodes()).contains(ReasonCode.WEAK_ALIAS_MATCH);
    }

    private CandidateRow candidate(
            String uid,
            String entryType,
            String nameType,
            String aliasStrength,
            String rawName,
            List<Integer> dobs,
            List<String> nationalities) {
        NormalizedName n = normalizer.normalize(rawName);
        return new CandidateRow(
                1L, uid, entryType, List.of("SDGT"), dobs, nationalities, List.of(),
                nameType, aliasStrength, rawName,
                n.normalizedName(), n.sortedTokens(), n.phoneticKey(), n.beiderMorseKey()
        );
    }
}
