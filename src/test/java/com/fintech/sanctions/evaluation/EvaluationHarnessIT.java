package com.fintech.sanctions.evaluation;

import com.fintech.sanctions.ingestion.IngestionRunResponse;
import com.fintech.sanctions.ingestion.IngestionService;
import com.fintech.sanctions.ingestion.OfacSdnStaxParser;
import com.fintech.sanctions.ingestion.ParsedSdnEntry;
import com.fintech.sanctions.support.AbstractIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import javax.xml.stream.XMLStreamReader;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CI-gated evaluation integration test running against PostgreSQL 16.
 * Ingests {@code sdn-eval-corpus.xml}, generates perturbed positives and negatives, sweeps
 * precision/recall across thresholds, writes {@code target/evaluation/pr-curve.csv} and
 * {@code target/evaluation/evaluation-report.md}, and fails the build if recall or precision
 * regresses below the baseline recorded in {@code evaluation/baseline.properties}.
 */
class EvaluationHarnessIT extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(EvaluationHarnessIT.class);
    private static final String CORPUS_RESOURCE = "/fixtures/sdn-eval-corpus.xml";
    private static final Path REPORT_DIR = Path.of("target/evaluation");

    @Autowired
    private IngestionService ingestionService;

    @Autowired
    private OfacSdnStaxParser parser;

    @Autowired
    private EvalDatasetGenerator datasetGenerator;

    @Autowired
    private EvaluationHarnessService harnessService;

    @Autowired
    private EvaluationReportWriter reportWriter;

    @BeforeEach
    void resetState() {
        resetDatabaseState();
    }

    @Test
    void enforcesRecordedRecallAndPrecisionBaselineAndWritesPrCurveReports() throws Exception {
        // 1. Ingest the 15-entry evaluation corpus into PostgreSQL
        IngestionRunResponse run = ingestionService.runIngestion("classpath:fixtures/sdn-eval-corpus.xml", null);
        assertThat(run.batchStatus()).isEqualTo("COMPLETED");
        assertThat(run.parsedCount()).isEqualTo(15);

        // 2. Parse corpus entries and build the deterministic labeled benchmark set
        List<ParsedSdnEntry> entries = loadCorpusEntries();
        List<LabeledEvalCase> dataset = datasetGenerator.generate(entries);

        // 3. Evaluate fuzzy + phonetic matcher across all cases and thresholds without writing to audit_ledger
        EvaluationReport report = harnessService.evaluate(run.snapshotId(), dataset);
        reportWriter.writeReports(report, REPORT_DIR);

        // Verify evaluation stayed strictly read-only with respect to the immutable audit ledger
        Long auditCount = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM audit_ledger", Long.class);
        assertThat(auditCount).isZero();

        // 4. Verify CSV and Markdown reports were written for CI artifacts and README documentation
        Path csvPath = REPORT_DIR.resolve("pr-curve.csv");
        Path mdPath = REPORT_DIR.resolve("evaluation-report.md");
        assertThat(Files.exists(csvPath)).isTrue();
        assertThat(Files.exists(mdPath)).isTrue();
        assertThat(Files.readString(csvPath)).contains("threshold,tp,fp,fn,tn,precision,recall,f1");

        // 5. Load recorded baseline gates and enforce CI recall/precision guardrails
        Properties baseline = loadBaselineProperties();
        double minRecall = Double.parseDouble(baseline.getProperty("baseline.min.recall"));
        double minPrecision = Double.parseDouble(baseline.getProperty("baseline.min.precision"));

        ThresholdMetrics metrics = report.atConfiguredThreshold();
        log.info("CI Recall Gate [{}]: recall={} (min={}), precision={} (min={}), f1={}",
                report.matcherConfigVersion(), metrics.recall(), minRecall,
                metrics.precision(), minPrecision, metrics.f1());

        assertThat(metrics.recall())
                .as("Recall regressed below recorded baseline %.4f for %s", minRecall, report.matcherConfigVersion())
                .isGreaterThanOrEqualTo(minRecall);

        assertThat(metrics.precision())
                .as("Precision regressed below recorded baseline %.4f for %s", minPrecision, report.matcherConfigVersion())
                .isGreaterThanOrEqualTo(minPrecision);

        // Verify fuzzy categories improved dramatically over v1.0-exact while hard negatives stayed clean
        assertThat(report.categoryBreakdowns())
                .filteredOn(b -> b.category() == PerturbationCategory.TYPO
                        || b.category() == PerturbationCategory.TRANSLITERATION_VARIANT
                        || b.category() == PerturbationCategory.DROPPED_TOKEN)
                .allSatisfy(b -> assertThat(b.hitRate())
                        .as("Category %s recall below 0.85", b.category())
                        .isGreaterThanOrEqualTo(0.85));

        assertThat(report.categoryBreakdowns())
                .filteredOn(b -> !b.positiveCategory())
                .allSatisfy(b -> assertThat(b.hitRate())
                        .as("Negative category %s false-positive rate above 0.10", b.category())
                        .isLessThanOrEqualTo(0.10));
    }

    private List<ParsedSdnEntry> loadCorpusEntries() throws Exception {
        List<ParsedSdnEntry> entries = new ArrayList<>();
        try (InputStream in = getClass().getResourceAsStream(CORPUS_RESOURCE)) {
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

    private Properties loadBaselineProperties() throws Exception {
        Properties props = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/evaluation/baseline.properties")) {
            assertThat(in).isNotNull();
            props.load(in);
        }
        return props;
    }
}
