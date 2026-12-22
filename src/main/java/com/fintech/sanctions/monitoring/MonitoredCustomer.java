package com.fintech.sanctions.monitoring;

import java.time.Instant;

/**
 * Synthetic customer record enrolled in ongoing sanctions monitoring.
 * Whenever a newly activated OFAC snapshot contains {@code ADDED} or {@code CHANGED} entries,
 * active customers are automatically re-screened against those diff entries.
 */
public record MonitoredCustomer(
        long id,
        String externalCustomerId,
        String fullName,
        Integer dobYear,
        String nationality,
        String country,
        String entityType,
        boolean active,
        Instant createdAt,
        Instant updatedAt
) {
}
