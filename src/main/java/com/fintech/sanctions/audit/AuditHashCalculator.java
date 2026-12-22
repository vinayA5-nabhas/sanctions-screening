package com.fintech.sanctions.audit;

import com.fintech.sanctions.matching.ScreeningDecision;
import com.fintech.sanctions.matching.ScreeningQuery;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Deterministic SHA-256 calculator for screening request fingerprints and hash-chained
 * {@code audit_ledger} entries. Canonicalizes scores, timestamps, and reason codes so
 * recomputed verification hashes match PostgreSQL-persisted rows identically.
 */
@Component
public class AuditHashCalculator {

    public static final String GENESIS_HASH = "0".repeat(64);

    /**
     * Computes a deterministic SHA-256 fingerprint over the normalized fields of a screening request.
     * Allows correlating identical requests in the audit ledger without storing raw personal data.
     */
    public String fingerprintRequest(ScreeningQuery query) {
        String canonical = "name=" + normalizeField(query.rawName())
                + "|dobYear=" + (query.dobYear() != null ? query.dobYear() : "")
                + "|nationality=" + normalizeField(query.nationality())
                + "|country=" + normalizeField(query.country())
                + "|entityType=" + normalizeField(query.entityType());
        return sha256Hex(canonical);
    }

    /**
     * Computes the SHA-256 hash for a single {@code audit_ledger} row, chaining it to {@code prevHash}.
     * Uses fixed-scale decimal formatting and epoch milliseconds to avoid JSONB/timestamp formatting drift.
     */
    public String computeEntryHash(
            long seqNo,
            String prevHash,
            UUID subjectRef,
            String requestFingerprint,
            long snapshotId,
            String matcherConfigVersion,
            ScreeningDecision decision,
            BigDecimal topScore,
            String matchedUid,
            List<String> reasonCodes,
            Instant createdAt) {

        String formattedScore = topScore.setScale(4, RoundingMode.HALF_UP).toPlainString();
        String joinedReasons = reasonCodes == null ? "" : String.join(",", reasonCodes);
        long epochMillis = createdAt.toEpochMilli();

        String payload = "seq=" + seqNo
                + "|prev=" + prevHash.trim()
                + "|subject=" + subjectRef
                + "|fp=" + requestFingerprint.trim()
                + "|snap=" + snapshotId
                + "|cfg=" + matcherConfigVersion
                + "|dec=" + decision.name()
                + "|score=" + formattedScore
                + "|uid=" + (matchedUid != null ? matchedUid : "")
                + "|reasons=" + joinedReasons
                + "|ts=" + epochMillis;

        return sha256Hex(payload);
    }

    private String normalizeField(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
