package com.fintech.sanctions.monitoring;

/**
 * Thrown when an operation references a monitored customer ID that does not exist.
 */
public class CustomerNotFoundException extends RuntimeException {

    public CustomerNotFoundException(String message) {
        super(message);
    }
}
