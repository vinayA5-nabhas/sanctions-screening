package com.fintech.sanctions.matching;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link NameNormalizer}, verifying non-Latin script transliteration,
 * diacritic folding, corporate suffix stripping, token sorting, Double Metaphone keys,
 * and Beider-Morse phonetic keys.
 */
class NameNormalizerTest {

    private final NameNormalizer normalizer = new NameNormalizer();

    @Test
    void transliteratesCyrillicAndStripsDiacritics() {
        // Cyrillic Russian name should transliterate cleanly to Latin with matching phonetic keys
        NormalizedName cyrillic = normalizer.normalize("Виктор Петров");
        NormalizedName latin = normalizer.normalize("Viktor Petrov");

        assertThat(cyrillic.normalizedName()).isEqualTo("viktor petrov");
        assertThat(cyrillic.sortedTokens()).isEqualTo("petrov viktor");
        assertThat(cyrillic.phoneticKey()).isNotBlank().isEqualTo(latin.phoneticKey());
        assertThat(cyrillic.beiderMorseKey()).isNotBlank().isEqualTo(latin.beiderMorseKey());

        // Spanish diacritics and hyphen should fold to plain ASCII tokens
        NormalizedName spanish = normalizer.normalize("José María Mendoza-Cruz");
        assertThat(spanish.normalizedName()).isEqualTo("jose maria mendoza cruz");
        assertThat(spanish.sortedTokens()).isEqualTo("cruz jose maria mendoza");
    }

    @Test
    void stripsCorporateSuffixesAndProducesMatchingPhoneticKeys() {
        // Corporate suffixes ("CO.", "LLC") should be stripped from entity names
        NormalizedName entity = normalizer.normalize("AL-SHAM TRADING CO. LLC");
        assertThat(entity.normalizedName()).isEqualTo("al sham trading");

        // Transliterated spelling variants should share matching Double Metaphone phonetic keys
        NormalizedName v1 = normalizer.normalize("Mohammad Al-Mansoor");
        NormalizedName v2 = normalizer.normalize("Muhammad Al Mansur");
        assertThat(v1.phoneticKey()).isEqualTo(v2.phoneticKey());

        // Viktor vs Victor align on Double Metaphone (while Beider-Morse detects different source languages)
        NormalizedName p1 = normalizer.normalize("Viktor Petrov");
        NormalizedName p2 = normalizer.normalize("Victor Petrov");
        assertThat(p1.phoneticKey()).isEqualTo(p2.phoneticKey());
        assertThat(p1.beiderMorseKey()).isNotBlank();
        assertThat(p2.beiderMorseKey()).isNotBlank();
    }
}
