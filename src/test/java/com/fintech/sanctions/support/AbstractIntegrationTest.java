package com.fintech.sanctions.support;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Base class for full-context integration tests running against a real PostgreSQL 16 container.
 * Activates the "test" Spring profile, directs archived feed files to {@code target/test-archive},
 * shares one container across all test classes, and provides a safe state-reset helper.
 */
@SpringBootTest
@ActiveProfiles("test")
public abstract class AbstractIntegrationTest {

    // Automatically wires JDBC URL, username, and password into Spring's DataSource
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    static {
        // Start once per JVM test run; Testcontainers' Ryuk cleans it up when the JVM exits
        POSTGRES.start();
    }

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void registerTestProperties(DynamicPropertyRegistry registry) {
        // Isolate archived test XML copies under target/ and use a small chunk size to exercise multi-chunk commits
        registry.add("sanctions.ingestion.archive-dir", () -> "target/test-archive");
        registry.add("sanctions.ingestion.chunk-size", () -> "2");
    }

    /**
     * Resets monitoring alerts, monitored customers, audit ledger rows, subject PII rows,
     * the chain head genesis row, and snapshots between integration tests.
     * Uses TRUNCATE for {@code audit_ledger} because row-level UPDATE/DELETE is blocked by trigger.
     */
    protected void resetDatabaseState() {
        jdbcTemplate.execute("TRUNCATE TABLE rescreening_alerts, monitored_customers, audit_ledger, screening_subjects RESTART IDENTITY");
        jdbcTemplate.update("UPDATE audit_chain_head SET last_seq_no = 0, last_hash = repeat('0', 64), updated_at = NOW() WHERE id = 1");
        jdbcTemplate.update("DELETE FROM snapshots");
    }
}
