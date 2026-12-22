package com.fintech.sanctions.api;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Validated request body for enrolling or updating a synthetic customer in ongoing sanctions monitoring.
 */
public record RegisterCustomerRequest(
        @NotBlank(message = "externalCustomerId is required")
        @Size(max = 64, message = "externalCustomerId must not exceed 64 characters")
        String externalCustomerId,

        @NotBlank(message = "fullName is required")
        @Size(max = 200, message = "fullName must not exceed 200 characters")
        String fullName,

        @Min(value = 1850, message = "dobYear must be >= 1850")
        @Max(value = 2100, message = "dobYear must be <= 2100")
        Integer dobYear,

        @Size(max = 100, message = "nationality must not exceed 100 characters")
        String nationality,

        @Size(max = 100, message = "country must not exceed 100 characters")
        String country,

        @Pattern(
                regexp = "^(?i)(INDIVIDUAL|ENTITY|VESSEL|AIRCRAFT)$",
                message = "entityType must be one of INDIVIDUAL, ENTITY, VESSEL, AIRCRAFT"
        )
        String entityType
) {
}
