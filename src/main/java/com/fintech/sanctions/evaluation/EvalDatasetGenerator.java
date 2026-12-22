package com.fintech.sanctions.evaluation;

import com.fintech.sanctions.ingestion.ParsedSdnEntry;
import com.fintech.sanctions.ingestion.ParsedSdnName;
import com.fintech.sanctions.matching.NameNormalizer;
import com.fintech.sanctions.matching.ScreeningQuery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Deterministically generates a labeled evaluation dataset from parsed OFAC SDN entries.
 * Produces positive cases across six perturbation classes (exact, diacritics/punctuation/suffixes,
 * reordered tokens, transliteration variants, single-character typos, and dropped tokens) alongside
 * common and hard-lookalike negative cases so matcher upgrades can be measured objectively.
 */
@Component
public class EvalDatasetGenerator {

    private static final Logger log = LoggerFactory.getLogger(EvalDatasetGenerator.class);
    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{InCombiningDiacriticalMarks}+");
    private static final Pattern NON_ASCII = Pattern.compile("[^\\x00-\\x7F]");
    private static final Pattern PUNCTUATION_OR_SUFFIX = Pattern.compile("(?i)[-.]|\\b(llc|ltd|inc|corp|co)\\b");

    // Realistic Latin transliteration spelling pairs common in AML screening
    private static final Map<String, String> TRANSLITERATION_SWAPS = createTransliterationSwaps();

    // Common unrelated names (individuals and companies) expected to return NO_MATCH
    private static final List<String> COMMON_NEGATIVE_NAMES = List.of(
            "Jane Elizabeth Carter",
            "Robert William Thompson",
            "Priya Sharma",
            "Arjun Reddy",
            "Kenji Takahashi",
            "Sofia Lindqvist",
            "David Michael Brooks",
            "Emily Grace Bennett",
            "Lucas Fernandez",
            "Hannah Margaret Clark",
            "Daniel Joseph Wright",
            "Amina Okafor",
            "Claire Marie Laurent",
            "Thomas Edward Hughes",
            "Nadia Kowalski",
            "Blue River Software Solutions",
            "Summit Healthcare Partners",
            "Greenfield Organic Foods",
            "Atlas Cloud Infrastructure",
            "Harborview Retail Holdings"
    );

    // Hard negatives: share a single token or domain word with sanctioned entries, but are distinct subjects
    private static final List<String> HARD_NEGATIVE_NAMES = List.of(
            "Viktor Ivanov",
            "Andrei Petrov",
            "Maria Sanchez",
            "Mohammad Al-Saeed",
            "Bank Melli Advisory Services",
            "Aleksandr Smirnov",
            "Hassan Haddad",
            "Pacific Maritime Academy",
            "Dmitry Kuznetsov",
            "Golden Crescent Bakery"
    );

    private final NameNormalizer nameNormalizer;

    public EvalDatasetGenerator(NameNormalizer nameNormalizer) {
        this.nameNormalizer = nameNormalizer;
    }

