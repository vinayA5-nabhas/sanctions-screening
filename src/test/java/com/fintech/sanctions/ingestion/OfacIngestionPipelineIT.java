package com.fintech.sanctions.ingestion;

import com.fintech.sanctions.snapshots.SnapshotDiffRecord;
import com.fintech.sanctions.snapshots.SnapshotRecord;
import com.fintech.sanctions.snapshots.SnapshotRepository;
import com.fintech.sanctions.snapshots.SnapshotStatus;
import com.fintech.sanctions.support.AbstractIntegrationTest;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end integration tests for the 3-step Spring Batch OFAC ingestion pipeline running against
 * a real PostgreSQL 16 Testcontainer. Covers hash verification, snapshot activation, diff computation,
 * declared-count checks, sharp-drop circuit breaking, malformed XML handling, and REST endpoints.
 */
@AutoConfigureMockMvc
class OfacIngestionPipelineIT extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(OfacIngestionPipelineIT.class);

    // Precomputed SHA-256 digests of the binary classpath XML fixtures
    private static final String V1_SHA256 = "f90d06819a557d04c56b7f1bf79d10e315a4644df588f4542b30608b8c12a9fa";
    private static final String V2_SHA256 = "75c7b79dd06d2fd81c1604b1927a928f808e34b570f39e4d376392935e870b3c";

    @Autowired
    private IngestionService ingestionService;

    @Autowired
    private SnapshotRepository snapshotRepository;

    @Autowired
    private MockMvc mockMvc;

    @BeforeEach
    void resetSnapshots() {
        resetDatabaseState();
    }

    @Test
    void ingestsV1WithVerifiedHashAndComputesDiffsOnV2Activation() {
        // 1. Ingest V1 fixture with exact expected SHA-256
        IngestionRunResponse v1 = ingestionService.runIngestion("classpath:fixtures/sdn-v1.xml", V1_SHA256);
        log.info("V1 ingestion result: {}", v1);

        assertThat(v1.batchStatus()).isEqualTo("COMPLETED");
        assertThat(v1.snapshotStatus()).isEqualTo(SnapshotStatus.ACTIVE);
        assertThat(v1.parsedCount()).isEqualTo(5);
        assertThat(v1.diff()).isNotNull();
        assertThat(v1.diff().addedCount()).isEqualTo(5);

        // Verify archived file exists on disk and normalized names were populated
        SnapshotRecord activeV1 = snapshotRepository.findActiveSnapshot().orElseThrow();
        assertThat(Files.exists(Path.of(activeV1.archivedFilePath()))).isTrue();
        Integer stagedNames = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sanctions_names WHERE snapshot_id = ?",
                Integer.class, activeV1.id());
        assertThat(stagedNames).isEqualTo(9);

        // 2. Ingest V2 fixture: 10002 CHANGED, 10004 REMOVED, 10006 ADDED
        IngestionRunResponse v2 = ingestionService.runIngestion("classpath:fixtures/sdn-v2.xml", V2_SHA256);
        log.info("V2 ingestion result: {}", v2);

        assertThat(v2.batchStatus()).isEqualTo("COMPLETED");
        assertThat(v2.snapshotStatus()).isEqualTo(SnapshotStatus.ACTIVE);
        assertThat(v2.diff().fromSnapshotId()).isEqualTo(activeV1.id());
        assertThat(v2.diff().addedCount()).isEqualTo(1);
        assertThat(v2.diff().removedCount()).isEqualTo(1);
        assertThat(v2.diff().changedCount()).isEqualTo(1);

        // Previous snapshot must now be SUPERSEDED and V2 must be the sole ACTIVE snapshot
        assertThat(snapshotRepository.findById(activeV1.id()).orElseThrow().status())
                .isEqualTo(SnapshotStatus.SUPERSEDED);
        assertThat(snapshotRepository.findActiveSnapshot().orElseThrow().id())
                .isEqualTo(v2.snapshotId());

        // Inspect exact diff rows for ongoing monitoring
        List<SnapshotDiffRecord> diffs = snapshotRepository.findDiffsForSnapshot(v2.snapshotId());
        assertThat(diffs)
                .extracting(SnapshotDiffRecord::uid, SnapshotDiffRecord::changeType)
                .containsExactlyInAnyOrder(
                        Tuple.tuple("10006", "ADDED"),
                        Tuple.tuple("10004", "REMOVED"),
                        Tuple.tuple("10002", "CHANGED")
                );
    }

    @Test
    void rejectsSha256MismatchAndPreservesActiveSnapshot() {
        IngestionRunResponse baseline = ingestionService.runIngestion("classpath:fixtures/sdn-v1.xml", V1_SHA256);
        assertThat(baseline.snapshotStatus()).isEqualTo(SnapshotStatus.ACTIVE);

        // Supply a wrong 64-char SHA-256 digest
        IngestionRunResponse rejected = ingestionService.runIngestion(
                "classpath:fixtures/sdn-v2.xml", "0".repeat(64));

        assertThat(rejected.batchStatus()).isEqualTo("FAILED");
        assertThat(rejected.failureReason()).containsIgnoringCase("SHA-256 mismatch");
        assertThat(snapshotRepository.findActiveSnapshot().orElseThrow().id()).isEqualTo(baseline.snapshotId());
    }

    @Test
    void rejectsDeclaredCountMismatchSharpDropAndMalformedXml() {
        IngestionRunResponse baseline = ingestionService.runIngestion("classpath:fixtures/sdn-v1.xml", V1_SHA256);
        long baselineId = baseline.snapshotId();

        // 1. Declared count (10) != parsed count (2) -> must fail and mark staging snapshot FAILED
        IngestionRunResponse mismatch = ingestionService.runIngestion("classpath:fixtures/sdn-count-mismatch.xml", null);
        assertThat(mismatch.batchStatus()).isEqualTo("FAILED");
        assertThat(mismatch.snapshotStatus()).isEqualTo(SnapshotStatus.FAILED);
        assertThat(mismatch.failureReason()).contains("Record count mismatch");

        // 2. Sharp drop from 5 to 2 (60% > 20% maxDropRatio) -> circuit breaker must refuse activation
        IngestionRunResponse sharpDrop = ingestionService.runIngestion("classpath:fixtures/sdn-sharp-drop.xml", null);
        assertThat(sharpDrop.batchStatus()).isEqualTo("FAILED");
        assertThat(sharpDrop.snapshotStatus()).isEqualTo(SnapshotStatus.FAILED);
        assertThat(sharpDrop.failureReason()).contains("Circuit breaker");

        // 3. Truncated/malformed XML -> must fail cleanly
        IngestionRunResponse malformed = ingestionService.runIngestion("classpath:fixtures/sdn-malformed.xml", null);
        assertThat(malformed.batchStatus()).isEqualTo("FAILED");
        assertThat(malformed.snapshotStatus()).isEqualTo(SnapshotStatus.FAILED);

        // Baseline snapshot must remain ACTIVE throughout all three failures
        assertThat(snapshotRepository.findActiveSnapshot().orElseThrow().id()).isEqualTo(baselineId);
    }

    @Test
    void exposesIngestionAndSnapshotRestEndpoints() throws Exception {
        // Trigger ingestion via HTTP POST
        mockMvc.perform(post("/api/v1/ingestion/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sourceUrl": "classpath:fixtures/sdn-v1.xml",
                                  "expectedSha256": "%s"
                                }
                                """.formatted(V1_SHA256)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batchStatus").value("COMPLETED"))
                .andExpect(jsonPath("$.snapshotStatus").value("ACTIVE"))
                .andExpect(jsonPath("$.parsedCount").value(5));

        // Verify GET /api/v1/snapshots/active returns the activated snapshot
        mockMvc.perform(get("/api/v1/snapshots/active"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.rawSha256").value(V1_SHA256))
                .andExpect(jsonPath("$.parsedCount").value(5));

        // Verify invalid ingestion returns HTTP 422
        mockMvc.perform(post("/api/v1/ingestion/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sourceUrl": "classpath:fixtures/sdn-count-mismatch.xml"
                                }
                                """))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.batchStatus").value("FAILED"));
    }
}
