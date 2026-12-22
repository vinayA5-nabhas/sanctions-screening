package com.fintech.sanctions.snapshots;

import java.time.Instant;

/**
 * Represents a single entry-level difference between two consecutive active snapshots.
 * Used to drive ongoing re-screening of stored customers when OFAC updates its SDN list.
 */
public record SnapshotDiffRecord(
        long id,
        Long fromSnapshotId,
        long toSnapshotId,
        String uid,
        String changeType,
        Instant createdAt
) {
}
