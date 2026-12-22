package com.fintech.sanctions.monitoring;

/**
 * Review lifecycle states for an ongoing-monitoring sanctions alert.
 * Newly triggered hits begin as {@link #OPEN} and are resolved by a human compliance reviewer.
 */
public enum AlertStatus {
    OPEN,
    CONFIRMED_HIT,
    FALSE_POSITIVE
}
