package com.fintech.sanctions.ingestion;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Strongly-typed configuration properties for the OFAC sanctions ingestion pipeline.
 * Controls feed source URL, local raw-file archival directory, batch chunk size,
 * circuit-breaker thresholds, HTTP timeouts, and optional cron scheduling.
 */
@ConfigurationProperties(prefix = "sanctions.ingestion")
public record IngestionProperties(
        String sourceName,
        String feedUrl,
        String archiveDir,
        int chunkSize,
        double maxDropRatio,
        int connectTimeoutSeconds,
        int readTimeoutSeconds,
        boolean scheduledEnabled,
        String cron
) {
}
