package com.fintech.sanctions.api;

import com.fintech.sanctions.matching.ScreeningQuery;
import com.fintech.sanctions.matching.ScreeningResult;
import com.fintech.sanctions.matching.ScreeningService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST controller exposing the primary real-time sanctions screening endpoint ({@code POST /api/v1/screen}).
 * Delegates validated requests to {@link ScreeningService} and returns explainable decisions.
 */
@RestController
@RequestMapping("/api/v1/screen")
@Tag(name = "Screening", description = "Screen names and secondary identifiers against the active sanctions list")
public class ScreeningController {

    private final ScreeningService screeningService;

    public ScreeningController(ScreeningService screeningService) {
        this.screeningService = screeningService;
    }

    @PostMapping
    @Operation(summary = "Screen a subject name against the currently active OFAC snapshot")
    public ScreeningResult screen(@Valid @RequestBody ScreeningRequest request) {
        ScreeningQuery query = new ScreeningQuery(
                request.name(),
                request.dobYear(),
                request.nationality(),
                request.country(),
                request.entityType()
        );
        return screeningService.screen(query);
    }
}
