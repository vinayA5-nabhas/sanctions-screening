package com.fintech.sanctions.snapshots;

/**
 * Aggregate counts of entries added, removed, or changed when transitioning from a previous active snapshot
 * to a newly activated snapshot.
 */
public record SnapshotDiffSummary(
        Long fromSnapshotId,
        long toSnapshotId,
        int addedCount,
        int removedCount,
        int changedCount
) {
}
