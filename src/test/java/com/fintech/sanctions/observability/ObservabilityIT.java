package com.fintech.sanctions.observability;

import com.fintech.sanctions.ingestion.IngestionService;
import com.fintech.sanctions.matching.ScreeningQuery;
import com.fintech.sanctions.matching.ScreeningService;
import com.fintech.sanctions.monitoring.MonitoringService;
import com.fintech.sanctions.support.AbstractIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests verifying Spring Boot Actuator health probes (including {@code snapshotFreshness})
 * and Prometheus metric exports at {@code /actuator/prometheus} against PostgreSQL 16.
 */
@AutoConfigureMockMvc
class ObservabilityIT extends AbstractIntegrationTest {

    @Autowired
    private IngestionService ingestionService;

    @Autowired
    private ScreeningService screeningService;

    @Autowired
    private MonitoringService monitoringService;

    @Autowired
    private SanctionsMetrics sanctionsMetrics;

    @Autowired
    private MockMvc mockMvc;

    @BeforeEach
    void resetState() {
        resetDatabaseState();
        sanctionsMetrics.refreshDatabaseGauges();
    }

    @Test
    void keepsLivenessUpWhileReportingMissingSnapshotAndExportsMetricsAfterIngestion() throws Exception {
        // 1. Before first ingestion: liveness is UP (container can accept ingest trigger), overall health is 503
        mockMvc.perform(get("/actuator/health/liveness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.components.snapshotFreshness.status").value("OUT_OF_SERVICE"));

        // 2. Enroll one matching customer, ingest fixture, and execute one screening call
        monitoringService.registerCustomer("CUST-OBS-1", "Al Sham Trading", null, null, "Syria", "ENTITY");
        ingestionService.runIngestion("classpath:fixtures/sdn-v1.xml", null);
        screeningService.screen(new ScreeningQuery("Viktor Petrov", 1975, "Russia", null, "INDIVIDUAL"));

        // 3. Snapshot is now active and fresh -> overall health reports 200 UP with snapshot details
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components.snapshotFreshness.status").value("UP"))
                .andExpect(jsonPath("$.components.snapshotFreshness.details.parsedCount").value(5));

        // 4. Prometheus endpoint exposes all custom sanctions metrics including the configured application tag
        mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(
                        "sanctions_snapshot_active_entries{application=\"sanctions-screening\"} 5.0")))
                .andExpect(content().string(containsString("sanctions_snapshot_active_age_seconds")))
                .andExpect(content().string(containsString("sanctions_ingestion_runs_total")))
                .andExpect(content().string(containsString("sanctions_screening_decisions_total")))
                .andExpect(content().string(containsString("sanctions_audit_chain_head_seq")))
                .andExpect(content().string(containsString(
                        "sanctions_alerts_open_count{application=\"sanctions-screening\"} 1.0")));
    }
}
