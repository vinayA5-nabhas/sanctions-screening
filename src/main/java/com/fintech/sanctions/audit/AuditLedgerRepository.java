package com.fintech.sanctions.audit;

import com.fintech.sanctions.matching.ScreeningDecision;
import com.fintech.sanctions.matching.ScreeningQuery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * JDBC repository for the append-only, hash-chained {@code audit_ledger} and the separate
 * {@code screening_subjects} PII table.
 * Serializes ledger appends with a narrow {@code SELECT ... FOR UPDATE} lock on the single-row
 * {@code audit_chain_head} table, held strictly for the duration of the audit insert transaction.
 */
@Repository
public class AuditLedgerRepository {

    private static final Logger log = LoggerFactory.getLogger(AuditLedgerRepository.class);
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final JdbcTemplate jdbcTemplate;
    private final AuditHashCalculator hashCalculator;
    private final JsonMapper jsonMapper;
    private final RowMapper<AuditLedgerEntry> entryRowMapper;

    public AuditLedgerRepository(
            JdbcTemplate jdbcTemplate,
            AuditHashCalculator hashCalculator,
            JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.hashCalculator = hashCalculator;
        this.jsonMapper = jsonMapper;
        this.entryRowMapper = (rs, rowNum) -> new AuditLedgerEntry(
                rs.getLong("seq_no"),
                rs.getObject("subject_ref", UUID.class),
                rs.getString("request_fingerprint").trim(),
                rs.getLong("snapshot_id"),
                rs.getString("matcher_config_version"),
                ScreeningDecision.valueOf(rs.getString("decision")),
                rs.getBigDecimal("top_score").setScale(4, RoundingMode.HALF_UP),
                rs.getString("matched_uid"),
                parseReasonCodes(rs.getString("reason_codes")),
                rs.getString("prev_hash").trim(),
                rs.getString("entry_hash").trim(),
                rs.getTimestamp("created_at").toInstant().truncatedTo(ChronoUnit.MILLIS)
        );
    }

