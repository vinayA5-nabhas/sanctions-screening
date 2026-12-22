package com.fintech.sanctions.observability;

import com.fintech.sanctions.snapshots.SnapshotRecord;
import com.fintech.sanctions.snapshots.SnapshotRepository;
import com.fintech.sanctions.snapshots.SnapshotStatus;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link SnapshotFreshnessHealthIndicator}, confirming {@code OUT_OF_SERVICE}
 * when no snapshot exists, {@code UP} when fresh, and {@code DOWN} when age exceeds threshold.
 */
class SnapshotFreshnessHealthIndicatorTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-22T12:00:00Z");

    private final SnapshotRepository snapshotRepository = Mockito.mock(SnapshotRepository.class);
    private final ObservabilityProperties properties = new ObservabilityProperties(48L, 60_000L);
    private final SnapshotFreshnessHealthIndicator indicator = new SnapshotFreshnessHealthIndicator(
            snapshotRepository, properties, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));

    @Test
    void reportsOutOfServiceWhenNoActiveSnapshotExists() {
        when(snapshotRepository.findActiveSnapshot()).thenReturn(Optional.empty());

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.OUT_OF_SERVICE);
        assertThat(health.getDetails()).containsKey("reason");
    }

    @Test
    void reportsUpWhenActiveSnapshotIsFresh() {
        Instant activatedAt = Instant.parse("2026-12-22T00:00:00Z"); // 12h ago
        when(snapshotRepository.findActiveSnapshot()).thenReturn(Optional.of(sampleSnapshot(10L, activatedAt)));

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails())
                .containsEntry("snapshotId", 10L)
                .containsEntry("ageHours", 12.0);
    }

    @Test
    void reportsDownWhenActiveSnapshotExceedsMaxAge() {
        Instant activatedAt = Instant.parse("2026-12-19T00:00:00Z"); // 84h ago (> 48h max)
        when(snapshotRepository.findActiveSnapshot()).thenReturn(Optional.of(sampleSnapshot(9L, activatedAt)));

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails())
                .containsEntry("snapshotId", 9L)
                .containsEntry("ageHours", 84.0)
                .containsKey("reason");
    }

    private SnapshotRecord sampleSnapshot(long id, Instant activatedAt) {
        return new SnapshotRecord(
                id, "OFAC_SDN_XML", "https://example.test/sdn.xml", "/tmp/sdn.xml",
                activatedAt, activatedAt, activatedAt, "a".repeat(64), null, 5, 5,
                SnapshotStatus.ACTIVE, null);
    }
}
