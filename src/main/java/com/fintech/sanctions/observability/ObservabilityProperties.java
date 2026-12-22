package com.fintech.sanctions.observability;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Strongly-typed configuration properties controlling snapshot-freshness alerting thresholds
 * and the background refresh interval for cached Prometheus gauge metrics.
 */
@ConfigurationProperties(prefix = "sanctions.observability")
public record ObservabilityProperties(
        long maxSnapshotAgeHours,
        long metricsRefreshMillis
) {
}
