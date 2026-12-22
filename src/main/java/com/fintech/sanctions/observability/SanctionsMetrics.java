package com.fintech.sanctions.observability;

import com.fintech.sanctions.audit.AuditChainHead;
import com.fintech.sanctions.audit.AuditLedgerRepository;
import com.fintech.sanctions.matching.ScreeningDecision;
import com.fintech.sanctions.monitoring.AlertStatus;
import com.fintech.sanctions.monitoring.MonitoringRepository;
import com.fintech.sanctions.snapshots.SnapshotRecord;
import com.fintech.sanctions.snapshots.SnapshotRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Central Micrometer/Prometheus instrumentation component for the sanctions screening service.
 * Exposes cached database gauges (active snapshot ID, entry count, snapshot age in seconds,
 * open monitoring alerts, and audit chain head sequence number) plus counters and timers for
 * screening decisions, ingestion runs, and newly opened monitoring alerts.
 *
 * <p>Gauges read from in-memory atomics refreshed on startup, on write events, and on a fixed
 * schedule so Prometheus scrapes never issue blocking queries against PostgreSQL.
 */
@Component
public class SanctionsMetrics {

    private static final Logger log = LoggerFactory.getLogger(SanctionsMetrics.class);

    private final MeterRegistry meterRegistry;
    private final SnapshotRepository snapshotRepository;
    private final MonitoringRepository monitoringRepository;
    private final AuditLedgerRepository auditLedgerRepository;

    // Cached gauge backing values (-1 indicates no active snapshot loaded yet)
    private final AtomicLong activeSnapshotId = new AtomicLong(-1L);
    private final AtomicLong activeSnapshotEntries = new AtomicLong(0L);
    private final AtomicLong activeSnapshotEpochSeconds = new AtomicLong(0L);
    private final AtomicLong openAlertsCount = new AtomicLong(0L);
    private final AtomicLong auditHeadSeqNo = new AtomicLong(0L);

    private final Counter alertsCreatedCounter;

    public SanctionsMetrics(
            MeterRegistry meterRegistry,
            SnapshotRepository snapshotRepository,
            MonitoringRepository monitoringRepository,
            AuditLedgerRepository auditLedgerRepository) {
        this.meterRegistry = meterRegistry;
        this.snapshotRepository = snapshotRepository;
        this.monitoringRepository = monitoringRepository;
        this.auditLedgerRepository = auditLedgerRepository;

        // Register gauges pointing to cached atomics so scrapes stay lock-free and sub-millisecond
        Gauge.builder("sanctions.snapshot.active.id", activeSnapshotId, AtomicLong::get)
                .description("ID of the currently active OFAC snapshot (-1 if none)")
                .register(meterRegistry);

        Gauge.builder("sanctions.snapshot.active.entries", activeSnapshotEntries, AtomicLong::get)
                .description("Total parsed entries in the currently active OFAC snapshot")
                .register(meterRegistry);

        Gauge.builder("sanctions.snapshot.active.age.seconds", this, SanctionsMetrics::computeActiveSnapshotAgeSeconds)
                .description("Seconds elapsed since the active OFAC snapshot was activated (-1 if none)")
                .register(meterRegistry);

        Gauge.builder("sanctions.alerts.open.count", openAlertsCount, AtomicLong::get)
                .description("Number of OPEN ongoing-monitoring alerts awaiting human review")
                .register(meterRegistry);

        Gauge.builder("sanctions.audit.chain.head.seq", auditHeadSeqNo, AtomicLong::get)
                .description("Latest committed sequence number in audit_chain_head")
                .register(meterRegistry);

        // Counter omits .total suffix because Micrometer's Prometheus registry appends _total automatically
        this.alertsCreatedCounter = Counter.builder("sanctions.monitoring.alerts.created")
                .description("Total ongoing-monitoring alerts created from snapshot diffs")
                .register(meterRegistry);
    }

