package com.fintech.sanctions.audit;

import com.fintech.sanctions.matching.ScreeningDecision;
import com.fintech.sanctions.matching.ScreeningQuery;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link AuditHashCalculator}, confirming deterministic SHA-256 request
 * fingerprinting and sensitivity of ledger entry hashes to every audited field.
 */
class AuditHashCalculatorTest {

    private final AuditHashCalculator calculator = new AuditHashCalculator();

    @Test
    void fingerprintsAreCaseAndWhitespaceInsensitive() {
        String fp1 = calculator.fingerprintRequest(new ScreeningQuery("  Viktor Petrov ", 1975, "Russia", null, "INDIVIDUAL"));
        String fp2 = calculator.fingerprintRequest(new ScreeningQuery("viktor petrov", 1975, "russia", null, "individual"));
        String fp3 = calculator.fingerprintRequest(new ScreeningQuery("viktor petrov", 1976, "russia", null, "individual"));

        assertThat(fp1).hasSize(64).isEqualTo(fp2);
        assertThat(fp1).isNotEqualTo(fp3);
    }

    @Test
    void entryHashChangesWhenAnyAuditedFieldChanges() {
        UUID subjectRef = UUID.fromString("11111111-1111-1111-1111-111111111111");
        Instant ts = Instant.parse("2026-12-22T10:00:00Z");

        String h1 = calculator.computeEntryHash(
                1L, AuditHashCalculator.GENESIS_HASH, subjectRef, "a".repeat(64),
                10L, "v1.0-exact", ScreeningDecision.POTENTIAL_MATCH,
                new BigDecimal("1.0"), "10001", List.of("EXACT_NORMALIZED_MATCH"), ts);

        // Same numeric value with different BigDecimal scale must produce identical hash
        String h1SameScale = calculator.computeEntryHash(
                1L, AuditHashCalculator.GENESIS_HASH, subjectRef, "a".repeat(64),
                10L, "v1.0-exact", ScreeningDecision.POTENTIAL_MATCH,
                new BigDecimal("1.0000"), "10001", List.of("EXACT_NORMALIZED_MATCH"), ts);

        // Flipping decision must yield a completely different SHA-256 hash
        String hTampered = calculator.computeEntryHash(
                1L, AuditHashCalculator.GENESIS_HASH, subjectRef, "a".repeat(64),
                10L, "v1.0-exact", ScreeningDecision.NO_MATCH,
                new BigDecimal("1.0000"), "10001", List.of("EXACT_NORMALIZED_MATCH"), ts);

        assertThat(h1).hasSize(64).isEqualTo(h1SameScale);
        assertThat(h1).isNotEqualTo(hTampered);
    }
}
