package com.fintech.sanctions.api;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Validated HTTP request payload for screening a customer, counterparty, or organization
 * against the active OFAC sanctions snapshot.
 */
public record ScreeningRequest(
        @NotBlank(message = "name is required")
        @Size(max = 200, message = "name must not exceed 200 characters")
        String name,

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
