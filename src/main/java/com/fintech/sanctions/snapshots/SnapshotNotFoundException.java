package com.fintech.sanctions.snapshots;

/**
 * Thrown when a requested snapshot (or the active snapshot before the first successful ingestion) does not exist.
 */
public class SnapshotNotFoundException extends RuntimeException {

    public SnapshotNotFoundException(String message) {
        super(message);
    }
}
