package com.fintech.sanctions.matching;

/**
 * Internal query object representing a subject to screen against the active sanctions snapshot.
 *
 * @param rawName     customer, counterparty, or entity name as submitted
 * @param dobYear     optional 4-digit year of birth for individual disambiguation
 * @param nationality optional nationality/citizenship country name
 * @param country     optional residence or operating country name
 * @param entityType  optional OFAC entry type filter ({@code INDIVIDUAL}, {@code ENTITY}, {@code VESSEL}, {@code AIRCRAFT})
 */
public record ScreeningQuery(
        String rawName,
        Integer dobYear,
        String nationality,
        String country,
        String entityType
) {
}
