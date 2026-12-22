package com.fintech.sanctions.matching;

import com.fintech.sanctions.audit.AuditLedgerService;
import com.fintech.sanctions.audit.AuditReceipt;
import com.fintech.sanctions.observability.SanctionsMetrics;
import com.fintech.sanctions.snapshots.SnapshotNotFoundException;
import com.fintech.sanctions.snapshots.SnapshotRecord;
import com.fintech.sanctions.snapshots.SnapshotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * Orchestrates end-to-end sanctions screening against the currently active OFAC snapshot:
 * <ol>
 *   <li>Resolves the active snapshot pointer</li>
 *   <li>Normalizes and transliterates the submitted subject name</li>
 *   <li>Retrieves indexed exact, trigram ({@code pg_trgm}), and phonetic candidates from PostgreSQL</li>
 *   <li>Scores, ranks, and decides {@code NO_MATCH} vs {@code POTENTIAL_MATCH} with reason codes</li>
 *   <li>Appends the decision to the hash-chained audit ledger in an isolated short transaction</li>
 *   <li>Records Prometheus decision counters and latency histograms</li>
 * </ol>
 * Also exposes diff-scoped auditable re-screening ({@link #screenAgainstDiffUids}) for ongoing
 * customer monitoring and read-only evaluation ({@link #evaluateWithoutAudit}) for the CI harness.
 */
@Service
public class ScreeningService {

    private static final Logger log = LoggerFactory.getLogger(ScreeningService.class);

    private final SnapshotRepository snapshotRepository;
    private final NameNormalizer nameNormalizer;
    private final MatchingRepository matchingRepository;
    private final MatchScorer matchScorer;
    private final MatcherProperties properties;
    private final AuditLedgerService auditLedgerService;
    private final SanctionsMetrics sanctionsMetrics;

    public ScreeningService(
            SnapshotRepository snapshotRepository,
            NameNormalizer nameNormalizer,
            MatchingRepository matchingRepository,
            MatchScorer matchScorer,
            MatcherProperties properties,
            AuditLedgerService auditLedgerService,
            SanctionsMetrics sanctionsMetrics) {
        this.snapshotRepository = snapshotRepository;
        this.nameNormalizer = nameNormalizer;
        this.matchingRepository = matchingRepository;
        this.matchScorer = matchScorer;
        this.properties = properties;
        this.auditLedgerService = auditLedgerService;
        this.sanctionsMetrics = sanctionsMetrics;
    }

    /**
     * Screens a query against the single {@code ACTIVE} sanctions snapshot and records an
     * immutable audit trail entry. Intentionally non-transactional so the audit chain-head
     * lock is held strictly during the final ledger write, not during candidate search/scoring.
     */
    public ScreeningResult screen(ScreeningQuery query) {
        long startNanos = System.nanoTime();
        // Resolve the active snapshot pointer so the decision is pinned to an immutable list version
        SnapshotRecord activeSnapshot = snapshotRepository.findActiveSnapshot()
                .orElseThrow(() -> new SnapshotNotFoundException(
                        "No active sanctions snapshot available; run ingestion before screening"));

        ScreeningEvaluation evaluation = evaluateWithoutAudit(activeSnapshot.id(), query);
        return recordAndBuildResult(query, evaluation, startNanos);
    }

    /**
     * Screens a monitored customer strictly against the {@code ADDED} and {@code CHANGED} UIDs
     * introduced by {@code snapshotId}, recording the decision into {@code audit_ledger} for
     * complete ongoing-monitoring traceability.
     */
    public ScreeningResult screenAgainstDiffUids(
            long snapshotId,
            ScreeningQuery query,
            List<String> changedUids) {

        long startNanos = System.nanoTime();
        NormalizedName normalized = nameNormalizer.normalize(query.rawName());
        List<CandidateRow> candidates = matchingRepository.findCandidatesForUids(
                snapshotId, normalized, query.entityType(), changedUids);
        ScreeningEvaluation evaluation = scoreAndDecide(snapshotId, query, normalized, candidates);
        return recordAndBuildResult(query, evaluation, startNanos);
    }

    /**
     * Executes Stages 1–4 of the matching pipeline against a specific snapshot without writing
     * to {@code audit_ledger} or {@code screening_subjects}. Used by the evaluation harness.
     */
    public ScreeningEvaluation evaluateWithoutAudit(long snapshotId, ScreeningQuery query) {
        NormalizedName normalized = nameNormalizer.normalize(query.rawName());
        List<CandidateRow> candidates = matchingRepository.findCandidates(
                snapshotId, normalized, query.entityType());
        return scoreAndDecide(snapshotId, query, normalized, candidates);
    }

    /**
     * Scores retrieved candidates and applies the configured threshold decision rule.
     */
    private ScreeningEvaluation scoreAndDecide(
            long snapshotId,
            ScreeningQuery query,
            NormalizedName normalized,
            List<CandidateRow> candidates) {

        List<ScreeningMatch> matches = matchScorer.scoreAndRank(query, normalized, candidates);

        double topScore = matches.isEmpty() ? 0.0 : matches.getFirst().score();
        ScreeningDecision decision;
        List<ReasonCode> decisionReasons = new ArrayList<>();

        if (matches.isEmpty()) {
            decision = ScreeningDecision.NO_MATCH;
            decisionReasons.add(ReasonCode.NO_CANDIDATES_FOUND);
        } else if (topScore >= properties.potentialMatchThreshold()) {
            decision = ScreeningDecision.POTENTIAL_MATCH;
            decisionReasons.addAll(matches.getFirst().reasonCodes());
        } else {
            decision = ScreeningDecision.NO_MATCH;
            decisionReasons.add(ReasonCode.BELOW_THRESHOLD);
            decisionReasons.addAll(matches.getFirst().reasonCodes());
        }

        return new ScreeningEvaluation(
                snapshotId,
                properties.configVersion(),
                decision,
                topScore,
                matches,
                List.copyOf(decisionReasons)
        );
    }

    /**
     * Appends the decision to the hash-chained audit ledger, updates metrics, and logs non-PII telemetry.
     */
    private ScreeningResult recordAndBuildResult(
            ScreeningQuery query,
            ScreeningEvaluation evaluation,
            long startNanos) {

        String topUid = evaluation.matches().isEmpty() ? null : evaluation.matches().getFirst().uid();

        AuditReceipt receipt = auditLedgerService.recordDecision(
                query,
                evaluation.snapshotId(),
                evaluation.matcherConfigVersion(),
                evaluation.decision(),
                evaluation.topScore(),
                topUid,
                evaluation.reasonCodes()
        );

        // Emit counter, timer, and latest audit sequence gauge update
        sanctionsMetrics.recordScreening(
                evaluation.decision(),
                evaluation.matcherConfigVersion(),
                System.nanoTime() - startNanos,
                receipt.seqNo()
        );

        log.info("Screening completed: auditSeqNo={}, snapshotId={}, configVersion={}, decision={}, topScore={}, matchedUid={}",
                receipt.seqNo(), evaluation.snapshotId(), evaluation.matcherConfigVersion(),
                evaluation.decision(), evaluation.topScore(), topUid);

        return new ScreeningResult(
                evaluation.snapshotId(),
                evaluation.matcherConfigVersion(),
                evaluation.decision(),
                evaluation.topScore(),
                evaluation.matches(),
                evaluation.reasonCodes(),
                receipt
        );
    }
}
