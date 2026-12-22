package com.fintech.sanctions.snapshots;

/**
 * Lifecycle states of an ingested sanctions list snapshot.
 * Only one snapshot may hold the {@link #ACTIVE} state at any moment (enforced by a PostgreSQL partial unique index).
 */
public enum SnapshotStatus {
    STAGING,
    ACTIVE,
    SUPERSEDED,
    FAILED
}
