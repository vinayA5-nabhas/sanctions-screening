package com.fintech.sanctions.evaluation;

import com.fintech.sanctions.ingestion.OfacSdnStaxParser;
import com.fintech.sanctions.ingestion.ParsedSdnEntry;
import com.fintech.sanctions.matching.NameNormalizer;
import org.junit.jupiter.api.Test;

import javax.xml.stream.XMLStreamReader;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link EvalDatasetGenerator}, verifying deterministic dataset generation
 * across all positive perturbation categories and negative lookalike classes.
 */
class EvalDatasetGeneratorTest {

    private final OfacSdnStaxParser parser = new OfacSdnStaxParser();
    private final EvalDatasetGenerator generator = new EvalDatasetGenerator(new NameNormalizer());

    @Test
    void generatesAllPerturbationAndNegativeCategoriesDeterministically() throws Exception {
        List<ParsedSdnEntry> entries = loadEvalEntries();

        List<LabeledEvalCase> run1 = generator.generate(entries);
        List<LabeledEvalCase> run2 = generator.generate(entries);

        // Dataset generation must be 100% deterministic across runs
        assertThat(run1).isEqualTo(run2);
        assertThat(run1.size()).isGreaterThanOrEqualTo(95);

        // Every defined perturbation and negative category must be represented
        Set<PerturbationCategory> presentCategories = run1.stream()
                .map(LabeledEvalCase::category)
                .collect(Collectors.toSet());
        assertThat(presentCategories).containsExactlyInAnyOrder(PerturbationCategory.values());

        // Positives must always declare an expectedUid; negatives must not
        assertThat(run1.stream().filter(LabeledEvalCase::expectedMatch))
                .allMatch(c -> c.expectedUid() != null && !c.expectedUid().isBlank());
        assertThat(run1.stream().filter(c -> !c.expectedMatch()))
                .allMatch(c -> c.expectedUid() == null);
    }

    private List<ParsedSdnEntry> loadEvalEntries() throws Exception {
        List<ParsedSdnEntry> entries = new ArrayList<>();
        try (InputStream in = getClass().getResourceAsStream("/fixtures/sdn-eval-corpus.xml")) {
            assertThat(in).isNotNull();
            XMLStreamReader reader = parser.openReader(in);
            parser.readHeader(reader);
            ParsedSdnEntry entry;
            while ((entry = parser.readNextEntry(reader)) != null) {
                entries.add(entry);
            }
            reader.close();
        }
        return entries;
    }
}
