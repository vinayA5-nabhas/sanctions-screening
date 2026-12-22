package com.fintech.sanctions.audit;

/**
 * Outcome of recomputing and validating the entire hash chain in {@code audit_ledger}.
 *
 * @param valid          {@code true} if every sequence number, hash link, recomputed hash, and head pointer matches
 * @param checkedEntries total number of ledger rows verified
 * @param headSeqNo      latest sequence number recorded in {@code audit_chain_head}
 * @param headHash       latest SHA-256 hash recorded in {@code audit_chain_head}
 * @param brokenAtSeqNo  first sequence number where integrity failed, or {@code null} when valid
 * @param message        human-readable summary of the verification outcome
 */
public record AuditChainVerificationResult(
        boolean valid,
        long checkedEntries,
        long headSeqNo,
        String headHash,
        Long brokenAtSeqNo,
        String message
) {
}
