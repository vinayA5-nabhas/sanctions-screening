package com.fintech.sanctions.ingestion;

/**
 * Shared keys for Spring Batch {@code JobParameters} and {@code JobExecution.ExecutionContext}
 * passed between the three steps of the OFAC ingestion job.
 */
public final class IngestionJobKeys {

    // Job parameter keys
    public static final String PARAM_RUN_ID = "runId";
    public static final String PARAM_SOURCE_URL = "sourceUrl";
    public static final String PARAM_EXPECTED_SHA256 = "expectedSha256";

    // JobExecutionContext keys (primitive/String values only for clean Jackson 3 serialization)
    public static final String CTX_SNAPSHOT_ID = "snapshotId";
    public static final String CTX_ARCHIVED_FILE_PATH = "archivedFilePath";
    public static final String CTX_DIFF_ADDED = "diffAdded";
    public static final String CTX_DIFF_REMOVED = "diffRemoved";
    public static final String CTX_DIFF_CHANGED = "diffChanged";
    public static final String CTX_DIFF_FROM_SNAPSHOT_ID = "diffFromSnapshotId";

    private IngestionJobKeys() {
    }
}
