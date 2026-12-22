package com.fintech.sanctions.ingestion;

import com.fintech.sanctions.snapshots.SnapshotDiffSummary;
import com.fintech.sanctions.snapshots.SnapshotRecord;
import com.fintech.sanctions.snapshots.SnapshotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.StepContribution;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Step 3 of the OFAC ingestion job: validates staged entry counts against the XML header's
 * declared count and a sharp-drop circuit breaker relative to the current active snapshot,
 * then computes diffs and flips the active snapshot pointer atomically.
 */
@Component
public class ValidateAndActivateTasklet implements Tasklet {

    private static final Logger log = LoggerFactory.getLogger(ValidateAndActivateTasklet.class);

    private final SnapshotRepository snapshotRepository;
    private final IngestionProperties properties;

    public ValidateAndActivateTasklet(SnapshotRepository snapshotRepository, IngestionProperties properties) {
        this.snapshotRepository = snapshotRepository;
        this.properties = properties;
    }

    @Override
    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) {
        ExecutionContext jobCtx = chunkContext.getStepContext().getStepExecution()
                .getJobExecution().getExecutionContext();

        long snapshotId = jobCtx.getLong(IngestionJobKeys.CTX_SNAPSHOT_ID);
        SnapshotRecord stagingSnapshot = snapshotRepository.findById(snapshotId)
                .orElseThrow(() -> new IngestionValidationException("Staging snapshot not found: " + snapshotId));

        // Check 1: Refuse to activate an empty snapshot
        int parsedCount = snapshotRepository.countEntriesForSnapshot(snapshotId);
        if (parsedCount <= 0) {
            throw new IngestionValidationException("Staging snapshot " + snapshotId + " contains zero entries");
        }

        // Check 2: Verify parsed count matches the Record_Count declared in the OFAC XML header
        Integer declaredCount = stagingSnapshot.declaredCount();
        if (declaredCount != null && parsedCount != declaredCount) {
            throw new IngestionValidationException(
                    "Record count mismatch for snapshot " + snapshotId
                            + ": declared=" + declaredCount + ", parsed=" + parsedCount);
        }

        // Check 3: Sharp-drop circuit breaker against the currently ACTIVE snapshot
        Optional<SnapshotRecord> activeSnapshot = snapshotRepository.findActiveSnapshot();
        if (activeSnapshot.isPresent() && activeSnapshot.get().parsedCount() > 0) {
            int previousCount = activeSnapshot.get().parsedCount();
            double dropRatio = (previousCount - parsedCount) / (double) previousCount;
            if (dropRatio > properties.maxDropRatio()) {
                throw new IngestionValidationException(String.format(
                        "Circuit breaker triggered for snapshot %d: count dropped from %d to %d (%.1f%% > max %.1f%%)",
                        snapshotId, previousCount, parsedCount, dropRatio * 100.0, properties.maxDropRatio() * 100.0));
            }
        }

        // All checks passed: compute diffs and flip the ACTIVE snapshot pointer in a single transaction
        SnapshotDiffSummary diff = snapshotRepository.computeDiffAndActivate(snapshotId, parsedCount);

        // Expose diff counts in JobExecutionContext so the calling service can return them cleanly
        jobCtx.putInt(IngestionJobKeys.CTX_DIFF_ADDED, diff.addedCount());
        jobCtx.putInt(IngestionJobKeys.CTX_DIFF_REMOVED, diff.removedCount());
        jobCtx.putInt(IngestionJobKeys.CTX_DIFF_CHANGED, diff.changedCount());
        if (diff.fromSnapshotId() != null) {
            jobCtx.putLong(IngestionJobKeys.CTX_DIFF_FROM_SNAPSHOT_ID, diff.fromSnapshotId());
        }

        log.info("Validation & activation succeeded for snapshotId={}", snapshotId);
        return RepeatStatus.FINISHED;
    }
}
