package com.fintech.sanctions.snapshots;

import com.fintech.sanctions.ingestion.ParsedSdnEntry;
import com.fintech.sanctions.ingestion.ParsedSdnName;
import com.fintech.sanctions.matching.NameNormalizer;
import com.fintech.sanctions.matching.NormalizedName;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * JDBC repository managing versioned sanctions snapshots, high-throughput batched staging writes,
 * snapshot-to-snapshot diffs, and atomic activation flips in PostgreSQL.
 */
@Repository
public class SnapshotRepository {

    private static final Logger log = LoggerFactory.getLogger(SnapshotRepository.class);

    private static final RowMapper<SnapshotRecord> SNAPSHOT_MAPPER = (rs, rowNum) -> new SnapshotRecord(
            rs.getLong("id"),
            rs.getString("source_name"),
            rs.getString("source_url"),
            rs.getString("archived_file_path"),
            toInstant(rs.getTimestamp("published_at")),
            toInstant(rs.getTimestamp("ingested_at")),
            toInstant(rs.getTimestamp("activated_at")),
            rs.getString("raw_sha256"),
            rs.getString("expected_sha256"),
            (Integer) rs.getObject("declared_count"),
            rs.getInt("parsed_count"),
            SnapshotStatus.valueOf(rs.getString("status")),
            rs.getString("failure_reason")
    );

    private static final RowMapper<SnapshotDiffRecord> DIFF_MAPPER = (rs, rowNum) -> new SnapshotDiffRecord(
            rs.getLong("id"),
            (Long) rs.getObject("from_snapshot_id"),
            rs.getLong("to_snapshot_id"),
            rs.getString("uid"),
            rs.getString("change_type"),
            toInstant(rs.getTimestamp("created_at"))
    );

    private final JdbcTemplate jdbcTemplate;
    private final NameNormalizer nameNormalizer;
    private final JsonMapper jsonMapper;

    public SnapshotRepository(JdbcTemplate jdbcTemplate, NameNormalizer nameNormalizer, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.nameNormalizer = nameNormalizer;
        this.jsonMapper = jsonMapper;
    }

    /**
     * Inserts a new snapshot row in {@link SnapshotStatus#STAGING} state and returns its generated ID.
     */
    public long createStagingSnapshot(
            String sourceName,
            String sourceUrl,
            String archivedFilePath,
            String rawSha256,
            String expectedSha256) {

        Long id = jdbcTemplate.queryForObject("""
                INSERT INTO snapshots (
                    source_name, source_url, archived_file_path, raw_sha256, expected_sha256, status
                )
                VALUES (?, ?, ?, ?, ?, 'STAGING')
                RETURNING id
                """,
                Long.class,
                sourceName, sourceUrl, archivedFilePath, rawSha256, expectedSha256);

        if (id == null) {
            throw new IllegalStateException("Failed to create staging snapshot row");
        }
        log.info("Created staging snapshot id={} source={} sha256={}", id, sourceName, rawSha256);
        return id;
    }

    /**
     * Updates the staging snapshot with publish date and declared record count parsed from the XML header.
     */
    public void updateHeaderMetadata(long snapshotId, Instant publishedAt, Integer declaredCount) {
        jdbcTemplate.update("""
                UPDATE snapshots
                SET published_at = ?, declared_count = ?
                WHERE id = ?
                """,
                publishedAt != null ? Timestamp.from(publishedAt) : null,
                declaredCount,
                snapshotId);
        log.debug("Updated header metadata for snapshotId={}: publishedAt={}, declaredCount={}",
                snapshotId, publishedAt, declaredCount);
    }

