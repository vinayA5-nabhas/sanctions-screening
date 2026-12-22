package com.fintech.sanctions.ingestion;

import com.fintech.sanctions.snapshots.SnapshotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.StepContribution;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.stereotype.Component;

/**
 * Step 1 of the OFAC ingestion job: downloads the raw SDN feed, verifies its optional SHA-256 hash,
 * archives the raw bytes to disk, and inserts a {@code STAGING} snapshot row whose ID and archive path
 * are passed downstream via the job's {@link ExecutionContext}.
 */
@Component
public class FetchAndArchiveTasklet implements Tasklet {

    private static final Logger log = LoggerFactory.getLogger(FetchAndArchiveTasklet.class);

    private final OfacFeedFetcher feedFetcher;
    private final SnapshotRepository snapshotRepository;
    private final IngestionProperties properties;

    public FetchAndArchiveTasklet(
            OfacFeedFetcher feedFetcher,
            SnapshotRepository snapshotRepository,
            IngestionProperties properties) {
        this.feedFetcher = feedFetcher;
        this.snapshotRepository = snapshotRepository;
        this.properties = properties;
    }

    @Override
    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) {
        JobParameters jobParams = chunkContext.getStepContext().getStepExecution()
                .getJobExecution().getJobParameters();

        // Allow per-run overrides via JobParameters while defaulting to application configuration
        String sourceUrl = jobParams.getString(IngestionJobKeys.PARAM_SOURCE_URL);
        if (sourceUrl == null || sourceUrl.isBlank()) {
            sourceUrl = properties.feedUrl();
        }
        String expectedSha256 = jobParams.getString(IngestionJobKeys.PARAM_EXPECTED_SHA256);

        // Fetch raw bytes, verify hash if provided, and archive to local disk
        FetchedFeed fetched = feedFetcher.fetchAndArchive(sourceUrl, expectedSha256);

        // Create a STAGING snapshot row to anchor all downstream parsed rows
        long snapshotId = snapshotRepository.createStagingSnapshot(
                properties.sourceName(),
                fetched.sourceUrl(),
                fetched.archivedPath().toString(),
                fetched.rawSha256(),
                fetched.expectedSha256()
        );

        // Share snapshot ID and local archive path with Step 2 and Step 3 via JobExecutionContext
        ExecutionContext jobCtx = chunkContext.getStepContext().getStepExecution()
                .getJobExecution().getExecutionContext();
        jobCtx.putLong(IngestionJobKeys.CTX_SNAPSHOT_ID, snapshotId);
        jobCtx.putString(IngestionJobKeys.CTX_ARCHIVED_FILE_PATH, fetched.archivedPath().toString());

        log.info("Fetch step completed: snapshotId={}, archivedPath={}", snapshotId, fetched.archivedPath());
        return RepeatStatus.FINISHED;
    }
}
