package com.fintech.sanctions.audit;

import java.time.Instant;

/**
 * Snapshot of the single-row {@code audit_chain_head} pointer tracking the latest committed
 * sequence number and SHA-256 hash in the audit ledger.
 */
public record AuditChainHead(
        long lastSeqNo,
        String lastHash,
        Instant updatedAt
) {
}
