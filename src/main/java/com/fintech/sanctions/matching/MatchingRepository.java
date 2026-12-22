package com.fintech.sanctions.matching;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * PostgreSQL indexed candidate-retrieval repository for sanctions matching.
 * Combines exact normalized, token-sorted, GIN {@code pg_trgm} trigram similarity ({@code %} operator),
 * Double Metaphone phonetic keys, and Beider-Morse phonetic keys scoped to a single active snapshot
 * (or to a specific subset of {@code ADDED}/{@code CHANGED} diff UIDs for ongoing monitoring)
 * so screening never performs a full-table scan.
 */
@Repository
public class MatchingRepository {

    private static final Logger log = LoggerFactory.getLogger(MatchingRepository.class);

    private static final RowMapper<CandidateRow> CANDIDATE_MAPPER = (rs, rowNum) -> new CandidateRow(
            rs.getLong("entry_id"),
            rs.getString("uid"),
            rs.getString("entry_type"),
            readStringArray(rs.getArray("programs")),
            readIntegerArray(rs.getArray("dob_years")),
            readStringArray(rs.getArray("nationalities")),
            readStringArray(rs.getArray("countries")),
            rs.getString("name_type"),
            rs.getString("alias_strength"),
            rs.getString("raw_name"),
            rs.getString("normalized_name"),
            rs.getString("sorted_tokens"),
            rs.getString("phonetic_key"),
            rs.getString("beider_morse_key")
    );

    private final JdbcTemplate jdbcTemplate;
    private final MatcherProperties properties;

    public MatchingRepository(JdbcTemplate jdbcTemplate, MatcherProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.properties = properties;
    }

    /**
     * Retrieves bounded, index-backed candidate rows from the specified snapshot using exact,
     * trigram ({@code pg_trgm}), and phonetic (Double Metaphone + Beider-Morse) predicates.
     */
    @Transactional(readOnly = true)
    public List<CandidateRow> findCandidates(
            long snapshotId,
            NormalizedName queryName,
            String entityTypeFilter) {
        return queryCandidates(snapshotId, queryName, entityTypeFilter, null);
    }

    /**
     * Retrieves candidate rows restricted strictly to the supplied {@code allowedUids}
     * (used by ongoing monitoring to re-screen stored customers only against {@code ADDED}/{@code CHANGED}
     * snapshot diff entries).
     */
    @Transactional(readOnly = true)
    public List<CandidateRow> findCandidatesForUids(
            long snapshotId,
            NormalizedName queryName,
            String entityTypeFilter,
            List<String> allowedUids) {
        if (allowedUids == null || allowedUids.isEmpty()) {
            return List.of();
        }
        return queryCandidates(snapshotId, queryName, entityTypeFilter, allowedUids);
    }

