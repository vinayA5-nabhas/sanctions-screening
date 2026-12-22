package com.fintech.sanctions.snapshots;

import java.time.Instant;

/**
 * Read model representing a row in the {@code snapshots} table.
 * Captures feed provenance, SHA-256 verification values, record counts, and activation timestamps.
 */
public record SnapshotRecord(
        long id,
        String sourceName,
        String sourceUrl,
        String archivedFilePath,
        Instant publishedAt,
        Instant ingestedAt,
        Instant activatedAt,
        String rawSha256,
        String expectedSha256,
        Integer declaredCount,
        int parsedCount,
        SnapshotStatus status,
        String failureReason
) {
}
