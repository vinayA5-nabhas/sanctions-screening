package com.fintech.sanctions.ingestion;

import java.nio.file.Path;

/**
 * Result of fetching and archiving a raw OFAC sanctions feed prior to XML parsing.
 *
 * @param sourceUrl      URI from which the feed bytes were loaded
 * @param archivedPath   local filesystem path containing the exact raw bytes
 * @param rawSha256      lowercase hex SHA-256 computed over the raw bytes
 * @param expectedSha256 optional OFAC-published SHA-256 verified against {@code rawSha256}
 * @param byteSize       total raw byte length archived
 */
public record FetchedFeed(
        String sourceUrl,
        Path archivedPath,
        String rawSha256,
        String expectedSha256,
        long byteSize
) {
}
