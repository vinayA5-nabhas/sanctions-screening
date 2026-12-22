package com.fintech.sanctions.api;

/**
 * Optional request body for manually triggering an OFAC feed ingestion run.
 * Both fields may be omitted to ingest from the configured default OFAC URL without an expected hash override.
 */
public record IngestionRunRequest(
        String sourceUrl,
        String expectedSha256
) {
}
