package com.fintech.sanctions.ingestion;

/**
 * Thrown when an OFAC feed fails integrity or safety checks before activation
 * (e.g., SHA-256 hash mismatch, malformed XML, declared/parsed count mismatch, or sharp record-count drop).
 */
public class IngestionValidationException extends RuntimeException {

    public IngestionValidationException(String message) {
        super(message);
    }

    public IngestionValidationException(String message, Throwable cause) {
        super(message, cause);
    }
}
