package com.fintech.sanctions.ingestion;

import java.time.Instant;

/**
 * Header metadata extracted from the {@code <publshInformation>} section of OFAC's {@code SDN.XML}.
 */
public record ParsedSdnHeader(
        Instant publishedAt,
        Integer declaredCount
) {
}
