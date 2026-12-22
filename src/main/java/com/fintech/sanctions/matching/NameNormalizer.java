package com.fintech.sanctions.matching;

import com.ibm.icu.text.Transliterator;
import org.apache.commons.codec.EncoderException;
import org.apache.commons.codec.language.DoubleMetaphone;
import org.apache.commons.codec.language.bm.BeiderMorseEncoder;
import org.apache.commons.codec.language.bm.NameType;
import org.apache.commons.codec.language.bm.RuleType;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Normalizes person, entity, and vessel names into deterministic forms for PostgreSQL indexing
 * and fuzzy/phonetic matching. Applies ICU4J script transliteration (Cyrillic, Arabic, etc. -> Latin),
 * diacritic removal, punctuation stripping, honorific/corporate suffix removal, token sorting,
 * Double Metaphone phonetic keys, and cached Beider-Morse phonetic keys.
 */
@Component
public class NameNormalizer {

    // ICU4J transliterator pipeline: non-Latin scripts -> Latin -> decompose -> strip combining marks -> compose
    private static final String TRANSLITERATION_RULES = "Any-Latin; NFD; [:Nonspacing Mark:] Remove; NFC";
    private static final Pattern NON_ALPHANUMERIC = Pattern.compile("[^\\p{Alnum}]+");
    private static final int MAX_BM_CACHE_SIZE = 50_000;

    // Common personal honorifics and corporate legal suffixes that add noise to sanctions matching
    private static final Set<String> NOISE_TOKENS = Set.of(
            "mr", "mrs", "ms", "dr", "prof", "sir", "sheikh", "haji",
            "llc", "ltd", "inc", "corp", "co", "company", "limited",
            "gmbh", "sa", "sarl", "plc", "ag", "bv", "nv", "jsc", "ojsc", "pjsc", "ooo"
    );

    // Thread-safe once configured; cached per token to keep 20k-entry OFAC ingestion fast
    private final Transliterator transliterator = Transliterator.getInstance(TRANSLITERATION_RULES);
    private final DoubleMetaphone doubleMetaphone = createMetaphone();
    private final BeiderMorseEncoder beiderMorseEncoder = createBeiderMorseEncoder();
    private final ConcurrentHashMap<String, String> beiderMorseCache = new ConcurrentHashMap<>();

    private static DoubleMetaphone createMetaphone() {
        DoubleMetaphone dm = new DoubleMetaphone();
        dm.setMaxCodeLen(8);
        return dm;
    }

    private static BeiderMorseEncoder createBeiderMorseEncoder() {
        BeiderMorseEncoder encoder = new BeiderMorseEncoder();
        encoder.setNameType(NameType.GENERIC);
        encoder.setRuleType(RuleType.APPROX);
        encoder.setConcat(false);
        encoder.setMaxPhonemes(4);
        return encoder;
    }

    /**
     * Normalizes a raw input name into canonical, token-sorted, Double Metaphone,
     * and Beider-Morse phonetic representations.
     */
    public NormalizedName normalize(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return new NormalizedName("", "", "", "");
        }

        // Step 1: Transliterate non-Latin scripts to Latin and strip diacritics
        String latin = transliterator.transliterate(rawName).toLowerCase(Locale.ROOT);

        // Step 2: Replace punctuation/hyphens with spaces and split into non-empty alphanumeric tokens
        List<String> allTokens = Arrays.stream(NON_ALPHANUMERIC.split(latin.trim()))
                .filter(token -> !token.isBlank())
                .toList();

        if (allTokens.isEmpty()) {
            return new NormalizedName("", "", "", "");
        }

        // Step 3: Remove honorifics and legal suffixes, preserving original tokens if nothing would remain
        List<String> filteredTokens = allTokens.stream()
                .filter(token -> !NOISE_TOKENS.contains(token))
                .toList();
        List<String> effectiveTokens = filteredTokens.isEmpty() ? allTokens : filteredTokens;

        // Step 4: Build canonical space-joined form and alphabetically sorted token form
        String normalized = String.join(" ", effectiveTokens);
        String sorted = effectiveTokens.stream()
                .sorted()
                .collect(Collectors.joining(" "));

        // Step 5: Compute compact phonetic keys across sorted tokens, capped at 64 chars for DB indexing
        String phonetic = buildDoubleMetaphoneKey(effectiveTokens);
        String beiderMorse = buildBeiderMorseKey(effectiveTokens);

        return new NormalizedName(normalized, sorted, phonetic, beiderMorse);
    }

    /**
     * Generates a deterministic space-separated Double Metaphone key across sorted tokens.
     */
    private String buildDoubleMetaphoneKey(List<String> tokens) {
        String combined = tokens.stream()
                .sorted()
                .map(token -> {
                    String code = doubleMetaphone.doubleMetaphone(token);
                    return (code == null || code.isBlank()) ? token : code;
                })
                .distinct()
                .collect(Collectors.joining(" "));

        return truncate64(combined);
    }

    /**
     * Generates a deterministic space-separated Beider-Morse phonetic key across sorted tokens,
     * using a bounded per-token cache to avoid recomputing rules on repeated OFAC tokens.
     */
    private String buildBeiderMorseKey(List<String> tokens) {
        String combined = tokens.stream()
                .sorted()
                .map(this::encodeBeiderMorseToken)
                .filter(code -> !code.isBlank())
                .distinct()
                .collect(Collectors.joining(" "));

        return truncate64(combined);
    }

    private String encodeBeiderMorseToken(String token) {
        String cached = beiderMorseCache.get(token);
        if (cached != null) {
            return cached;
        }

        String computed = computeBeiderMorseSingle(token);
        if (beiderMorseCache.size() < MAX_BM_CACHE_SIZE) {
            beiderMorseCache.putIfAbsent(token, computed);
        }
        return computed;
    }

    private String computeBeiderMorseSingle(String token) {
        // Skip purely numeric tokens or very long strings where phonetic encoding adds little value
        if (token.length() > 32 || token.chars().allMatch(Character::isDigit)) {
            return token;
        }
        try {
            String encoded = beiderMorseEncoder.encode(token);
            if (encoded == null || encoded.isBlank()) {
                return token;
            }
            // Pick the lexicographically first phoneme from pipe-delimited alternatives for stable indexing
            return Arrays.stream(encoded.split("\\|"))
                    .filter(part -> !part.isBlank())
                    .sorted()
                    .findFirst()
                    .orElse(token);
        } catch (EncoderException e) {
            return token;
        }
    }

    private String truncate64(String value) {
        return value.length() > 64 ? value.substring(0, 64) : value;
    }
}
