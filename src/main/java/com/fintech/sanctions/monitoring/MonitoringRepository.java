package com.fintech.sanctions.monitoring;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * JDBC repository managing {@code monitored_customers} and {@code rescreening_alerts},
 * plus querying {@code ADDED}/{@code CHANGED} entries from {@code snapshot_diffs} to drive
 * ongoing sanctions monitoring.
 */
@Repository
public class MonitoringRepository {

    private static final Logger log = LoggerFactory.getLogger(MonitoringRepository.class);
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private static final RowMapper<MonitoredCustomer> CUSTOMER_MAPPER = (rs, rowNum) -> new MonitoredCustomer(
            rs.getLong("id"),
            rs.getString("external_customer_id"),
            rs.getString("full_name"),
            (Integer) rs.getObject("dob_year"),
            rs.getString("nationality"),
            rs.getString("country"),
            rs.getString("entity_type"),
            rs.getBoolean("active"),
            toInstant(rs.getTimestamp("created_at")),
            toInstant(rs.getTimestamp("updated_at"))
    );

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final RowMapper<RescreeningAlert> alertRowMapper;

    public MonitoringRepository(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.alertRowMapper = (rs, rowNum) -> new RescreeningAlert(
                rs.getLong("id"),
                rs.getLong("snapshot_id"),
                rs.getLong("customer_id"),
                rs.getString("external_customer_id"),
                rs.getString("matched_uid"),
                rs.getString("diff_change_type"),
                rs.getBigDecimal("score").setScale(4, RoundingMode.HALF_UP),
                parseReasonCodes(rs.getString("reason_codes")),
                rs.getLong("audit_seq_no"),
                AlertStatus.valueOf(rs.getString("status")),
                rs.getString("reviewer_note"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("reviewed_at"))
        );
    }

    /**
     * Registers a new monitored customer or updates an existing customer matching {@code externalCustomerId},
     * re-activating the record if it had previously been deactivated.
     */
    public MonitoredCustomer upsertCustomer(
            String externalCustomerId,
            String fullName,
            Integer dobYear,
            String nationality,
            String country,
            String entityType) {

        String normalizedType = (entityType != null && !entityType.isBlank())
                ? entityType.trim().toUpperCase(Locale.ROOT)
                : null;

        MonitoredCustomer customer = jdbcTemplate.queryForObject("""
                INSERT INTO monitored_customers (
                    external_customer_id, full_name, dob_year, nationality, country, entity_type, active
                )
                VALUES (?, ?, ?, ?, ?, ?, TRUE)
                ON CONFLICT (external_customer_id) DO UPDATE SET
                    full_name = EXCLUDED.full_name,
                    dob_year = EXCLUDED.dob_year,
                    nationality = EXCLUDED.nationality,
                    country = EXCLUDED.country,
                    entity_type = EXCLUDED.entity_type,
                    active = TRUE,
                    updated_at = NOW()
                RETURNING id, external_customer_id, full_name, dob_year, nationality, country,
                          entity_type, active, created_at, updated_at
                """,
                CUSTOMER_MAPPER,
                externalCustomerId.trim(),
                fullName.trim(),
                dobYear,
                trimToNull(nationality),
                trimToNull(country),
                normalizedType);

        if (customer == null) {
            throw new IllegalStateException("Failed to upsert monitored customer");
        }
        // Log non-PII identifier only
        log.info("Registered monitored customer id={} externalCustomerId={}", customer.id(), customer.externalCustomerId());
        return customer;
    }

    /**
     * Returns all active monitored customers ordered by ID.
     */
    public List<MonitoredCustomer> findActiveCustomers(int limit) {
        return jdbcTemplate.query("""
                SELECT id, external_customer_id, full_name, dob_year, nationality, country,
                       entity_type, active, created_at, updated_at
                FROM monitored_customers
                WHERE active = TRUE
                ORDER BY id ASC
                LIMIT ?
                """,
                CUSTOMER_MAPPER,
                limit);
    }

    /**
     * Streams a keyset-paginated slice of active customers strictly after {@code afterId}
     * so large customer portfolios can be re-screened in constant memory.
     */
    public List<MonitoredCustomer> findActiveCustomersAfterId(long afterId, int batchSize) {
        return jdbcTemplate.query("""
                SELECT id, external_customer_id, full_name, dob_year, nationality, country,
                       entity_type, active, created_at, updated_at
                FROM monitored_customers
                WHERE active = TRUE AND id > ?
                ORDER BY id ASC
                LIMIT ?
                """,
                CUSTOMER_MAPPER,
                afterId,
                batchSize);
    }

    /**
     * Soft-deactivates a monitored customer so they are excluded from future re-screening runs.
     */
    public boolean deactivateCustomer(long customerId) {
        int updated = jdbcTemplate.update(
                "UPDATE monitored_customers SET active = FALSE, updated_at = NOW() WHERE id = ? AND active = TRUE",
                customerId);
        return updated > 0;
    }

