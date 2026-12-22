package com.fintech.sanctions.api;

import com.fintech.sanctions.monitoring.AlertStatus;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Validated request body used by a human compliance reviewer to resolve an ongoing-monitoring alert.
 */
public record ReviewAlertRequest(
        @NotNull(message = "status is required")
        AlertStatus status,

        @Size(max = 500, message = "reviewerNote must not exceed 500 characters")
        String reviewerNote
) {
}
