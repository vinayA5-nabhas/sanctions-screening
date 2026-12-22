package com.fintech.sanctions;

import com.fintech.sanctions.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Integration smoke test verifying that Flyway migrations (V1–V4) apply cleanly on PostgreSQL 16,
 * required matching extensions are active, and core schema invariants hold.
 */
class SchemaSmokeIT extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(SchemaSmokeIT.class);

    @Test
    void postgresExtensionsAndAuditGenesisRowAreReady() {
        resetDatabaseState();

        // Verify pg_trgm similarity function is installed and returns a reasonable score
        Double similarity = jdbcTemplate.queryForObject(
                "SELECT similarity('mohammad', 'muhammad')", Double.class);

        // Verify fuzzystrmatch Double Metaphone function is installed
        String metaphone = jdbcTemplate.queryForObject(
                "SELECT dmetaphone('shakespeare')", String.class);

        // Verify the audit chain head is at sequence 0
        Long seqNo = jdbcTemplate.queryForObject(
                "SELECT last_seq_no FROM audit_chain_head WHERE id = 1", Long.class);

        // Verify Spring Batch 6 metadata table exists from Flyway V2
        Long batchJobCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM batch_job_instance", Long.class);

        log.info("Verified Postgres extensions: similarity={}, dmetaphone={}, auditGenesisSeq={}, batchJobs={}",
                similarity, metaphone, seqNo, batchJobCount);

        assertThat(similarity).isGreaterThan(0.3);
        assertThat(metaphone).isNotBlank();
        assertThat(seqNo).isZero();
        assertThat(batchJobCount).isNotNull();
    }

    @Test
    void databaseAllowsOnlyOneActiveSnapshot() {
        resetDatabaseState();

        // Insert a first ACTIVE snapshot, which must succeed
        jdbcTemplate.update("""
                INSERT INTO snapshots (source_name, source_url, raw_sha256, status)
                VALUES ('OFAC_SDN_XML', 'https://example.test/1', ?, 'ACTIVE')
                """, "a".repeat(64));

        // Attempt to insert a second ACTIVE snapshot; the partial unique index must reject it
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO snapshots (source_name, source_url, raw_sha256, status)
                VALUES ('OFAC_SDN_XML', 'https://example.test/2', ?, 'ACTIVE')
                """, "b".repeat(64)))
                .isInstanceOf(DuplicateKeyException.class);

        resetDatabaseState();
    }
}
