package com.fintech.sanctions.observability;

import com.fintech.sanctions.snapshots.SnapshotRecord;
import com.fintech.sanctions.snapshots.SnapshotRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Spring Boot Actuator {@link HealthIndicator} alerting when no active OFAC sanctions snapshot
 * exists or when the active snapshot exceeds the configured maximum age threshold.
 *
 * <p>Exposed at {@code /actuator/health} and {@code /actuator/health/snapshotFreshness}.
 * Excluded from the {@code liveness} probe group so containers can start cleanly and accept
 * an initial ingestion request before the first snapshot is activated.
 */
@Component("snapshotFreshness")
public class SnapshotFreshnessHealthIndicator implements HealthIndicator {

    private final SnapshotRepository snapshotRepository;
    private final ObservabilityProperties properties;
    private final Clock clock;

    @Autowired
    public SnapshotFreshnessHealthIndicator(
            SnapshotRepository snapshotRepository,
            ObservabilityProperties properties) {
        this(snapshotRepository, properties, Clock.systemUTC());
    }

    /**
     * Alternate constructor allowing unit tests to inject a deterministic {@link Clock}.
     */
    public SnapshotFreshnessHealthIndicator(
            SnapshotRepository snapshotRepository,
            ObservabilityProperties properties,
            Clock clock) {
        this.snapshotRepository = snapshotRepository;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public Health health() {
        Optional<SnapshotRecord> activeOpt = snapshotRepository.findActiveSnapshot();
        long maxAgeHours = Math.max(1L, properties.maxSnapshotAgeHours());

        if (activeOpt.isEmpty()) {
            return Health.outOfService()
                    .withDetail("reason", "No active sanctions snapshot has been ingested yet")
                    .withDetail("maxAllowedAgeHours", maxAgeHours)
                    .build();
        }

        SnapshotRecord active = activeOpt.get();
        Instant referenceTime = active.activatedAt() != null ? active.activatedAt() : active.ingestedAt();
        if (referenceTime == null) {
            return Health.down()
                    .withDetail("snapshotId", active.id())
                    .withDetail("reason", "Active snapshot is missing activation timestamp")
                    .build();
        }

        Duration age = Duration.between(referenceTime, Instant.now(clock));
        if (age.isNegative()) {
            age = Duration.ZERO;
        }
        double ageHours = BigDecimal.valueOf(age.toSeconds() / 3600.0)
                .setScale(2, RoundingMode.HALF_UP)
                .doubleValue();

        Health.Builder builder = (age.toHours() >= maxAgeHours)
                ? Health.down().withDetail("reason", "Active sanctions snapshot exceeds maximum age threshold")
                : Health.up();

        return builder
                .withDetail("snapshotId", active.id())
                .withDetail("sourceName", active.sourceName())
                .withDetail("parsedCount", active.parsedCount())
                .withDetail("publishedAt", active.publishedAt() != null ? active.publishedAt().toString() : "unknown")
                .withDetail("activatedAt", referenceTime.toString())
                .withDetail("ageHours", ageHours)
                .withDetail("maxAllowedAgeHours", maxAgeHours)
                .build();
    }
}
