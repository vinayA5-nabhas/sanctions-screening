package com.fintech.sanctions.ingestion;

import com.fintech.sanctions.monitoring.RescreeningSummary;
import com.fintech.sanctions.snapshots.SnapshotDiffSummary;
import com.fintech.sanctions.snapshots.SnapshotStatus;

/**
 * Response payload summarizing the outcome of a single OFAC ingestion job execution,
 * including snapshot diff counts and automatic ongoing-monitoring re-screening totals.
 */
public record IngestionRunResponse(
        long jobExecutionId,
        String batchStatus,
        Long snapshotId,
        SnapshotStatus snapshotStatus,
        int parsedCount,
        SnapshotDiffSummary diff,
        RescreeningSummary rescreening,
        String failureReason
) {
}
