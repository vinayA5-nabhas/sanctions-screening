package com.fintech.sanctions.api;

import com.fintech.sanctions.audit.AuditChainVerificationResult;
import com.fintech.sanctions.audit.AuditLedgerEntry;
import com.fintech.sanctions.audit.AuditLedgerService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * REST controller for inspecting the immutable audit ledger, running full hash-chain
 * integrity verification, and fulfilling pseudonymous subject PII erasure requests.
 */
@RestController
@RequestMapping("/api/v1/audit")
@Tag(name = "Audit", description = "Verify hash-chained audit ledger integrity and manage subject PII erasure")
public class AuditController {

    private static final Logger log = LoggerFactory.getLogger(AuditController.class);

    private final AuditLedgerService auditLedgerService;

    public AuditController(AuditLedgerService auditLedgerService) {
        this.auditLedgerService = auditLedgerService;
    }

    @GetMapping("/verify")
    @Operation(summary = "Recompute and verify the entire audit ledger SHA-256 hash chain")
    public ResponseEntity<AuditChainVerificationResult> verifyChain() {
        AuditChainVerificationResult result = auditLedgerService.verifyChain();
        if (!result.valid()) {
            // Return 409 Conflict when tampering or chain corruption is detected
            return ResponseEntity.status(HttpStatus.CONFLICT).body(result);
        }
        return ResponseEntity.ok(result);
    }

    @GetMapping("/entries")
    @Operation(summary = "List recent immutable audit ledger entries (contains no raw PII)")
    public List<AuditLedgerEntry> listRecentEntries(@RequestParam(defaultValue = "20") int limit) {
        log.debug("Listing up to {} recent audit ledger entries", limit);
        return auditLedgerService.listRecentEntries(limit);
    }

    @DeleteMapping("/subjects/{subjectRef}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Erase personal subject data while preserving the hash-chained audit ledger")
    public void eraseSubjectPii(@PathVariable UUID subjectRef) {
        auditLedgerService.eraseSubjectPii(subjectRef);
    }
}
