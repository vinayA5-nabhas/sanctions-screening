package com.fintech.sanctions.matching;

import org.apache.commons.text.similarity.JaroWinklerSimilarity;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Deterministic, explainable fuzzy and exact scorer for sanctions candidates.
 * Combines whole-string Jaro-Winkler similarity (across both normalized and token-sorted forms),
 * bidirectional token-level Jaro-Winkler F1, an unmatched-token penalty (preventing false positives
 * on hard lookalikes that share only a first name or prefix), and token-subset matching for dropped
 * middle names/tokens. Applies OFAC weak-alias penalties and secondary identifier adjustments
 * (DOB year, nationality, country) before deduplicating matches by OFAC {@code uid}.
 */
@Component
public class MatchScorer {

    private static final double UNMATCHED_TOKEN_CUTOFF = 0.75;
    private static final double SUBSET_MIN_TOKEN_SIMILARITY = 0.88;
    private static final double SUBSET_MIN_COVERAGE = 0.60;

    // Apache Commons Text JaroWinklerSimilarity is stateless and thread-safe
    private final JaroWinklerSimilarity jaroWinkler = new JaroWinklerSimilarity();
    private final MatcherProperties properties;

    public MatchScorer(MatcherProperties properties) {
        this.properties = properties;
    }

    /**
     * Scores all candidate name rows against the normalized query, keeps the highest-scoring
     * name per sanctioned {@code uid}, and returns matches sorted descending by score.
     */
    public List<ScreeningMatch> scoreAndRank(
            ScreeningQuery query,
            NormalizedName normalizedQuery,
            List<CandidateRow> candidates) {

        if (candidates.isEmpty() || normalizedQuery.normalizedName().isBlank()) {
            return List.of();
        }

        List<String> queryTokens = splitTokens(normalizedQuery.normalizedName());

        // Deduplicate by OFAC UID so an entity matching multiple names appears once with its best score
        Map<String, ScreeningMatch> bestByUid = new LinkedHashMap<>();
        for (CandidateRow candidate : candidates) {
            ScreeningMatch scored = scoreSingleCandidate(query, normalizedQuery, queryTokens, candidate);
            if (scored == null) {
                continue;
            }
            bestByUid.merge(candidate.uid(), scored, (existing, incoming) ->
                    isBetterMatch(incoming, existing) ? incoming : existing);
        }

        // Order deterministically: highest score first, then PRIMARY over ALIAS, then UID ascending
        return bestByUid.values().stream()
                .sorted(Comparator.comparingDouble(ScreeningMatch::score).reversed()
                        .thenComparing(m -> "PRIMARY".equals(m.matchedNameType()) ? 0 : 1)
                        .thenComparing(ScreeningMatch::uid))
                .limit(Math.max(1, properties.maxMatchesReturned()))
                .toList();
    }

