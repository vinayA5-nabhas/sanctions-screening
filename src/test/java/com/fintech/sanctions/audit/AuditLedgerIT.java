package com.fintech.sanctions.audit;

import com.fintech.sanctions.ingestion.IngestionService;
import com.fintech.sanctions.matching.ScreeningQuery;
import com.fintech.sanctions.matching.ScreeningResult;
import com.fintech.sanctions.matching.ScreeningService;
import com.fintech.sanctions.support.AbstractIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessException;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end integration tests for the hash-chained audit ledger on PostgreSQL 16.
 * Verifies serialized chain integrity under concurrent screening requests, database-enforced
 * append-only immutability, tamper detection via {@code GET /api/v1/audit/verify}, and
 * privacy-preserving subject PII erasure without breaking the hash chain.
 */
@AutoConfigureMockMvc
class AuditLedgerIT extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(AuditLedgerIT.class);

    @Autowired
    private IngestionService ingestionService;

    @Autowired
    private ScreeningService screeningService;

    @Autowired
    private AuditLedgerService auditLedgerService;

    @Autowired
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        resetDatabaseState();
        ingestionService.runIngestion("classpath:fixtures/sdn-v1.xml", null);
    }

    @Test
    void maintainsUnbrokenLinearHashChainUnderConcurrentScreening() throws Exception {
        int workerCount = 12;
        ExecutorService pool = Executors.newFixedThreadPool(workerCount);
        CountDownLatch startGate = new CountDownLatch(1);

        try {
            List<Callable<ScreeningResult>> tasks = new ArrayList<>();
            for (int i = 0; i < workerCount; i++) {
                final int idx = i;
                tasks.add(() -> {
                    startGate.await();
                    String name = (idx % 2 == 0) ? "Viktor Petrov" : "Benign Customer " + idx;
                    return screeningService.screen(new ScreeningQuery(name, null, null, null, null));
                });
            }

            List<Future<ScreeningResult>> futures = tasks.stream().map(pool::submit).toList();
            startGate.countDown();

            List<ScreeningResult> results = new ArrayList<>();
            for (Future<ScreeningResult> f : futures) {
                results.add(f.get());
            }

            // Every concurrent call must receive a distinct sequence number in 1..12
            Set<Long> seqNos = results.stream()
                    .map(r -> r.audit().seqNo())
                    .collect(Collectors.toSet());
            assertThat(seqNos).hasSize(workerCount);

            // Full chain verification via REST endpoint must report valid=true across all 12 entries
            mockMvc.perform(get("/api/v1/audit/verify"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.valid").value(true))
                    .andExpect(jsonPath("$.checkedEntries").value(workerCount))
                    .andExpect(jsonPath("$.headSeqNo").value(workerCount));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void enforcesAppendOnlyTriggerAndDetectsPrivilegedTampering() throws Exception {
        screeningService.screen(new ScreeningQuery("Viktor Petrov", 1975, "Russia", null, null));
        screeningService.screen(new ScreeningQuery("AL SHAM TRADING", null, null, "Syria", null));
        screeningService.screen(new ScreeningQuery("Clean Person", null, null, null, null));

        // 1. Direct UPDATE and DELETE on audit_ledger must be rejected by the PostgreSQL trigger
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE audit_ledger SET decision = 'NO_MATCH' WHERE seq_no = 2"))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "DELETE FROM audit_ledger WHERE seq_no = 2"))
                .isInstanceOf(DataAccessException.class);

        // 2. Simulate rogue DBA tampering by temporarily bypassing the trigger and modifying row 2
        jdbcTemplate.execute("ALTER TABLE audit_ledger DISABLE TRIGGER trg_audit_ledger_append_only");
        try {
            jdbcTemplate.update("UPDATE audit_ledger SET decision = 'NO_MATCH' WHERE seq_no = 2");
        } finally {
            jdbcTemplate.execute("ALTER TABLE audit_ledger ENABLE TRIGGER trg_audit_ledger_append_only");
        }

        // 3. Verifier endpoint must return HTTP 409 Conflict pinpointing seqNo=2
        mockMvc.perform(get("/api/v1/audit/verify"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.brokenAtSeqNo").value(2));
    }

    @Test
    void erasesSubjectPiiWhileKeepingAuditHashChainIntact() throws Exception {
        ScreeningResult result = screeningService.screen(
                new ScreeningQuery("José María Mendoza-Cruz", 1981, "Mexico", null, "INDIVIDUAL"));
        UUID subjectRef = result.audit().subjectRef();

        // Confirm PII row initially exists in screening_subjects
        Integer beforeCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM screening_subjects WHERE subject_ref = ?",
                Integer.class, subjectRef);
        assertThat(beforeCount).isEqualTo(1);

        // Erase personal data via DELETE /api/v1/audit/subjects/{subjectRef}
        mockMvc.perform(delete("/api/v1/audit/subjects/{subjectRef}", subjectRef))
                .andExpect(status().isNoContent());

        Integer afterCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM screening_subjects WHERE subject_ref = ?",
                Integer.class, subjectRef);
        assertThat(afterCount).isZero();

        // Second erasure for the same ID must return 404 Not Found
        mockMvc.perform(delete("/api/v1/audit/subjects/{subjectRef}", subjectRef))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.title").value("Subject Not Found"));

        // Audit chain must remain 100% valid after PII deletion
        AuditChainVerificationResult verified = auditLedgerService.verifyChain();
        log.info("Post-erasure verification result: {}", verified);
        assertThat(verified.valid()).isTrue();
        assertThat(verified.checkedEntries()).isEqualTo(1L);

        // Recent audit entries endpoint must still return the preserved decision record
        mockMvc.perform(get("/api/v1/audit/entries?limit=5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].seqNo").value(1))
                .andExpect(jsonPath("$[0].subjectRef").value(subjectRef.toString()));
    }
}
