package com.fintech.sanctions.ingestion;

import com.fintech.sanctions.snapshots.SnapshotRepository;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.file.Path;

/**
 * Spring Batch 6 job configuration wiring the 3-step OFAC ingestion pipeline:
 * <ol>
 *   <li>{@code fetchAndArchiveStep} (tasklet) — downloads, verifies SHA-256, archives raw bytes, creates STAGING snapshot</li>
 *   <li>{@code parseAndStageStep} (chunked) — streams XML via StAX, normalizes names, stages rows in PostgreSQL</li>
 *   <li>{@code validateAndActivateStep} (tasklet) — checks counts/circuit breaker, computes diffs, atomically activates</li>
 * </ol>
 */
@Configuration
public class OfacIngestionJobConfig {

    @Bean
    @StepScope
    public OfacSdnItemReader ofacSdnItemReader(
            OfacSdnStaxParser parser,
            SnapshotRepository snapshotRepository,
            @Value("#{jobExecutionContext['snapshotId']}") Long snapshotId,
            @Value("#{jobExecutionContext['archivedFilePath']}") String archivedFilePath) {
        // Fresh step-scoped reader instance bound to the snapshot created by Step 1
        return new OfacSdnItemReader(parser, snapshotRepository, snapshotId, Path.of(archivedFilePath));
    }

    @Bean
    @StepScope
    public SanctionsEntryItemWriter sanctionsEntryItemWriter(
            SnapshotRepository snapshotRepository,
            @Value("#{jobExecutionContext['snapshotId']}") Long snapshotId) {
        return new SanctionsEntryItemWriter(snapshotRepository, snapshotId);
    }

    @Bean
    public Step fetchAndArchiveStep(
            JobRepository jobRepository,
            PlatformTransactionManager transactionManager,
            FetchAndArchiveTasklet fetchAndArchiveTasklet) {
        return new StepBuilder("fetchAndArchiveStep", jobRepository)
                .tasklet(fetchAndArchiveTasklet, transactionManager)
                .build();
    }

    @Bean
    public Step parseAndStageStep(
            JobRepository jobRepository,
            PlatformTransactionManager transactionManager,
            OfacSdnItemReader ofacSdnItemReader,
            SanctionsEntryItemWriter sanctionsEntryItemWriter,
            IngestionProperties properties) {
        // Uses Spring Batch 6's ChunkOrientedStepBuilder with separate transactionManager() configuration
        return new StepBuilder("parseAndStageStep", jobRepository)
                .<ParsedSdnEntry, ParsedSdnEntry>chunk(properties.chunkSize())
                .transactionManager(transactionManager)
                .reader(ofacSdnItemReader)
                .writer(sanctionsEntryItemWriter)
                .build();
    }

    @Bean
    public Step validateAndActivateStep(
            JobRepository jobRepository,
            PlatformTransactionManager transactionManager,
            ValidateAndActivateTasklet validateAndActivateTasklet) {
        return new StepBuilder("validateAndActivateStep", jobRepository)
                .tasklet(validateAndActivateTasklet, transactionManager)
                .build();
    }

    @Bean
    public Job ofacIngestionJob(
            JobRepository jobRepository,
            Step fetchAndArchiveStep,
            Step parseAndStageStep,
            Step validateAndActivateStep,
            SnapshotFailureListener snapshotFailureListener) {
        return new JobBuilder("ofacIngestionJob", jobRepository)
                .listener(snapshotFailureListener)
                .start(fetchAndArchiveStep)
                .next(parseAndStageStep)
                .next(validateAndActivateStep)
                .build();
    }
}
