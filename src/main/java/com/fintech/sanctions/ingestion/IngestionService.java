package com.fintech.sanctions.ingestion;

import com.fintech.sanctions.monitoring.MonitoringService;
import com.fintech.sanctions.monitoring.RescreeningSummary;
import com.fintech.sanctions.observability.SanctionsMetrics;
import com.fintech.sanctions.snapshots.SnapshotDiffSummary;
import com.fintech.sanctions.snapshots.SnapshotRecord;
import com.fintech.sanctions.snapshots.SnapshotRepository;
import com.fintech.sanctions.snapshots.SnapshotStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

/**
 * Application service that launches the Spring Batch OFAC ingestion job on demand or on a schedule,
 * automatically triggers diff-based ongoing customer re-screening once a new snapshot activates,
 * records Micrometer/Prometheus telemetry, and maps the outcome into an {@link IngestionRunResponse}.
 */
@Service
public class IngestionService {

    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);

    private final JobOperator jobOperator;
    private final Job ofacIngestionJob;
    private final SnapshotRepository snapshotRepository;
    private final MonitoringService monitoringService;
    private final IngestionProperties properties;
    private final SanctionsMetrics sanctionsMetrics;

    public IngestionService(
            JobOperator jobOperator,
            Job ofacIngestionJob,
            SnapshotRepository snapshotRepository,
            MonitoringService monitoringService,
            IngestionProperties properties,
            SanctionsMetrics sanctionsMetrics) {
        this.jobOperator = jobOperator;
        this.ofacIngestionJob = ofacIngestionJob;
        this.snapshotRepository = snapshotRepository;
        this.monitoringService = monitoringService;
        this.properties = properties;
        this.sanctionsMetrics = sanctionsMetrics;
    }

    /**
     * Triggers an immediate ingestion run using either the configured default OFAC URL
     * or an explicit {@code sourceUrlOverride}, with optional SHA-256 verification.
     * Upon successful snapshot activation, automatically re-screens enrolled customers
     * against any {@code ADDED} or {@code CHANGED} entries in the snapshot diff.
     */
    public IngestionRunResponse runIngestion(String sourceUrlOverride, String expectedSha256) {
        String runId = UUID.randomUUID().toString();
        long startNanos = System.nanoTime();
        JobParametersBuilder paramsBuilder = new JobParametersBuilder()
                .addString(IngestionJobKeys.PARAM_RUN_ID, runId);

        if (sourceUrlOverride != null && !sourceUrlOverride.isBlank()) {
            paramsBuilder.addString(IngestionJobKeys.PARAM_SOURCE_URL, sourceUrlOverride.trim());
        }
        if (expectedSha256 != null && !expectedSha256.isBlank()) {
            paramsBuilder.addString(IngestionJobKeys.PARAM_EXPECTED_SHA256, expectedSha256.trim());
        }

        JobParameters jobParameters = paramsBuilder.toJobParameters();
        log.info("Launching OFAC ingestion job runId={}", runId);

        try {
            JobExecution execution = jobOperator.start(ofacIngestionJob, jobParameters);
            IngestionRunResponse response = buildResponse(execution);
            sanctionsMetrics.recordIngestionRun(response.batchStatus(), System.nanoTime() - startNanos);
            return response;
        } catch (Exception e) {
            sanctionsMetrics.recordIngestionRun("FAILED", System.nanoTime() - startNanos);
            log.error("Failed to launch OFAC ingestion job runId={}", runId, e);
            throw new IngestionValidationException("Failed to launch ingestion job: " + e.getMessage(), e);
        }
    }

    /**
     * Scheduled daily OFAC ingestion trigger (disabled by default until enabled via configuration).
     */
    @Scheduled(cron = "${sanctions.ingestion.cron:0 0 3 * * *}")
    public void scheduledIngestion() {
        if (!properties.scheduledEnabled()) {
            return;
        }
        log.info("Starting scheduled OFAC ingestion run");
        IngestionRunResponse result = runIngestion(null, null);
        log.info("Completed scheduled OFAC ingestion run: status={}, snapshotId={}, alertsCreated={}",
                result.batchStatus(),
                result.snapshotId(),
                result.rescreening() != null ? result.rescreening().alertsCreated() : 0);
    }

    /**
     * Assembles the final response from the Batch JobExecution, persisted SnapshotRecord,
     * and post-activation ongoing re-screening summary.
     */
    private IngestionRunResponse buildResponse(JobExecution execution) {
        ExecutionContext ctx = execution.getExecutionContext();
        Long snapshotId = ctx.containsKey(IngestionJobKeys.CTX_SNAPSHOT_ID)
                ? ctx.getLong(IngestionJobKeys.CTX_SNAPSHOT_ID)
                : null;

        Optional<SnapshotRecord> snapshot = snapshotId != null
                ? snapshotRepository.findById(snapshotId)
                : Optional.empty();

        SnapshotDiffSummary diff = null;
        if (snapshotId != null && ctx.containsKey(IngestionJobKeys.CTX_DIFF_ADDED)) {
            Long fromId = ctx.containsKey(IngestionJobKeys.CTX_DIFF_FROM_SNAPSHOT_ID)
                    ? ctx.getLong(IngestionJobKeys.CTX_DIFF_FROM_SNAPSHOT_ID)
                    : null;
            diff = new SnapshotDiffSummary(
                    fromId,
                    snapshotId,
                    ctx.getInt(IngestionJobKeys.CTX_DIFF_ADDED),
                    ctx.getInt(IngestionJobKeys.CTX_DIFF_REMOVED),
                    ctx.getInt(IngestionJobKeys.CTX_DIFF_CHANGED)
            );
        }

        // Trigger ongoing customer re-screening after the new snapshot is committed and ACTIVE
        RescreeningSummary rescreening = null;
        if (snapshotId != null && snapshot.map(SnapshotRecord::status).orElse(null) == SnapshotStatus.ACTIVE) {
            rescreening = monitoringService.rescreenForSnapshot(snapshotId);
        }

        String failureReason = snapshot.map(SnapshotRecord::failureReason).orElse(null);
        if (failureReason == null && execution.getStatus().isUnsuccessful()
                && !execution.getAllFailureExceptions().isEmpty()) {
            Throwable root = execution.getAllFailureExceptions().getFirst();
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            failureReason = root.getMessage();
        }

        return new IngestionRunResponse(
                execution.getId(),
                execution.getStatus().name(),
                snapshotId,
                snapshot.map(SnapshotRecord::status).orElse(null),
                snapshot.map(SnapshotRecord::parsedCount).orElse(0),
                diff,
                rescreening,
                failureReason
        );
    }
}
