package com.fintech.sanctions.ingestion;

import com.fintech.sanctions.snapshots.SnapshotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.listener.JobExecutionListener;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Job-level listener that ensures any unsuccessful ingestion run marks its {@code STAGING}
 * snapshot as {@code FAILED} with the root-cause message while leaving the previous
 * {@code ACTIVE} snapshot completely untouched.
 */
@Component
public class SnapshotFailureListener implements JobExecutionListener {

    private static final Logger log = LoggerFactory.getLogger(SnapshotFailureListener.class);

    private final SnapshotRepository snapshotRepository;

    public SnapshotFailureListener(SnapshotRepository snapshotRepository) {
        this.snapshotRepository = snapshotRepository;
    }

    @Override
    public void afterJob(JobExecution jobExecution) {
        if (!jobExecution.getStatus().isUnsuccessful()) {
            return;
        }

        ExecutionContext jobCtx = jobExecution.getExecutionContext();
        if (!jobCtx.containsKey(IngestionJobKeys.CTX_SNAPSHOT_ID)) {
            // Failure happened in Step 1 before a staging snapshot row was created (e.g., SHA-256 mismatch)
            log.warn("Ingestion jobExecutionId={} failed before staging snapshot creation", jobExecution.getId());
            return;
        }

        long snapshotId = jobCtx.getLong(IngestionJobKeys.CTX_SNAPSHOT_ID);
        String reason = extractFailureMessage(jobExecution.getAllFailureExceptions());
        snapshotRepository.markFailed(snapshotId, reason);
    }

    /**
     * Extracts the deepest meaningful error message from Spring Batch's failure exception list.
     */
    private String extractFailureMessage(List<Throwable> exceptions) {
        if (exceptions == null || exceptions.isEmpty()) {
            return "Ingestion job failed with unknown error";
        }
        Throwable root = exceptions.getFirst();
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() != null ? root.getMessage() : root.getClass().getSimpleName();
    }
}