    /**
     * Shared candidate-query helper configuring transaction-local {@code pg_trgm.similarity_threshold}
     * so GIN trigram indexes engage without leaking settings across pooled JDBC connections.
     */
    private List<CandidateRow> queryCandidates(
            long snapshotId,
            NormalizedName queryName,
            String entityTypeFilter,
            List<String> allowedUids) {

        if (queryName.normalizedName().isBlank()) {
            return List.of();
        }

        // Configure transaction-local pg_trgm similarity threshold so the % operator uses GIN indexes
        String thresholdStr = String.valueOf(properties.trigramSimilarityThreshold());
        jdbcTemplate.queryForObject(
                "SELECT set_config('pg_trgm.similarity_threshold', ?, true)",
                String.class,
                thresholdStr);

        boolean hasTypeFilter = entityTypeFilter != null && !entityTypeFilter.isBlank();
        boolean hasUidFilter = allowedUids != null && !allowedUids.isEmpty();

        StringBuilder sql = new StringBuilder("""
                SELECT
                    n.entry_id,
                    e.uid,
                    e.entry_type,
                    e.programs,
                    e.dob_years,
                    e.nationalities,
                    e.countries,
                    n.name_type,
                    n.alias_strength,
                    n.raw_name,
                    n.normalized_name,
                    n.sorted_tokens,
                    n.phonetic_key,
                    n.beider_morse_key
                FROM sanctions_names n
                INNER JOIN sanctions_entries e ON e.id = n.entry_id
                WHERE n.snapshot_id = ?
                  AND (
                        n.normalized_name = ?
                     OR n.sorted_tokens = ?
                     OR n.normalized_name % ?
                     OR n.sorted_tokens % ?
                     OR (n.phonetic_key = ? AND ? <> '')
                     OR (n.beider_morse_key = ? AND ? <> '')
                  )
                """);

        if (hasTypeFilter) {
            sql.append(" AND e.entry_type = ?");
        }
        if (hasUidFilter) {
            sql.append(" AND e.uid = ANY(?)");
        }

        sql.append("""
                 ORDER BY GREATEST(
                    similarity(n.normalized_name, ?),
                    similarity(n.sorted_tokens, ?)
                 ) DESC
                 LIMIT ?
                """);

        String finalSql = sql.toString();
        int limit = Math.max(10, properties.maxCandidatesPerQuery());

        List<CandidateRow> rows = jdbcTemplate.execute((Connection con) -> {
            PreparedStatement ps = con.prepareStatement(finalSql);
            int idx = 1;
            ps.setLong(idx++, snapshotId);
            ps.setString(idx++, queryName.normalizedName());
            ps.setString(idx++, queryName.sortedTokens());
            ps.setString(idx++, queryName.normalizedName());
            ps.setString(idx++, queryName.sortedTokens());
            ps.setString(idx++, queryName.phoneticKey());
            ps.setString(idx++, queryName.phoneticKey());
            ps.setString(idx++, queryName.beiderMorseKey());
            ps.setString(idx++, queryName.beiderMorseKey());
            if (hasTypeFilter) {
                ps.setString(idx++, entityTypeFilter.trim().toUpperCase(Locale.ROOT));
            }
            if (hasUidFilter) {
                ps.setArray(idx++, con.createArrayOf("text", allowedUids.toArray(String[]::new)));
            }
            ps.setString(idx++, queryName.normalizedName());
            ps.setString(idx++, queryName.sortedTokens());
            ps.setInt(idx, limit);
            return ps;
        }, (PreparedStatement ps) -> {
            List<CandidateRow> list = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                int rowNum = 0;
                while (rs.next()) {
                    list.add(CANDIDATE_MAPPER.mapRow(rs, rowNum++));
                }
            }
            return list;
        });

        List<CandidateRow> safeRows = rows != null ? rows : List.of();
        log.debug("Retrieved {} fuzzy/phonetic candidate rows from snapshotId={} (uidFilter={})",
                safeRows.size(), snapshotId, hasUidFilter);
        return safeRows;
    }

    /**
     * Converts a PostgreSQL {@code TEXT[]} JDBC array into an immutable Java string list.
     */
    private static List<String> readStringArray(Array sqlArray) throws SQLException {
        if (sqlArray == null) {
            return List.of();
        }
        try {
            Object raw = sqlArray.getArray();
            if (raw instanceof String[] strings) {
                return List.of(strings);
            }
            if (raw instanceof Object[] objects) {
                return Arrays.stream(objects).map(String::valueOf).toList();
            }
            return List.of();
        } finally {
            sqlArray.free();
        }
    }

    /**
     * Converts a PostgreSQL {@code INTEGER[]} JDBC array into an immutable Java integer list.
     */
    private static List<Integer> readIntegerArray(Array sqlArray) throws SQLException {
        if (sqlArray == null) {
            return List.of();
        }
        try {
            Object raw = sqlArray.getArray();
            if (raw instanceof Integer[] integers) {
                return List.of(integers);
            }
            if (raw instanceof Object[] objects) {
                return Arrays.stream(objects).map(o -> ((Number) o).intValue()).toList();
            }
            return List.of();
        } finally {
            sqlArray.free();
        }
    }
}
