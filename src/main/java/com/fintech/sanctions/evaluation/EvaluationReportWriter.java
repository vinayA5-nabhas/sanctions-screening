package com.fintech.sanctions.evaluation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Exports {@link EvaluationReport} artifacts to disk:
 * <ul>
 *   <li>{@code pr-curve.csv} — machine-readable precision-recall curve across thresholds</li>
 *   <li>{@code evaluation-report.md} — README-ready Markdown tables and per-category breakdown</li>
 * </ul>
 */
@Component
public class EvaluationReportWriter {

    private static final Logger log = LoggerFactory.getLogger(EvaluationReportWriter.class);

    /**
     * Writes both CSV and Markdown evaluation reports into {@code outputDir}.
     */
    public void writeReports(EvaluationReport report, Path outputDir) throws IOException {
        Files.createDirectories(outputDir);

        Path csvPath = outputDir.resolve("pr-curve.csv");
        Path mdPath = outputDir.resolve("evaluation-report.md");

        Files.writeString(csvPath, formatCsv(report), StandardCharsets.UTF_8);
        Files.writeString(mdPath, formatMarkdown(report), StandardCharsets.UTF_8);

        log.info("Wrote evaluation reports to {} and {}", csvPath.toAbsolutePath(), mdPath.toAbsolutePath());
    }

    /**
     * Formats the precision-recall threshold sweep as RFC 4180 CSV.
     */
    public String formatCsv(EvaluationReport report) {
        StringBuilder sb = new StringBuilder();
        sb.append("threshold,tp,fp,fn,tn,precision,recall,f1\n");
        for (ThresholdMetrics m : report.prCurve()) {
            sb.append(String.format(Locale.ROOT, "%.2f,%d,%d,%d,%d,%.4f,%.4f,%.4f%n",
                    m.threshold(), m.truePositives(), m.falsePositives(),
                    m.falseNegatives(), m.trueNegatives(),
                    m.precision(), m.recall(), m.f1()));
        }
        return sb.toString();
    }

    /**
     * Formats a README-ready Markdown evaluation report with headline KPIs,
     * a precision-recall sweep table, and per-category hit rates.
     */
    public String formatMarkdown(EvaluationReport report) {
        ThresholdMetrics m = report.atConfiguredThreshold();
        StringBuilder sb = new StringBuilder();
        sb.append("# Matcher Evaluation Report\n\n");
        sb.append(String.format(Locale.ROOT, "- **Matcher Config Version:** `%s`%n", report.matcherConfigVersion()));
        sb.append(String.format(Locale.ROOT, "- **Dataset Size:** %d cases (%d positives, %d negatives)%n",
                report.totalCases(), report.positiveCases(), report.negativeCases()));
        sb.append(String.format(Locale.ROOT, "- **Configured Threshold:** `%.2f` -> Precision: **%.2f%%**, Recall: **%.2f%%**, F1: **%.4f** (TP=%d, FP=%d, FN=%d, TN=%d)%n%n",
                report.configuredThreshold(), m.precision() * 100.0, m.recall() * 100.0, m.f1(),
                m.truePositives(), m.falsePositives(), m.falseNegatives(), m.trueNegatives()));

        sb.append("## Precision-Recall Curve\n\n");
        sb.append("| Threshold | TP | FP | FN | TN | Precision | Recall | F1 |\n");
        sb.append("|---:|---:|---:|---:|---:|---:|---:|---:|\n");
        for (ThresholdMetrics row : report.prCurve()) {
            sb.append(String.format(Locale.ROOT, "| %.2f | %d | %d | %d | %d | %.4f | %.4f | %.4f |%n",
                    row.threshold(), row.truePositives(), row.falsePositives(),
                    row.falseNegatives(), row.trueNegatives(),
                    row.precision(), row.recall(), row.f1()));
        }

        sb.append("\n## Per-Category Breakdown (at Threshold ");
        sb.append(String.format(Locale.ROOT, "%.2f", report.configuredThreshold()));
        sb.append(")\n\n");
        sb.append("| Category | Type | Matched / Total | Rate |\n");
        sb.append("|---|---|---:|---:|\n");
        for (CategoryBreakdown cat : report.categoryBreakdowns()) {
            String type = cat.positiveCategory() ? "Positive (Recall)" : "Negative (FPR)";
            sb.append(String.format(Locale.ROOT, "| `%s` | %s | %d / %d | %.2f%% |%n",
                    cat.category().name(), type, cat.matchedCount(), cat.totalCases(), cat.hitRate() * 100.0));
        }
        return sb.toString();
    }
}
