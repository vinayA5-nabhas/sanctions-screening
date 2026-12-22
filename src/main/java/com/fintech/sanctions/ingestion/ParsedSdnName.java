package com.fintech.sanctions.ingestion;

/**
 * Represents a primary name or alias extracted from an OFAC {@code <sdnEntry>}.
 *
 * @param nameType      {@code PRIMARY} or {@code ALIAS}
 * @param aliasStrength {@code STRONG}, {@code WEAK}, or {@code null} for primary names
 * @param rawName       original display name reconstructed from XML elements
 */
public record ParsedSdnName(
        String nameType,
        String aliasStrength,
        String rawName
) {
}
