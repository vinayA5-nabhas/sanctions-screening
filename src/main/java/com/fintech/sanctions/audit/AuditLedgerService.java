package com.fintech.sanctions.audit;

import com.fintech.sanctions.matching.ReasonCode;
import com.fintech.sanctions.matching.ScreeningDecision;
import com.fintech.sanctions.matching.ScreeningQuery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/**
 * Application service for recording tamper-evident screening audit events,
 * recomputing and verifying the full SHA-256 hash chain, and processing pseudonymous PII erasure.
 */
@Service
public class AuditLedgerService {

    private static final Logger log = LoggerFactory.getLogger(AuditLedgerService.class);
    private static final int VERIFY_BATCH_SIZE = 500;

    private final AuditLedgerRepository repository;
    private final AuditHashCalculator hashCalculator;

    public AuditLedgerService(AuditLedgerRepository repository, AuditHashCalculator hashCalculator) {
        this.repository = repository;
        this.hashCalculator = hashCalculator;
    }

    /**
     * Records a completed screening decision into the hash-chained audit ledger.
     */
    public AuditReceipt recordDecision(
            ScreeningQuery query,
            long snapshotId,
            String matcherConfigVersion,
            ScreeningDecision decision,
            double topScore,
            String matchedUid,
            List<ReasonCode> reasonCodes) {

        List<String> codeNames = reasonCodes.stream().map(Enum::name).toList();
        return repository.appendEntry(
                query,
                snapshotId,
                matcherConfigVersion,
                decision,
                topScore,
                matchedUid,
                codeNames
        );
    }

    /**
     * Verifies the entire {@code audit_ledger} hash chain from sequence 1 up to {@code audit_chain_head}.
     * Detects gaps in sequence numbers, broken {@code prev_hash} links, tampered row contents,
     * and mismatches between the last row and {@code audit_chain_head}.
     */
    public AuditChainVerificationResult verifyChain() {
        AuditChainHead head = repository.getChainHead();
        long expectedSeqNo = 1L;
        String expectedPrevHash = AuditHashCalculator.GENESIS_HASH;
        long checked = 0L;
        long cursorSeqNo = 0L;

        while (true) {
            List<AuditLedgerEntry> batch = repository.findBatchAfterSeqNo(cursorSeqNo, VERIFY_BATCH_SIZE);
            if (batch.isEmpty()) {
                break;
            }

            for (AuditLedgerEntry entry : batch) {
                // Check 1: Sequence numbers must be strictly contiguous starting from 1
                if (entry.seqNo() != expectedSeqNo) {
                    String msg = "Sequence gap detected: expected seqNo=" + expectedSeqNo
                            + " but found seqNo=" + entry.seqNo();
                    log.error("Audit chain verification FAILED: {}", msg);
                    return new AuditChainVerificationResult(
                            false, checked, head.lastSeqNo(), head.lastHash(), expectedSeqNo, msg);
                }

                // Check 2: prev_hash must equal the prior row's entry_hash (or genesis hash for seq 1)
                if (!expectedPrevHash.equals(entry.prevHash())) {
                    String msg = "Broken prev_hash link at seqNo=" + entry.seqNo();
                    log.error("Audit chain verification FAILED: {}", msg);
                    return new AuditChainVerificationResult(
                            false, checked, head.lastSeqNo(), head.lastHash(), entry.seqNo(), msg);
                }

                // Check 3: Recomputed SHA-256 hash must match stored entry_hash
                String recomputedHash = hashCalculator.computeEntryHash(
                        entry.seqNo(),
                        entry.prevHash(),
                        entry.subjectRef(),
                        entry.requestFingerprint(),
                        entry.snapshotId(),
                        entry.matcherConfigVersion(),
                        entry.decision(),
                        entry.topScore(),
                        entry.matchedUid(),
                        entry.reasonCodes(),
                        entry.createdAt()
                );

                if (!recomputedHash.equals(entry.entryHash())) {
                    String msg = "Entry hash mismatch (possible row tampering) at seqNo=" + entry.seqNo();
                    log.error("Audit chain verification FAILED: {}", msg);
                    return new AuditChainVerificationResult(
                            false, checked, head.lastSeqNo(), head.lastHash(), entry.seqNo(), msg);
                }

                expectedPrevHash = entry.entryHash();
                expectedSeqNo++;
                checked++;
                cursorSeqNo = entry.seqNo();
            }
        }

        // Check 4: Final verified row must agree with audit_chain_head
        if (checked != head.lastSeqNo() || !expectedPrevHash.equals(head.lastHash())) {
            String msg = "Chain head mismatch: verifiedCount=" + checked
                    + ", headSeqNo=" + head.lastSeqNo();
            log.error("Audit chain verification FAILED: {}", msg);
            return new AuditChainVerificationResult(
                    false, checked, head.lastSeqNo(), head.lastHash(), head.lastSeqNo(), msg);
        }

        log.info("Audit chain verification PASSED: checkedEntries={}, headSeqNo={}", checked, head.lastSeqNo());
        return new AuditChainVerificationResult(
                true,
                checked,
                head.lastSeqNo(),
                head.lastHash(),
                null,
                "Audit chain integrity verified"
        );
    }

    /**
     * Lists the most recent immutable audit ledger rows (no raw PII included).
     */
    public List<AuditLedgerEntry> listRecentEntries(int limit) {
        return repository.findRecentEntries(Math.clamp(limit, 1, 200));
    }

    /**
     * Erases personal data for a pseudonymous {@code subjectRef} from {@code screening_subjects}
     * without mutating {@code audit_ledger}.
     */
    public void eraseSubjectPii(UUID subjectRef) {
        boolean erased = repository.eraseSubject(subjectRef);
        if (!erased) {
            throw new SubjectNotFoundException("No subject PII record found for subjectRef=" + subjectRef);
        }
        log.info("Erased personal data for subjectRef={} (audit chain preserved)", subjectRef);
    }
}
