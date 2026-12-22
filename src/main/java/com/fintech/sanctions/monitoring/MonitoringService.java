package com.fintech.sanctions.monitoring;

import com.fintech.sanctions.matching.MatcherProperties;
import com.fintech.sanctions.matching.ScreeningDecision;
import com.fintech.sanctions.matching.ScreeningMatch;
import com.fintech.sanctions.matching.ScreeningQuery;
import com.fintech.sanctions.matching.ScreeningResult;
import com.fintech.sanctions.matching.ScreeningService;
import com.fintech.sanctions.observability.SanctionsMetrics;
import com.fintech.sanctions.snapshots.SnapshotNotFoundException;
import com.fintech.sanctions.snapshots.SnapshotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * Application service driving ongoing sanctions monitoring: manages enrolled synthetic customers,
 * re-screens active customers strictly against {@code ADDED} and {@code CHANGED} UIDs whenever a
 * new OFAC snapshot activates, records every re-screen in {@code audit_ledger}, updates Prometheus
 * alert counters/gauges, and manages human-reviewer alert resolution.
 */
@Service
public class MonitoringService {

    private static final Logger log = LoggerFactory.getLogger(MonitoringService.class);
    private static final int CUSTOMER_BATCH_SIZE = 200;

    private final MonitoringRepository monitoringRepository;
    private final SnapshotRepository snapshotRepository;
    private final ScreeningService screeningService;
    private final MatcherProperties matcherProperties;
    private final SanctionsMetrics sanctionsMetrics;

    public MonitoringService(
            MonitoringRepository monitoringRepository,
            SnapshotRepository snapshotRepository,
            ScreeningService screeningService,
            MatcherProperties matcherProperties,
            SanctionsMetrics sanctionsMetrics) {
        this.monitoringRepository = monitoringRepository;
        this.snapshotRepository = snapshotRepository;
        this.screeningService = screeningService;
        this.matcherProperties = matcherProperties;
        this.sanctionsMetrics = sanctionsMetrics;
    }

    /**
     * Enrolls or updates a customer in ongoing sanctions monitoring.
     */
    public MonitoredCustomer registerCustomer(
            String externalCustomerId,
            String fullName,
            Integer dobYear,
            String nationality,
            String country,
            String entityType) {
        return monitoringRepository.upsertCustomer(
                externalCustomerId, fullName, dobYear, nationality, country, entityType);
    }

    /**
     * Lists active monitored customers.
     */
    public List<MonitoredCustomer> listActiveCustomers(int limit) {
        return monitoringRepository.findActiveCustomers(Math.clamp(limit, 1, 500));
    }

    /**
     * Deactivates a monitored customer so they are excluded from future re-screening runs.
     */
    public void deactivateCustomer(long customerId) {
        boolean deactivated = monitoringRepository.deactivateCustomer(customerId);
        if (!deactivated) {
            throw new CustomerNotFoundException("Active monitored customer not found: " + customerId);
        }
        log.info("Deactivated monitored customerId={}", customerId);
    }

    /**
     * Re-screens all active monitored customers strictly against the {@code ADDED} and {@code CHANGED}
     * diff entries of {@code snapshotId}. Short-circuits cleanly when there are zero actionable diffs
     * or zero enrolled customers, and opens deduplicated {@code OPEN} alerts for any threshold hits.
     */
    public RescreeningSummary rescreenForSnapshot(long snapshotId) {
        // Confirm target snapshot exists before reading its diff set
        snapshotRepository.findById(snapshotId)
                .orElseThrow(() -> new SnapshotNotFoundException("Snapshot not found: " + snapshotId));

        Map<String, String> actionableDiffs = monitoringRepository.findActionableDiffUids(snapshotId);
        if (actionableDiffs.isEmpty()) {
            log.info("Skipping ongoing re-screening for snapshotId={}: 0 ADDED/CHANGED diff entries", snapshotId);
            return new RescreeningSummary(snapshotId, 0, 0, 0);
        }

        List<String> changedUidList = List.copyOf(actionableDiffs.keySet());
        double threshold = matcherProperties.potentialMatchThreshold();

        int customersEvaluated = 0;
        int alertsCreated = 0;
        long cursorId = 0L;

        // Stream active customers in bounded batches to keep memory flat on large portfolios
        while (true) {
            List<MonitoredCustomer> batch = monitoringRepository.findActiveCustomersAfterId(
                    cursorId, CUSTOMER_BATCH_SIZE);
            if (batch.isEmpty()) {
                break;
            }

            for (MonitoredCustomer customer : batch) {
                customersEvaluated++;
                cursorId = customer.id();

                ScreeningQuery query = new ScreeningQuery(
                        customer.fullName(),
                        customer.dobYear(),
                        customer.nationality(),
                        customer.country(),
                        customer.entityType()
                );

                // Screen strictly against ADDED/CHANGED diff UIDs and write an audit ledger entry
                ScreeningResult result = screeningService.screenAgainstDiffUids(snapshotId, query, changedUidList);

                if (result.decision() == ScreeningDecision.POTENTIAL_MATCH) {
                    // Create an alert for each distinct diff UID meeting the match threshold
                    for (ScreeningMatch match : result.matches()) {
                        if (match.score() < threshold) {
                            continue;
                        }
                        String changeType = actionableDiffs.getOrDefault(match.uid(), "CHANGED");
                        List<String> reasonNames = match.reasonCodes().stream().map(Enum::name).toList();
                        boolean inserted = monitoringRepository.insertAlertIfAbsent(
                                snapshotId,
                                customer.id(),
                                match.uid(),
                                changeType,
                                match.score(),
                                reasonNames,
                                result.audit().seqNo()
                        );
                        if (inserted) {
                            alertsCreated++;
                        }
                    }
                }
            }
        }

        sanctionsMetrics.recordAlertsCreated(alertsCreated);
        log.info("Ongoing re-screening complete for snapshotId={}: changedUids={}, customersEvaluated={}, alertsCreated={}",
                snapshotId, changedUidList.size(), customersEvaluated, alertsCreated);

        return new RescreeningSummary(snapshotId, changedUidList.size(), customersEvaluated, alertsCreated);
    }

    /**
     * Lists ongoing-monitoring alerts filtered optionally by review status and/or snapshot ID.
     */
    public List<RescreeningAlert> listAlerts(AlertStatus status, Long snapshotId, int limit) {
        return monitoringRepository.findAlerts(status, snapshotId, Math.clamp(limit, 1, 200));
    }

    /**
     * Records a human compliance reviewer's resolution ({@code CONFIRMED_HIT} or {@code FALSE_POSITIVE})
     * on an existing ongoing-monitoring alert.
     */
    public RescreeningAlert reviewAlert(long alertId, AlertStatus resolution, String reviewerNote) {
        if (resolution == null || resolution == AlertStatus.OPEN) {
            throw new IllegalArgumentException("Alert resolution status must be CONFIRMED_HIT or FALSE_POSITIVE");
        }
        RescreeningAlert updated = monitoringRepository.resolveAlert(alertId, resolution, reviewerNote)
                .orElseThrow(() -> new AlertNotFoundException("Monitoring alert not found: " + alertId));
        sanctionsMetrics.recordAlertReviewed();
        log.info("Reviewed alertId={} -> status={}", alertId, resolution);
        return updated;
    }
}
