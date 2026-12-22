package com.fintech.sanctions.evaluation;

import com.fintech.sanctions.matching.MatcherProperties;
import com.fintech.sanctions.matching.ScreeningEvaluation;
import com.fintech.sanctions.matching.ScreeningService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Executes a labeled benchmark dataset against {@link ScreeningService#evaluateWithoutAudit}
 * and computes precision, recall, F1, per-category hit rates, and a precision-recall threshold sweep.
 */
@Service
public class EvaluationHarnessService {

    private static final Logger log = LoggerFactory.getLogger(EvaluationHarnessService.class);

    // Threshold sweep points from 0.50 to 1.00 in 0.05 increments
    private static final double[] SWEEP_THRESHOLDS = {
            0.50, 0.55, 0.60, 0.65, 0.70, 0.75, 0.80, 0.85, 0.90, 0.95, 1.00
    };

    private final ScreeningService screeningService;
    private final MatcherProperties matcherProperties;

    public EvaluationHarnessService(ScreeningService screeningService, MatcherProperties matcherProperties) {
        this.screeningService = screeningService;
        this.matcherProperties = matcherProperties;
    }

    /**
     * Runs every labeled case once against the specified snapshot and evaluates confusion matrices
     * across all sweep thresholds as well as the matcher's configured decision threshold.
     */
    public EvaluationReport evaluate(long snapshotId, List<LabeledEvalCase> dataset) {
        List<CaseScore> scoredCases = new ArrayList<>(dataset.size());

        // Execute each labeled query once against PostgreSQL without touching audit_ledger
        for (LabeledEvalCase evalCase : dataset) {
            ScreeningEvaluation result = screeningService.evaluateWithoutAudit(snapshotId, evalCase.query());

            // For positives, record the score achieved specifically for the expected OFAC UID
            // so matching an unrelated sanctioned entity does not falsely count as a True Positive.
            double effectiveScore;
            if (evalCase.expectedMatch()) {
                effectiveScore = result.matches().stream()
                        .filter(m -> evalCase.expectedUid().equals(m.uid()))
                        .mapToDouble(m -> m.score())
                        .max()
                        .orElse(0.0);
            } else {
                effectiveScore = result.topScore();
            }

            scoredCases.add(new CaseScore(evalCase, effectiveScore));
        }

        int positiveCases = (int) dataset.stream().filter(LabeledEvalCase::expectedMatch).count();
        int negativeCases = dataset.size() - positiveCases;
        double configuredThreshold = matcherProperties.potentialMatchThreshold();

        // Compute precision-recall sweep
        List<ThresholdMetrics> prCurve = new ArrayList<>(SWEEP_THRESHOLDS.length);
        for (double threshold : SWEEP_THRESHOLDS) {
            prCurve.add(computeMetricsAtThreshold(scoredCases, threshold));
        }

        ThresholdMetrics atConfigured = computeMetricsAtThreshold(scoredCases, configuredThreshold);
        List<CategoryBreakdown> breakdowns = computeCategoryBreakdowns(scoredCases, configuredThreshold);

        log.info("Evaluation complete (config={}, snapshotId={}): total={}, threshold={}, precision={}, recall={}, f1={}",
                matcherProperties.configVersion(), snapshotId, dataset.size(),
                configuredThreshold, atConfigured.precision(), atConfigured.recall(), atConfigured.f1());

        return new EvaluationReport(
                matcherProperties.configVersion(),
                snapshotId,
                dataset.size(),
                positiveCases,
                negativeCases,
                configuredThreshold,
                atConfigured,
                List.copyOf(prCurve),
                breakdowns
        );
    }

    /**
     * Evaluates TP, FP, FN, TN, precision, recall, and F1 at the given score threshold.
     */
    private ThresholdMetrics computeMetricsAtThreshold(List<CaseScore> scoredCases, double threshold) {
        int tp = 0;
        int fp = 0;
        int fn = 0;
        int tn = 0;

        for (CaseScore cs : scoredCases) {
            boolean predictedMatch = cs.effectiveScore() >= threshold;
            if (cs.evalCase().expectedMatch()) {
                if (predictedMatch) {
                    tp++;
                } else {
                    fn++;
                }
            } else {
                if (predictedMatch) {
                    fp++;
                } else {
                    tn++;
                }
            }
        }

        // Precision defaults to 1.0 when zero alerts are emitted (no false positives)
        double precision = (tp + fp) == 0 ? 1.0 : (double) tp / (tp + fp);
        double recall = (tp + fn) == 0 ? 1.0 : (double) tp / (tp + fn);
        double f1 = (precision + recall) == 0.0 ? 0.0 : (2.0 * precision * recall) / (precision + recall);

        return new ThresholdMetrics(
                round4(threshold),
                tp,
                fp,
                fn,
                tn,
                round4(precision),
                round4(recall),
                round4(f1)
        );
    }

    /**
     * Computes match rate per perturbation/negative category at the configured threshold.
     */
    private List<CategoryBreakdown> computeCategoryBreakdowns(List<CaseScore> scoredCases, double threshold) {
        Map<PerturbationCategory, int[]> counts = new EnumMap<>(PerturbationCategory.class);

        for (CaseScore cs : scoredCases) {
            PerturbationCategory cat = cs.evalCase().category();
            int[] pair = counts.computeIfAbsent(cat, k -> new int[2]); // [total, matched]
            pair[0]++;
            if (cs.effectiveScore() >= threshold) {
                pair[1]++;
            }
        }

        List<CategoryBreakdown> result = new ArrayList<>();
        for (Map.Entry<PerturbationCategory, int[]> entry : counts.entrySet()) {
            int total = entry.getValue()[0];
            int matched = entry.getValue()[1];
            double rate = total == 0 ? 0.0 : (double) matched / total;
            result.add(new CategoryBreakdown(
                    entry.getKey(),
                    entry.getKey().isPositive(),
                    total,
                    matched,
                    round4(rate)
            ));
        }
        return List.copyOf(result);
    }

    private double round4(double value) {
        return BigDecimal.valueOf(value).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }

    private record CaseScore(LabeledEvalCase evalCase, double effectiveScore) {
    }
}