    /**
     * Populates cached database gauges once the Spring context and Flyway migrations are ready.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        refreshDatabaseGauges();
    }

    /**
     * Periodically refreshes cached gauges from PostgreSQL so snapshot age and counts stay accurate.
     */
    @Scheduled(fixedDelayString = "${sanctions.observability.metrics-refresh-millis:60000}")
    public void refreshDatabaseGauges() {
        try {
            Optional<SnapshotRecord> active = snapshotRepository.findActiveSnapshot();
            if (active.isPresent()) {
                SnapshotRecord snap = active.get();
                Instant refTime = snap.activatedAt() != null ? snap.activatedAt() : snap.ingestedAt();
                activeSnapshotId.set(snap.id());
                activeSnapshotEntries.set(snap.parsedCount());
                activeSnapshotEpochSeconds.set(refTime != null ? refTime.getEpochSecond() : 0L);
            } else {
                activeSnapshotId.set(-1L);
                activeSnapshotEntries.set(0L);
                activeSnapshotEpochSeconds.set(0L);
            }

            openAlertsCount.set(monitoringRepository.countAlertsByStatus(AlertStatus.OPEN));
            AuditChainHead head = auditLedgerRepository.getChainHead();
            auditHeadSeqNo.set(head.lastSeqNo());
        } catch (RuntimeException e) {
            // Keep serving stale metrics rather than crashing scheduled refresh on transient DB hiccups
            log.warn("Failed to refresh Prometheus gauge cache: {}", e.getMessage());
        }
    }

    /**
     * Records a completed screening call's outcome counter, latency timer, and latest audit sequence.
     */
    public void recordScreening(ScreeningDecision decision, String configVersion, long durationNanos, long auditSeq) {
        Counter.builder("sanctions.screening.decisions")
                .description("Total screening decisions grouped by outcome and matcher config version")
                .tag("decision", decision.name())
                .tag("configVersion", configVersion)
                .register(meterRegistry)
                .increment();

        Timer.builder("sanctions.screening.duration")
                .description("End-to-end screening latency including candidate lookup, scoring, and audit append")
                .tag("decision", decision.name())
                .register(meterRegistry)
                .record(durationNanos, TimeUnit.NANOSECONDS);

        auditHeadSeqNo.accumulateAndGet(auditSeq, Math::max);
    }

    /**
     * Records an ingestion job run counter and execution duration, then refreshes snapshot gauges.
     */
    public void recordIngestionRun(String batchStatus, long durationNanos) {
        String safeStatus = (batchStatus == null || batchStatus.isBlank()) ? "UNKNOWN" : batchStatus;

        Counter.builder("sanctions.ingestion.runs")
                .description("Total OFAC ingestion job runs grouped by Spring Batch status")
                .tag("status", safeStatus)
                .register(meterRegistry)
                .increment();

        Timer.builder("sanctions.ingestion.duration")
                .description("Total duration of OFAC ingestion runs")
                .tag("status", safeStatus)
                .register(meterRegistry)
                .record(durationNanos, TimeUnit.NANOSECONDS);

        refreshDatabaseGauges();
    }

    /**
     * Increments the created-alerts counter and refreshes the open-alerts gauge.
     */
    public void recordAlertsCreated(int count) {
        if (count > 0) {
            alertsCreatedCounter.increment(count);
        }
        refreshDatabaseGauges();
    }

    /**
     * Refreshes cached gauges after a human reviewer changes an alert's status.
     */
    public void recordAlertReviewed() {
        refreshDatabaseGauges();
    }

    /**
     * Computes live snapshot age in seconds relative to wall-clock time without hitting PostgreSQL.
     */
    private double computeActiveSnapshotAgeSeconds() {
        long activatedEpoch = activeSnapshotEpochSeconds.get();
        if (activatedEpoch <= 0L) {
            return -1.0;
        }
        return Math.max(0L, Instant.now().getEpochSecond() - activatedEpoch);
    }
}