    /**
     * Idempotently stages a chunk of parsed OFAC entries and their normalized names into PostgreSQL
     * in four bulk JDBC operations per chunk (batch entry upsert, bulk ID lookup, bulk child-name cleanup,
     * and batch name insert) to maximize ingestion throughput while preserving chunk-restart idempotency.
     */
    public void upsertEntriesAndNames(long snapshotId, List<? extends ParsedSdnEntry> entries) {
        if (entries.isEmpty()) {
            return;
        }

        // Deduplicate entries within the same chunk by UID so batch ON CONFLICT never collides on one statement
        Map<String, ParsedSdnEntry> uniqueByUid = new LinkedHashMap<>();
        for (ParsedSdnEntry entry : entries) {
            uniqueByUid.put(entry.uid(), entry);
        }
        List<ParsedSdnEntry> batchEntries = new ArrayList<>(uniqueByUid.values());

        // Round trip 1: Batch-upsert all parent entries for the chunk
        jdbcTemplate.batchUpdate("""
                INSERT INTO sanctions_entries (
                    snapshot_id, uid, entry_type, programs, dob_years,
                    nationalities, countries, content_hash, raw_metadata
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                ON CONFLICT (snapshot_id, uid) DO UPDATE SET
                    entry_type = EXCLUDED.entry_type,
                    programs = EXCLUDED.programs,
                    dob_years = EXCLUDED.dob_years,
                    nationalities = EXCLUDED.nationalities,
                    countries = EXCLUDED.countries,
                    content_hash = EXCLUDED.content_hash,
                    raw_metadata = EXCLUDED.raw_metadata
                """,
                batchEntries,
                batchEntries.size(),
                (ps, entry) -> {
                    Connection con = ps.getConnection();
                    ps.setLong(1, snapshotId);
                    ps.setString(2, entry.uid());
                    ps.setString(3, entry.entryType());
                    ps.setArray(4, con.createArrayOf("text", entry.programs().toArray(String[]::new)));
                    ps.setArray(5, con.createArrayOf("integer", entry.dobYears().toArray(Integer[]::new)));
                    ps.setArray(6, con.createArrayOf("text", entry.nationalities().toArray(String[]::new)));
                    ps.setArray(7, con.createArrayOf("text", entry.countries().toArray(String[]::new)));
                    ps.setString(8, entry.contentHash());
                    ps.setString(9, serializeMetadata(entry));
                });

        // Round trip 2: Fetch generated database IDs for all UIDs in the chunk in one query
        String[] uidArray = batchEntries.stream().map(ParsedSdnEntry::uid).toArray(String[]::new);
        Map<String, Long> uidToEntryId = jdbcTemplate.execute((Connection con) -> {
            PreparedStatement ps = con.prepareStatement(
                    "SELECT id, uid FROM sanctions_entries WHERE snapshot_id = ? AND uid = ANY(?)");
            ps.setLong(1, snapshotId);
            ps.setArray(2, con.createArrayOf("text", uidArray));
            return ps;
        }, (PreparedStatement ps) -> {
            Map<String, Long> map = new HashMap<>(batchEntries.size() * 2);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    map.put(rs.getString("uid"), rs.getLong("id"));
                }
            }
            return map;
        });

        if (uidToEntryId == null || uidToEntryId.size() != batchEntries.size()) {
            throw new IllegalStateException("Failed to resolve staged entry IDs for snapshotId=" + snapshotId);
        }

        // Round trip 3: Clear any previously staged names for these entry IDs so replays stay idempotent
        Long[] entryIds = uidToEntryId.values().toArray(Long[]::new);
        jdbcTemplate.execute((Connection con) -> {
            PreparedStatement ps = con.prepareStatement("DELETE FROM sanctions_names WHERE entry_id = ANY(?)");
            ps.setArray(1, con.createArrayOf("bigint", entryIds));
            return ps;
        }, (PreparedStatement ps) -> ps.executeUpdate());

        // Normalize all primary and alias names (including Double Metaphone & Beider-Morse keys)
        List<NameRowToInsert> namesToInsert = new ArrayList<>(batchEntries.size() * 2);
        for (ParsedSdnEntry entry : batchEntries) {
            long entryId = uidToEntryId.get(entry.uid());
            for (ParsedSdnName name : entry.names()) {
                NormalizedName normalized = nameNormalizer.normalize(name.rawName());
                if (normalized.normalizedName().isBlank()) {
                    continue;
                }
                namesToInsert.add(new NameRowToInsert(
                        entryId,
                        snapshotId,
                        entry.uid(),
                        name.nameType(),
                        name.aliasStrength(),
                        name.rawName(),
                        normalized.normalizedName(),
                        normalized.sortedTokens(),
                        normalized.phoneticKey(),
                        normalized.beiderMorseKey()
                ));
            }
        }

        // Round trip 4: Batch-insert all normalized name rows for the chunk in one JDBC round trip
        if (!namesToInsert.isEmpty()) {
            jdbcTemplate.batchUpdate("""
                    INSERT INTO sanctions_names (
                        entry_id, snapshot_id, uid, name_type, alias_strength,
                        raw_name, normalized_name, sorted_tokens, phonetic_key, beider_morse_key
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    namesToInsert,
                    namesToInsert.size(),
                    (ps, row) -> {
                        ps.setLong(1, row.entryId());
                        ps.setLong(2, row.snapshotId());
                        ps.setString(3, row.uid());
                        ps.setString(4, row.nameType());
                        if (row.aliasStrength() != null) {
                            ps.setString(5, row.aliasStrength());
                        } else {
                            ps.setNull(5, Types.VARCHAR);
                        }
                        ps.setString(6, row.rawName());
                        ps.setString(7, row.normalizedName());
                        ps.setString(8, row.sortedTokens());
                        ps.setString(9, row.phoneticKey());
                        ps.setString(10, row.beiderMorseKey());
                    });
        }
    }

    /**
     * Counts staged entries currently stored under the given snapshot.
     */
    public int countEntriesForSnapshot(long snapshotId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sanctions_entries WHERE snapshot_id = ?",
                Integer.class,
                snapshotId);
        return count != null ? count : 0;
    }

    /**
     * Atomically computes entry-level diffs against the previous {@link SnapshotStatus#ACTIVE} snapshot,
     * supersedes the previous snapshot, and promotes the staging snapshot to {@link SnapshotStatus#ACTIVE}
     * within a single database transaction.
     */
    @Transactional
    public SnapshotDiffSummary computeDiffAndActivate(long stagingSnapshotId, int parsedCount) {
        Optional<SnapshotRecord> previousActive = findActiveSnapshot();
        Long fromSnapshotId = previousActive.map(SnapshotRecord::id).orElse(null);

        // Clear any stale diff rows for this target snapshot before recomputing
        jdbcTemplate.update("DELETE FROM snapshot_diffs WHERE to_snapshot_id = ?", stagingSnapshotId);

        int added;
        int removed = 0;
        int changed = 0;

        if (fromSnapshotId == null) {
            // First-ever snapshot: every staged entry is classified as ADDED
            added = jdbcTemplate.update("""
                    INSERT INTO snapshot_diffs (from_snapshot_id, to_snapshot_id, uid, change_type)
                    SELECT NULL, snapshot_id, uid, 'ADDED'
                    FROM sanctions_entries
                    WHERE snapshot_id = ?
                    """, stagingSnapshotId);
        } else {
            // Entries present in the new snapshot but absent from the previous active snapshot
            added = jdbcTemplate.update("""
                    INSERT INTO snapshot_diffs (from_snapshot_id, to_snapshot_id, uid, change_type)
                    SELECT ?, curr.snapshot_id, curr.uid, 'ADDED'
                    FROM sanctions_entries curr
                    LEFT JOIN sanctions_entries prev
                           ON prev.snapshot_id = ? AND prev.uid = curr.uid
                    WHERE curr.snapshot_id = ? AND prev.uid IS NULL
                    """, fromSnapshotId, fromSnapshotId, stagingSnapshotId);

            // Entries present in the previous active snapshot but removed from the new snapshot
            removed = jdbcTemplate.update("""
                    INSERT INTO snapshot_diffs (from_snapshot_id, to_snapshot_id, uid, change_type)
                    SELECT ?, ?, prev.uid, 'REMOVED'
                    FROM sanctions_entries prev
                    LEFT JOIN sanctions_entries curr
                           ON curr.snapshot_id = ? AND curr.uid = prev.uid
                    WHERE prev.snapshot_id = ? AND curr.uid IS NULL
                    """, fromSnapshotId, stagingSnapshotId, stagingSnapshotId, fromSnapshotId);

            // Entries present in both snapshots whose canonical content_hash changed
            changed = jdbcTemplate.update("""
                    INSERT INTO snapshot_diffs (from_snapshot_id, to_snapshot_id, uid, change_type)
                    SELECT ?, curr.snapshot_id, curr.uid, 'CHANGED'
                    FROM sanctions_entries curr
                    INNER JOIN sanctions_entries prev
                            ON prev.snapshot_id = ? AND prev.uid = curr.uid
                    WHERE curr.snapshot_id = ? AND curr.content_hash <> prev.content_hash
                    """, fromSnapshotId, fromSnapshotId, stagingSnapshotId);

            // Supersede the previous ACTIVE snapshot before flipping the pointer
            jdbcTemplate.update(
                    "UPDATE snapshots SET status = 'SUPERSEDED' WHERE id = ? AND status = 'ACTIVE'",
                    fromSnapshotId);
        }

        // Flip the staging snapshot to ACTIVE; PostgreSQL partial unique index guards exclusivity
        int updated = jdbcTemplate.update("""
                UPDATE snapshots
                SET status = 'ACTIVE', parsed_count = ?, activated_at = NOW(), failure_reason = NULL
                WHERE id = ? AND status = 'STAGING'
                """, parsedCount, stagingSnapshotId);

        if (updated != 1) {
            throw new IllegalStateException("Expected staging snapshot id=" + stagingSnapshotId + " to transition to ACTIVE");
        }

        log.info("Activated snapshotId={} (previous={}): parsedCount={}, diff=[added={}, removed={}, changed={}]",
                stagingSnapshotId, fromSnapshotId, parsedCount, added, removed, changed);

        return new SnapshotDiffSummary(fromSnapshotId, stagingSnapshotId, added, removed, changed);
    }

    /**
     * Marks a staging snapshot as {@link SnapshotStatus#FAILED} in an independent transaction
     * so the failure audit record survives any rollback in the batch step.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markFailed(long snapshotId, String failureReason) {
        String truncatedReason = failureReason != null && failureReason.length() > 1000
                ? failureReason.substring(0, 1000)
                : failureReason;

        jdbcTemplate.update("""
                UPDATE snapshots
                SET status = 'FAILED', failure_reason = ?
                WHERE id = ? AND status = 'STAGING'
                """, truncatedReason, snapshotId);
        log.warn("Marked staging snapshotId={} as FAILED: {}", snapshotId, truncatedReason);
    }

    /**
     * Returns the single currently active snapshot, if one has been activated.
     */
    public Optional<SnapshotRecord> findActiveSnapshot() {
        List<SnapshotRecord> results = jdbcTemplate.query(
                "SELECT * FROM snapshots WHERE status = 'ACTIVE'",
                SNAPSHOT_MAPPER);
        return results.stream().findFirst();
    }

    /**
     * Looks up a snapshot by its primary key.
     */
    public Optional<SnapshotRecord> findById(long snapshotId) {
        List<SnapshotRecord> results = jdbcTemplate.query(
                "SELECT * FROM snapshots WHERE id = ?",
                SNAPSHOT_MAPPER,
                snapshotId);
        return results.stream().findFirst();
    }

    /**
     * Lists the most recently ingested snapshots in reverse chronological order.
     */
    public List<SnapshotRecord> findRecentSnapshots(int limit) {
        return jdbcTemplate.query(
                "SELECT * FROM snapshots ORDER BY id DESC LIMIT ?",
                SNAPSHOT_MAPPER,
                limit);
    }

    /**
     * Retrieves all entry-level diff records generated for a given snapshot.
     */
    public List<SnapshotDiffRecord> findDiffsForSnapshot(long toSnapshotId) {
        return jdbcTemplate.query(
                "SELECT * FROM snapshot_diffs WHERE to_snapshot_id = ? ORDER BY change_type, uid",
                DIFF_MAPPER,
                toSnapshotId);
    }

    private String serializeMetadata(ParsedSdnEntry entry) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("entryType", entry.entryType());
        metadata.put("programs", entry.programs());
        metadata.put("dobYears", entry.dobYears());
        metadata.put("nationalities", entry.nationalities());
        metadata.put("countries", entry.countries());
        metadata.put("nameCount", entry.names().size());
        return jsonMapper.writeValueAsString(metadata);
    }

    private static Instant toInstant(Timestamp ts) {
        return ts != null ? ts.toInstant() : null;
    }

    /**
     * Internal carrier holding a single normalized name row ready for JDBC batch insertion.
     */
    private record NameRowToInsert(
            long entryId,
            long snapshotId,
            String uid,
            String nameType,
            String aliasStrength,
            String rawName,
            String normalizedName,
            String sortedTokens,
            String phoneticKey,
            String beiderMorseKey
    ) {
    }
}
