package com.fintech.sanctions.monitoring;

import com.fintech.sanctions.audit.AuditChainVerificationResult;
import com.fintech.sanctions.audit.AuditLedgerService;
import com.fintech.sanctions.ingestion.IngestionRunResponse;
import com.fintech.sanctions.ingestion.IngestionService;
import com.fintech.sanctions.support.AbstractIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end integration tests for ongoing diff-based customer monitoring running on PostgreSQL 16.
 * Verifies synthetic customer enrollment, automatic re-screening when a new OFAC snapshot introduces
 * {@code ADDED}/{@code CHANGED} entries, audit chain recording, idempotent manual re-runs,
 * human alert resolution, and customer deactivation.
 */
@AutoConfigureMockMvc
class OngoingMonitoringIT extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(OngoingMonitoringIT.class);

    @Autowired
    private IngestionService ingestionService;

    @Autowired
    private MonitoringService monitoringService;

    @Autowired
    private AuditLedgerService auditLedgerService;

    @Autowired
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        resetDatabaseState();
    }

    @Test
    void rescreensCustomersAutomaticallyOnSnapshotDiffsAndSupportsAlertReview() throws Exception {
        // 1. Enroll 3 synthetic customers via REST API:
        //    - CUST-AURORA: clean in V1, becomes a hit in V2 when UID 10006 (AURORA MARITIME GROUP) is ADDED
        //    - CUST-SHAM:   present in V1 and CHANGED in V2 (UID 10002 gains IRAN program)
        //    - CUST-CLEAN:  unrelated customer who should never trigger an alert
        mockMvc.perform(post("/api/v1/customers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "externalCustomerId": "CUST-AURORA",
                                  "fullName": "Aurora Martime Group",
                                  "country": "Cyprus",
                                  "entityType": "ENTITY"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.externalCustomerId").value("CUST-AURORA"));

        mockMvc.perform(post("/api/v1/customers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "externalCustomerId": "CUST-SHAM",
                                  "fullName": "Al Sham Trading",
                                  "country": "Syria",
                                  "entityType": "ENTITY"
                                }
                                """))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/v1/customers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "externalCustomerId": "CUST-CLEAN",
                                  "fullName": "Jane Elizabeth Carter",
                                  "entityType": "INDIVIDUAL"
                                }
                                """))
                .andExpect(status().isCreated());

        // 2. Ingest V1: 5 entries ADDED -> CUST-SHAM hits 10002; CUST-AURORA & CUST-CLEAN stay clear
        IngestionRunResponse v1 = ingestionService.runIngestion("classpath:fixtures/sdn-v1.xml", null);
        log.info("V1 ongoing monitoring summary: {}", v1.rescreening());
        assertThat(v1.rescreening()).isNotNull();
        assertThat(v1.rescreening().changedUidsEvaluated()).isEqualTo(5);
        assertThat(v1.rescreening().customersEvaluated()).isEqualTo(3);
        assertThat(v1.rescreening().alertsCreated()).isEqualTo(1);

        // 3. Ingest V2: 10006 ADDED, 10002 CHANGED, 10004 REMOVED (2 actionable diff UIDs)
        //    Automatic re-screening must catch BOTH CUST-AURORA (fuzzy typo -> 10006 ADDED)
        //    and CUST-SHAM (10002 CHANGED), producing 2 new OPEN alerts on V2!
        IngestionRunResponse v2 = ingestionService.runIngestion("classpath:fixtures/sdn-v2.xml", null);
        log.info("V2 ongoing monitoring summary: {}", v2.rescreening());
        assertThat(v2.rescreening()).isNotNull();
        assertThat(v2.rescreening().changedUidsEvaluated()).isEqualTo(2);
        assertThat(v2.rescreening().customersEvaluated()).isEqualTo(3);
        assertThat(v2.rescreening().alertsCreated()).isEqualTo(2);

        List<RescreeningAlert> v2Alerts = monitoringService.listAlerts(AlertStatus.OPEN, v2.snapshotId(), 20);
        assertThat(v2Alerts)
                .extracting(RescreeningAlert::externalCustomerId, RescreeningAlert::matchedUid, RescreeningAlert::diffChangeType)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("CUST-AURORA", "10006", "ADDED"),
                        org.assertj.core.groups.Tuple.tuple("CUST-SHAM", "10002", "CHANGED")
                );

        // 4. Manual idempotent re-run against V2 must evaluate all 3 customers but create 0 duplicate alerts
        mockMvc.perform(post("/api/v1/monitoring/rescreen/{snapshotId}", v2.snapshotId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.changedUidsEvaluated").value(2))
                .andExpect(jsonPath("$.customersEvaluated").value(3))
                .andExpect(jsonPath("$.alertsCreated").value(0));

        // 5. Human reviewer resolves the CUST-AURORA alert as CONFIRMED_HIT via PATCH
        long auroraAlertId = v2Alerts.stream()
                .filter(a -> "CUST-AURORA".equals(a.externalCustomerId()))
                .findFirst()
                .orElseThrow()
                .id();

        mockMvc.perform(patch("/api/v1/monitoring/alerts/{alertId}", auroraAlertId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "CONFIRMED_HIT",
                                  "reviewerNote": "Verified against OFAC CYBER2 listing UID 10006"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED_HIT"))
                .andExpect(jsonPath("$.reviewedAt").isNotEmpty());

        // Filtering alerts by CONFIRMED_HIT returns the reviewed alert
        mockMvc.perform(get("/api/v1/monitoring/alerts?status=CONFIRMED_HIT"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(auroraAlertId));

        // 6. Every re-screen decision (3 in V1 + 3 in V2 + 3 in manual re-run = 9) is recorded
        //    in the hash-chained audit ledger with an unbroken chain
        AuditChainVerificationResult verified = auditLedgerService.verifyChain();
        assertThat(verified.valid()).isTrue();
        assertThat(verified.checkedEntries()).isEqualTo(9L);

        // 7. Deactivate CUST-CLEAN and verify only 2 active customers remain
        List<MonitoredCustomer> activeBefore = monitoringService.listActiveCustomers(10);
        long cleanCustomerId = activeBefore.stream()
                .filter(c -> "CUST-CLEAN".equals(c.externalCustomerId()))
                .findFirst()
                .orElseThrow()
                .id();

        mockMvc.perform(delete("/api/v1/customers/{customerId}", cleanCustomerId))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/v1/customers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
    }
}
