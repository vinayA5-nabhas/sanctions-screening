package com.fintech.sanctions.api;

import com.fintech.sanctions.ingestion.IngestionRunResponse;
import com.fintech.sanctions.ingestion.IngestionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Administrative REST controller for triggering OFAC feed ingestion jobs.
 * Returns HTTP 200 when a snapshot is validated and activated, or HTTP 422 when
 * integrity/validation checks reject the feed (leaving the previous snapshot active).
 */
@RestController
@RequestMapping("/api/v1/ingestion")
@Tag(name = "Ingestion", description = "Trigger and inspect OFAC sanctions list ingestion runs")
public class IngestionController {

    private static final Logger log = LoggerFactory.getLogger(IngestionController.class);

    private final IngestionService ingestionService;

    public IngestionController(IngestionService ingestionService) {
        this.ingestionService = ingestionService;
    }

    @PostMapping("/run")
    @Operation(summary = "Run OFAC SDN ingestion job")
    public ResponseEntity<IngestionRunResponse> runIngestion(
            @RequestBody(required = false) IngestionRunRequest request) {

        String sourceUrl = request != null ? request.sourceUrl() : null;
        String expectedSha256 = request != null ? request.expectedSha256() : null;

        log.info("Received manual ingestion trigger (customUrl={})", sourceUrl != null && !sourceUrl.isBlank());
        IngestionRunResponse response = ingestionService.runIngestion(sourceUrl, expectedSha256);

        // Return 422 Unprocessable Content if validation/integrity failed so callers detect rejections cleanly
        if (!"COMPLETED".equals(response.batchStatus())) {
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(response);
        }
        return ResponseEntity.ok(response);
    }
}