    /**
     * Persists a pseudonymous subject PII row and appends a new hash-chained decision row
     * inside one short transaction. Acquires {@code SELECT ... FOR UPDATE} on {@code audit_chain_head}
     * to guarantee strictly linear sequence numbers and unbroken {@code prev_hash} links under concurrency.
     */
    @Transactional
    public AuditReceipt appendEntry(
            ScreeningQuery query,
            long snapshotId,
            String matcherConfigVersion,
            ScreeningDecision decision,
            double topScore,
            String matchedUid,
            List<String> reasonCodes) {

        // Prepare deterministic inputs before acquiring the chain-head lock to minimize lock hold time
        UUID subjectRef = UUID.randomUUID();
        String fingerprint = hashCalculator.fingerprintRequest(query);
        BigDecimal scaledScore = BigDecimal.valueOf(topScore).setScale(4, RoundingMode.HALF_UP);
        Instant recordedAt = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        String reasonCodesJson = jsonMapper.writeValueAsString(reasonCodes);

        // Store personal/subject attributes in the separate erasable table first
        jdbcTemplate.update("""
                INSERT INTO screening_subjects (
                    subject_ref, request_fingerprint, raw_name, dob_year,
                    nationality, country, entity_type, created_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                subjectRef,
                fingerprint,
                query.rawName(),
                query.dobYear(),
                query.nationality(),
                query.country(),
                query.entityType(),
                Timestamp.from(recordedAt));

        // Lock the single chain-head row so concurrent requests form a strictly linear hash chain
        ChainHeadRow head = jdbcTemplate.queryForObject("""
                SELECT last_seq_no, last_hash
                FROM audit_chain_head
                WHERE id = 1
                FOR UPDATE
                """,
                (rs, rowNum) -> new ChainHeadRow(rs.getLong("last_seq_no"), rs.getString("last_hash").trim()));

        if (head == null) {
            throw new IllegalStateException("audit_chain_head genesis row (id=1) is missing");
        }

        long nextSeqNo = head.lastSeqNo() + 1;
        String entryHash = hashCalculator.computeEntryHash(
                nextSeqNo,
                head.lastHash(),
                subjectRef,
                fingerprint,
                snapshotId,
                matcherConfigVersion,
                decision,
                scaledScore,
                matchedUid,
                reasonCodes,
                recordedAt
        );

        // Append immutable audit row (contains no raw PII)
        jdbcTemplate.update("""
                INSERT INTO audit_ledger (
                    seq_no, subject_ref, request_fingerprint, snapshot_id, matcher_config_version,
                    decision, top_score, matched_uid, reason_codes, prev_hash, entry_hash, created_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?)
                """,
                nextSeqNo,
                subjectRef,
                fingerprint,
                snapshotId,
                matcherConfigVersion,
                decision.name(),
                scaledScore,
                matchedUid,
                reasonCodesJson,
                head.lastHash(),
                entryHash,
                Timestamp.from(recordedAt));

        // Advance the chain head pointer before releasing the row lock on commit
        jdbcTemplate.update("""
                UPDATE audit_chain_head
                SET last_seq_no = ?, last_hash = ?, updated_at = ?
                WHERE id = 1
                """,
                nextSeqNo,
                entryHash,
                Timestamp.from(recordedAt));

        log.debug("Appended audit_ledger seqNo={} snapshotId={} decision={}", nextSeqNo, snapshotId, decision);
        return new AuditReceipt(nextSeqNo, subjectRef, entryHash, recordedAt);
    }

    /**
     * Reads the current chain head metadata without acquiring a write lock.
     */
    public AuditChainHead getChainHead() {
        AuditChainHead head = jdbcTemplate.queryForObject("""
                SELECT last_seq_no, last_hash, updated_at
                FROM audit_chain_head
                WHERE id = 1
                """,
                (rs, rowNum) -> new AuditChainHead(
                        rs.getLong("last_seq_no"),
                        rs.getString("last_hash").trim(),
                        rs.getTimestamp("updated_at").toInstant()
                ));
        if (head == null) {
            throw new IllegalStateException("audit_chain_head genesis row (id=1) is missing");
        }
        return head;
    }

    /**
     * Streams a bounded page of audit entries strictly after {@code afterSeqNo} in ascending order
     * so full-chain verification runs in constant memory even on large ledgers.
     */
    public List<AuditLedgerEntry> findBatchAfterSeqNo(long afterSeqNo, int batchSize) {
        return jdbcTemplate.query("""
                SELECT seq_no, subject_ref, request_fingerprint, snapshot_id, matcher_config_version,
                       decision, top_score, matched_uid, reason_codes, prev_hash, entry_hash, created_at
                FROM audit_ledger
                WHERE seq_no > ?
                ORDER BY seq_no ASC
                LIMIT ?
                """,
                entryRowMapper,
                afterSeqNo,
                batchSize);
    }

    /**
     * Lists the most recent audit ledger entries in reverse sequence order.
     */
    public List<AuditLedgerEntry> findRecentEntries(int limit) {
        return jdbcTemplate.query("""
                SELECT seq_no, subject_ref, request_fingerprint, snapshot_id, matcher_config_version,
                       decision, top_score, matched_uid, reason_codes, prev_hash, entry_hash, created_at
                FROM audit_ledger
                ORDER BY seq_no DESC
                LIMIT ?
                """,
                entryRowMapper,
                limit);
    }

    /**
     * Finds a single audit entry by its sequence number.
     */
    public Optional<AuditLedgerEntry> findBySeqNo(long seqNo) {
        List<AuditLedgerEntry> rows = jdbcTemplate.query("""
                SELECT seq_no, subject_ref, request_fingerprint, snapshot_id, matcher_config_version,
                       decision, top_score, matched_uid, reason_codes, prev_hash, entry_hash, created_at
                FROM audit_ledger
                WHERE seq_no = ?
                """,
                entryRowMapper,
                seqNo);
        return rows.stream().findFirst();
    }

    /**
     * Deletes personal subject attributes from {@code screening_subjects} for privacy/erasure requests
     * while leaving {@code audit_ledger} and its hash chain completely intact.
     */
    public boolean eraseSubject(UUID subjectRef) {
        int deleted = jdbcTemplate.update(
                "DELETE FROM screening_subjects WHERE subject_ref = ?",
                subjectRef);
        return deleted > 0;
    }

    private List<String> parseReasonCodes(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return jsonMapper.readValue(json, STRING_LIST_TYPE);
    }

    private record ChainHeadRow(long lastSeqNo, String lastHash) {
    }
}
