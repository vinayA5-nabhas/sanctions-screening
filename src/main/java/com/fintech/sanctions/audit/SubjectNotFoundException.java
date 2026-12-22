package com.fintech.sanctions.audit;

/**
 * Thrown when an erasure request targets a pseudonymous {@code subjectRef} that does not exist
 * (or was already erased from {@code screening_subjects}).
 */
public class SubjectNotFoundException extends RuntimeException {

    public SubjectNotFoundException(String message) {
        super(message);
    }
}