    /**
     * Loads a map of {@code uid -> changeType} for all {@code ADDED} and {@code CHANGED} entries
     * recorded in {@code snapshot_diffs} for {@code snapshotId}. {@code REMOVED} entries are
     * intentionally skipped because they no longer appear on the active sanctions list.
     */
    public Map<String, String> findActionableDiffUids(long snapshotId) {
        Map<String, String> result = new LinkedHashMap<>();
        jdbcTemplate.query("""
                SELECT uid, change_type
                FROM snapshot_diffs
                WHERE to_snapshot_id = ?
                  AND change_type IN ('ADDED', 'CHANGED')
                ORDER BY uid ASC
                """,
                rs -> {
                    result.put(rs.getString("uid"), rs.getString("change_type"));
                },
                snapshotId);
        return result;
    }

    /**
     * Idempotently inserts an {@code OPEN} re-screening alert using {@code ON CONFLICT DO NOTHING}
     * so manual re-runs against the same snapshot never create duplicate alerts.
     *
     * @return {@code true} if a new alert row was inserted, {@code false} if it already existed
     */
    public boolean insertAlertIfAbsent(
            long snapshotId,
            long customerId,
            String matchedUid,
            String diffChangeType,
            double score,
            List<String> reasonCodes,
            long auditSeqNo) {

        BigDecimal scaledScore = BigDecimal.valueOf(score).setScale(4, RoundingMode.HALF_UP);
        String reasonsJson = jsonMapper.writeValueAsString(reasonCodes);

        int inserted = jdbcTemplate.update("""
                INSERT INTO rescreening_alerts (
                    snapshot_id, customer_id, matched_uid, diff_change_type,
                    score, reason_codes, audit_seq_no, status
                )
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, 'OPEN')
                ON CONFLICT (snapshot_id, customer_id, matched_uid) DO NOTHING
                """,
                snapshotId,
                customerId,
                matchedUid,
                diffChangeType,
                scaledScore,
                reasonsJson,
                auditSeqNo);

        return inserted > 0;
    }

    /**
     * Queries ongoing-monitoring alerts with optional {@code status} and {@code snapshotId} filters.
     */
    public List<RescreeningAlert> findAlerts(AlertStatus status, Long snapshotId, int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT a.id, a.snapshot_id, a.customer_id, c.external_customer_id,
                       a.matched_uid, a.diff_change_type, a.score, a.reason_codes,
                       a.audit_seq_no, a.status, a.reviewer_note, a.created_at, a.reviewed_at
                FROM rescreening_alerts a
                INNER JOIN monitored_customers c ON c.id = a.customer_id
                WHERE 1 = 1
                """);

        List<Object> params = new ArrayList<>();
        if (status != null) {
            sql.append(" AND a.status = ?");
            params.add(status.name());
        }
        if (snapshotId != null) {
            sql.append(" AND a.snapshot_id = ?");
            params.add(snapshotId);
        }

        sql.append(" ORDER BY a.created_at DESC, a.id DESC LIMIT ?");
        params.add(limit);

        return jdbcTemplate.query(sql.toString(), alertRowMapper, params.toArray());
    }

    /**
     * Updates an alert's human review resolution status and note, returning the updated record.
     */
    public Optional<RescreeningAlert> resolveAlert(long alertId, AlertStatus resolution, String reviewerNote) {
        int updated = jdbcTemplate.update("""
                UPDATE rescreening_alerts
                SET status = ?, reviewer_note = ?, reviewed_at = NOW()
                WHERE id = ?
                """,
                resolution.name(),
                trimToNull(reviewerNote),
                alertId);

        if (updated == 0) {
            return Optional.empty();
        }

        List<RescreeningAlert> rows = jdbcTemplate.query("""
                SELECT a.id, a.snapshot_id, a.customer_id, c.external_customer_id,
                       a.matched_uid, a.diff_change_type, a.score, a.reason_codes,
                       a.audit_seq_no, a.status, a.reviewer_note, a.created_at, a.reviewed_at
                FROM rescreening_alerts a
                INNER JOIN monitored_customers c ON c.id = a.customer_id
                WHERE a.id = ?
                """,
                alertRowMapper,
                alertId);
        return rows.stream().findFirst();
    }

    /**
     * Counts ongoing-monitoring alerts currently in the specified {@link AlertStatus}.
     */
    public long countAlertsByStatus(AlertStatus status) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rescreening_alerts WHERE status = ?",
                Long.class,
                status.name());
        return count != null ? count : 0L;
    }

    private List<String> parseReasonCodes(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return jsonMapper.readValue(json, STRING_LIST_TYPE);
    }

    private static String trimToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static Instant toInstant(Timestamp ts) {
        return ts != null ? ts.toInstant() : null;
    }
}
