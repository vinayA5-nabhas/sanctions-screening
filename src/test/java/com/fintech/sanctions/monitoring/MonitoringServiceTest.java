package com.fintech.sanctions.monitoring;

import com.fintech.sanctions.matching.MatcherProperties;
import com.fintech.sanctions.matching.ScreeningService;
import com.fintech.sanctions.observability.SanctionsMetrics;
import com.fintech.sanctions.snapshots.SnapshotRecord;
import com.fintech.sanctions.snapshots.SnapshotRepository;
import com.fintech.sanctions.snapshots.SnapshotStatus;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link MonitoringService}, verifying short-circuiting when a snapshot diff
 * contains no actionable changes and guarding valid human alert-review resolutions.
 */
class MonitoringServiceTest {

    private final MonitoringRepository monitoringRepository = Mockito.mock(MonitoringRepository.class);
    private final SnapshotRepository snapshotRepository = Mockito.mock(SnapshotRepository.class);
    private final ScreeningService screeningService = Mockito.mock(ScreeningService.class);
    private final SanctionsMetrics sanctionsMetrics = Mockito.mock(SanctionsMetrics.class);
    private final MatcherProperties properties = new MatcherProperties(
            "v2.0-fuzzy", 0.85, 0.95, 0.12, 0.05, 0.15, 0.03, 0.02, 10, 0.35, 100, 0.20, 0.50);

    private final MonitoringService service = new MonitoringService(
            monitoringRepository, snapshotRepository, screeningService, properties, sanctionsMetrics);

    @Test
    void skipsRescreeningWhenSnapshotDiffHasNoAddedOrChangedEntries() {
        SnapshotRecord snapshot = new SnapshotRecord(
                42L, "OFAC_SDN_XML", "https://example.test/sdn.xml", "/tmp/sdn.xml",
                Instant.now(), Instant.now(), Instant.now(), "a".repeat(64), null, 5, 5,
                SnapshotStatus.ACTIVE, null);

        when(snapshotRepository.findById(42L)).thenReturn(Optional.of(snapshot));
        when(monitoringRepository.findActionableDiffUids(42L)).thenReturn(Map.of());

        RescreeningSummary summary = service.rescreenForSnapshot(42L);

        assertThat(summary).isEqualTo(new RescreeningSummary(42L, 0, 0, 0));
        verifyNoInteractions(screeningService);
    }

    @Test
    void rejectsResolvingAlertBackToOpenStatus() {
        assertThatThrownBy(() -> service.reviewAlert(1L, AlertStatus.OPEN, "reopen"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CONFIRMED_HIT");
    }
}
