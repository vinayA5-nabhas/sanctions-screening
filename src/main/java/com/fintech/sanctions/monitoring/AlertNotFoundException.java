package com.fintech.sanctions.monitoring;

/**
 * Thrown when a review operation references an ongoing-monitoring alert ID that does not exist.
 */
public class AlertNotFoundException extends RuntimeException {

    public AlertNotFoundException(String message) {
        super(message);
    }
}