    /**
     * Evaluates a single candidate row and builds its explainable reason codes and numeric breakdown.
     */
    private ScreeningMatch scoreSingleCandidate(
            ScreeningQuery query,
            NormalizedName normalizedQuery,
            List<String> queryTokens,
            CandidateRow candidate) {

        List<ReasonCode> reasons = new ArrayList<>();

        // Stage 1: Compute base name similarity score (exact -> sorted-token -> fuzzy Jaro-Winkler / subset)
        double baseScore;
        if (normalizedQuery.normalizedName().equals(candidate.normalizedName())) {
            baseScore = 1.0;
            reasons.add(ReasonCode.EXACT_NORMALIZED_MATCH);
        } else if (normalizedQuery.sortedTokens().equals(candidate.sortedTokens())) {
            baseScore = properties.sortedTokenBaseScore();
            reasons.add(ReasonCode.EXACT_SORTED_TOKEN_MATCH);
        } else {
            List<String> candidateTokens = splitTokens(candidate.normalizedName());
            FuzzyBaseResult fuzzy = computeFuzzyBaseScore(normalizedQuery, queryTokens, candidate, candidateTokens);
            if (fuzzy.score() < properties.minFuzzyScoreToReturn()) {
                return null;
            }
            baseScore = fuzzy.score();
            reasons.add(fuzzy.reasonCode());
        }

        // Record phonetic key alignment as explainable corroborating signals for reviewers
        if (!normalizedQuery.phoneticKey().isBlank()
                && normalizedQuery.phoneticKey().equals(candidate.phoneticKey())) {
            reasons.add(ReasonCode.PHONETIC_KEY_MATCH);
        }
        if (!normalizedQuery.beiderMorseKey().isBlank()
                && normalizedQuery.beiderMorseKey().equals(candidate.beiderMorseKey())) {
            reasons.add(ReasonCode.BEIDER_MORSE_MATCH);
        }

        // Stage 2: Weight primary names and strong aliases higher than OFAC weak aliases
        double aliasAdjustment = 0.0;
        if ("PRIMARY".equals(candidate.nameType())) {
            reasons.add(ReasonCode.PRIMARY_NAME_MATCH);
        } else if ("WEAK".equalsIgnoreCase(candidate.aliasStrength())) {
            aliasAdjustment = -properties.weakAliasPenalty();
            reasons.add(ReasonCode.WEAK_ALIAS_MATCH);
        } else {
            reasons.add(ReasonCode.STRONG_ALIAS_MATCH);
        }

        // Stage 3: Adjust score using secondary identifiers only when both query and OFAC entry supply them
        double secondaryAdjustment = 0.0;

        if (query.dobYear() != null && !candidate.dobYears().isEmpty()) {
            if (candidate.dobYears().contains(query.dobYear())) {
                secondaryAdjustment += properties.dobMatchBonus();
                reasons.add(ReasonCode.DOB_YEAR_MATCH);
            } else {
                secondaryAdjustment -= properties.dobMismatchPenalty();
                reasons.add(ReasonCode.DOB_YEAR_MISMATCH);
            }
        }

        if (hasText(query.nationality()) && !candidate.nationalities().isEmpty()
                && containsIgnoreCase(candidate.nationalities(), query.nationality())) {
            secondaryAdjustment += properties.nationalityMatchBonus();
            reasons.add(ReasonCode.NATIONALITY_MATCH);
        }

        if (hasText(query.country()) && !candidate.countries().isEmpty()
                && containsIgnoreCase(candidate.countries(), query.country())) {
            secondaryAdjustment += properties.countryMatchBonus();
            reasons.add(ReasonCode.COUNTRY_MATCH);
        }

        // Clamp final score to [0.0, 1.0] and round to 4 decimal places for audit ledger consistency
        double clamped = Math.clamp(baseScore + aliasAdjustment + secondaryAdjustment, 0.0, 1.0);
        double finalScore = round4(clamped);

        MatchScoreBreakdown breakdown = new MatchScoreBreakdown(
                round4(baseScore),
                round4(aliasAdjustment),
                round4(secondaryAdjustment),
                finalScore
        );

        return new ScreeningMatch(
                candidate.uid(),
                candidate.entryType(),
                candidate.rawName(),
                candidate.nameType(),
                candidate.aliasStrength(),
                finalScore,
                candidate.programs(),
                List.copyOf(reasons),
                breakdown
        );
    }