    /**
     * Builds a deterministic labeled evaluation dataset from the provided sanctions entries.
     */
    public List<LabeledEvalCase> generate(List<ParsedSdnEntry> entries) {
        List<LabeledEvalCase> cases = new ArrayList<>();
        int seq = 1;

        for (ParsedSdnEntry entry : entries) {
            String primaryName = entry.names().stream()
                    .filter(n -> "PRIMARY".equals(n.nameType()))
                    .map(ParsedSdnName::rawName)
                    .findFirst()
                    .orElse(null);

            if (primaryName == null || primaryName.isBlank()) {
                continue;
            }

            Integer dobYear = entry.dobYears().isEmpty() ? null : entry.dobYears().getFirst();
            String nationality = entry.nationalities().isEmpty() ? null : entry.nationalities().getFirst();
            String country = entry.countries().isEmpty() ? null : entry.countries().getFirst();

            // 1. Exact primary name match
            cases.add(new LabeledEvalCase(
                    "POS-EXACT-" + (seq++),
                    new ScreeningQuery(primaryName, dobYear, nationality, country, entry.entryType()),
                    true, entry.uid(), PerturbationCategory.EXACT));

            // 2. Diacritics, punctuation, and corporate-suffix stripped variant
            String stripped = stripDiacriticsPunctuationAndSuffixes(primaryName);
            if (!stripped.isBlank() && !stripped.equalsIgnoreCase(primaryName)) {
                cases.add(new LabeledEvalCase(
                        "POS-DIAC-" + (seq++),
                        new ScreeningQuery(stripped, null, null, null, null),
                        true, entry.uid(), PerturbationCategory.DIACRITICS_AND_PUNCTUATION));
            }

            // 3. Reordered tokens (e.g., "Petrov, Viktor" or reversed multi-word entity)
            String normalizedText = nameNormalizer.normalize(primaryName).normalizedName();
            List<String> tokens = Arrays.stream(normalizedText.split("\\s+"))
                    .filter(t -> !t.isBlank())
                    .toList();

            if (tokens.size() >= 2) {
                List<String> reversed = new ArrayList<>(tokens);
                Collections.reverse(reversed);
                String reordered = String.join(" ", reversed);
                if (!reordered.equals(normalizedText)) {
                    cases.add(new LabeledEvalCase(
                            "POS-REORD-" + (seq++),
                            new ScreeningQuery(reordered, null, null, null, null),
                            true, entry.uid(), PerturbationCategory.REORDERED_TOKENS));
                }
            }

            // 4a. Non-Latin strong alias input (Cyrillic / Arabic scripts present in OFAC)
            for (ParsedSdnName alias : entry.names()) {
                if ("ALIAS".equals(alias.nameType())
                        && "STRONG".equalsIgnoreCase(alias.aliasStrength())
                        && NON_ASCII.matcher(alias.rawName()).find()) {
                    cases.add(new LabeledEvalCase(
                            "POS-TRANSLIT-SCRIPT-" + (seq++),
                            new ScreeningQuery(alias.rawName(), null, null, null, null),
                            true, entry.uid(), PerturbationCategory.TRANSLITERATION_VARIANT));
                }
            }

            // 4b. Unindexed Latin spelling transliteration variant (e.g., Viktor -> Victor, Mohammad -> Muhamad)
            String translitVariant = applyTransliterationVariant(primaryName);
            if (translitVariant != null) {
                cases.add(new LabeledEvalCase(
                        "POS-TRANSLIT-SPELL-" + (seq++),
                        new ScreeningQuery(translitVariant, dobYear, nationality, country, null),
                        true, entry.uid(), PerturbationCategory.TRANSLITERATION_VARIANT));
            }

            // 5. Single-character typo (adjacent transposition or deletion on the longest token)
            String typoName = introduceSingleTypo(tokens);
            if (typoName != null && !typoName.equals(normalizedText)) {
                cases.add(new LabeledEvalCase(
                        "POS-TYPO-" + (seq++),
                        new ScreeningQuery(typoName, null, null, null, null),
                        true, entry.uid(), PerturbationCategory.TYPO));
            }

            // 6. Dropped token (for entries with 3+ meaningful tokens, drop the middle token)
            if (tokens.size() >= 3) {
                List<String> dropped = new ArrayList<>(tokens);
                dropped.remove(1);
                cases.add(new LabeledEvalCase(
                        "POS-DROP-" + (seq++),
                        new ScreeningQuery(String.join(" ", dropped), null, null, null, null),
                        true, entry.uid(), PerturbationCategory.DROPPED_TOKEN));
            }
        }

        // 7. Common negative cases
        int negSeq = 1;
        for (String commonName : COMMON_NEGATIVE_NAMES) {
            cases.add(new LabeledEvalCase(
                    "NEG-COMMON-" + (negSeq++),
                    new ScreeningQuery(commonName, null, null, null, null),
                    false, null, PerturbationCategory.NEGATIVE_COMMON));
        }

        // 8. Hard negative lookalikes
        for (String hardName : HARD_NEGATIVE_NAMES) {
            cases.add(new LabeledEvalCase(
                    "NEG-HARD-" + (negSeq++),
                    new ScreeningQuery(hardName, null, null, null, null),
                    false, null, PerturbationCategory.NEGATIVE_HARD));
        }

        long posCount = cases.stream().filter(LabeledEvalCase::expectedMatch).count();
        log.info("Generated {} labeled evaluation cases ({} positives, {} negatives)",
                cases.size(), posCount, cases.size() - posCount);
        return List.copyOf(cases);
    }

    private String stripDiacriticsPunctuationAndSuffixes(String raw) {
        if (!NON_ASCII.matcher(raw).find() && !PUNCTUATION_OR_SUFFIX.matcher(raw).find()) {
            return raw;
        }
        String decomposed = Normalizer.normalize(raw, Normalizer.Form.NFD);
        String ascii = COMBINING_MARKS.matcher(decomposed).replaceAll("");
        String cleaned = ascii.replace('-', ' ').replace('.', ' ');
        // Strip common corporate suffixes to test suffix normalization
        cleaned = cleaned.replaceAll("(?i)\\b(llc|ltd|inc|corp|co)\\b", " ");
        return cleaned.replaceAll("\\s+", " ").trim();
    }

    /**
     * Produces a realistic Latin spelling transliteration variant if a known pattern matches.
     */
    private String applyTransliterationVariant(String primaryName) {
        String lower = primaryName.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, String> swap : TRANSLITERATION_SWAPS.entrySet()) {
            if (lower.contains(swap.getKey())) {
                // Replace the first matching substring case-insensitively
                return primaryName.replaceFirst("(?i)" + Pattern.quote(swap.getKey()), swap.getValue());
            }
        }
        return null;
    }

    /**
     * Introduces a single deterministic adjacent character swap inside the longest token
     * (length >= 4) to simulate human keyboard typos.
     */
    private String introduceSingleTypo(List<String> tokens) {
        int longestIdx = -1;
        int longestLen = 0;
        for (int i = 0; i < tokens.size(); i++) {
            if (tokens.get(i).length() > longestLen) {
                longestLen = tokens.get(i).length();
                longestIdx = i;
            }
        }
        if (longestIdx < 0 || longestLen < 4) {
            return null;
        }

        String word = tokens.get(longestIdx);
        char[] chars = word.toCharArray();
        // Swap middle adjacent characters; fall back to substituting the last character if identical
        int pos = chars.length / 2;
        if (chars[pos - 1] != chars[pos]) {
            char tmp = chars[pos - 1];
            chars[pos - 1] = chars[pos];
            chars[pos] = tmp;
        } else {
            chars[pos] = (chars[pos] == 'a') ? 'e' : 'a';
        }

        List<String> mutated = new ArrayList<>(tokens);
        mutated.set(longestIdx, new String(chars));
        return String.join(" ", mutated);
    }

    private static Map<String, String> createTransliterationSwaps() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("viktor", "Victor");
        map.put("aleksandr", "Alexander");
        map.put("mohammad", "Muhamad");
        map.put("hassan", "Hasan");
        map.put("dmitry", "Dmitri");
        map.put("khalid", "Khaled");
        return Collections.unmodifiableMap(map);
    }
}
