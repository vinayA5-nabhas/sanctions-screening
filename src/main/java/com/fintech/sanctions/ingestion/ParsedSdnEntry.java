package com.fintech.sanctions.ingestion;

import java.util.List;

/**
 * Immutable domain model for a single parsed OFAC {@code <sdnEntry>} record.
 * Includes a deterministic SHA-256 {@code contentHash} used to detect {@code CHANGED} entries across snapshots.
 */
public record ParsedSdnEntry(
        String uid,
        String entryType,
        List<String> programs,
        List<Integer> dobYears,
        List<String> nationalities,
        List<String> countries,
        List<ParsedSdnName> names,
        String contentHash
) {
}