    /**
     * Computes a fuzzy name similarity score by blending string-level Jaro-Winkler with
     * bidirectional token-level Jaro-Winkler F1, penalizing multi-token queries that contain
     * a clearly conflicting token, and recognizing clean multi-token subsets (dropped middle names).
     */
    private FuzzyBaseResult computeFuzzyBaseScore(
            NormalizedName normalizedQuery,
            List<String> queryTokens,
            CandidateRow candidate,
            List<String> candidateTokens) {

        if (queryTokens.isEmpty() || candidateTokens.isEmpty()) {
            return new FuzzyBaseResult(0.0, ReasonCode.FUZZY_JARO_WINKLER_MATCH);
        }

        // 1. Whole-string Jaro-Winkler across both original order and alphabetically sorted tokens
        double jwNorm = jaroWinkler.apply(normalizedQuery.normalizedName(), candidate.normalizedName());
        double jwSorted = jaroWinkler.apply(normalizedQuery.sortedTokens(), candidate.sortedTokens());
        double jwBest = Math.max(jwNorm, jwSorted);

        // 2. Bidirectional token-level Jaro-Winkler alignment
        double qSum = 0.0;
        double qMin = 1.0;
        for (String qt : queryTokens) {
            double best = bestTokenSimilarity(qt, candidateTokens);
            qSum += best;
            if (best < qMin) {
                qMin = best;
            }
        }
        double qAvg = qSum / queryTokens.size();

        double cSum = 0.0;
        for (String ct : candidateTokens) {
            cSum += bestTokenSimilarity(ct, queryTokens);
        }
        double cAvg = cSum / candidateTokens.size();

        double tokenF1 = (qAvg + cAvg) > 0.0 ? (2.0 * qAvg * cAvg) / (qAvg + cAvg) : 0.0;

        // 3. Blend string-level and token-level scores; penalize conflicting unmatched tokens
        double blended = (0.40 * jwBest) + (0.60 * tokenF1);
        if (queryTokens.size() >= 2 && qMin < UNMATCHED_TOKEN_CUTOFF) {
            double severity = (UNMATCHED_TOKEN_CUTOFF - qMin) / UNMATCHED_TOKEN_CUTOFF;
            blended -= properties.unmatchedTokenPenalty() * severity;
        }

        // 4. Token-subset matching: catches dropped middle names/tokens ONLY when every query token
        //    strongly aligns with a candidate token (preventing false positives on conflicting surnames)
        double subsetScore = 0.0;
        if (queryTokens.size() >= 2
                && queryTokens.size() < candidateTokens.size()
                && qMin >= SUBSET_MIN_TOKEN_SIMILARITY) {
            double coverage = (double) queryTokens.size() / candidateTokens.size();
            if (coverage >= SUBSET_MIN_COVERAGE) {
                subsetScore = qAvg * (0.88 + 0.12 * coverage);
            }
        }

        if (subsetScore > blended) {
            return new FuzzyBaseResult(Math.clamp(subsetScore, 0.0, 1.0), ReasonCode.TOKEN_SUBSET_MATCH);
        }
        return new FuzzyBaseResult(Math.clamp(blended, 0.0, 1.0), ReasonCode.FUZZY_JARO_WINKLER_MATCH);
    }

    private double bestTokenSimilarity(String token, List<String> candidates) {
        double best = 0.0;
        for (String other : candidates) {
            double sim = jaroWinkler.apply(token, other);
            if (sim > best) {
                best = sim;
            }
        }
        return best;
    }

    private List<String> splitTokens(String normalized) {
        if (normalized == null || normalized.isBlank()) {
            return List.of();
        }
        return Arrays.stream(normalized.split("\\s+"))
                .filter(t -> !t.isBlank())
                .toList();
    }

    /**
     * Breaks ties when multiple names for the same UID match, preferring higher score and PRIMARY names.
     */
    private boolean isBetterMatch(ScreeningMatch incoming, ScreeningMatch existing) {
        if (Double.compare(incoming.score(), existing.score()) != 0) {
            return incoming.score() > existing.score();
        }
        return "PRIMARY".equals(incoming.matchedNameType()) && !"PRIMARY".equals(existing.matchedNameType());
    }

    private boolean containsIgnoreCase(List<String> values, String target) {
        String expected = target.trim().toLowerCase(Locale.ROOT);
        return values.stream()
                .anyMatch(v -> v != null && v.trim().toLowerCase(Locale.ROOT).equals(expected));
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private double round4(double value) {
        return BigDecimal.valueOf(value).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }

    private record FuzzyBaseResult(double score, ReasonCode reasonCode) {
    }
}
