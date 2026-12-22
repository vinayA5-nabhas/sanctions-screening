package com.fintech.sanctions.api;

import com.fintech.sanctions.monitoring.AlertStatus;
import com.fintech.sanctions.monitoring.MonitoringService;
import com.fintech.sanctions.monitoring.RescreeningAlert;
import com.fintech.sanctions.monitoring.RescreeningSummary;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * REST controller for triggering diff-scoped customer re-screening, listing ongoing-monitoring
 * alerts, and recording human-reviewer resolutions.
 */
@RestController
@RequestMapping("/api/v1/monitoring")
@Tag(name = "Monitoring", description = "Ongoing diff-based re-screening and compliance alert review")
public class MonitoringController {

    private final MonitoringService monitoringService;

    public MonitoringController(MonitoringService monitoringService) {
        this.monitoringService = monitoringService;
    }

    @PostMapping("/rescreen/{snapshotId}")
    @Operation(summary = "Re-screen active monitored customers against ADDED/CHANGED diff entries of a snapshot")
    public RescreeningSummary rescreenSnapshot(@PathVariable long snapshotId) {
        return monitoringService.rescreenForSnapshot(snapshotId);
    }

    @GetMapping("/alerts")
    @Operation(summary = "List ongoing-monitoring alerts with optional status and snapshot filters")
    public List<RescreeningAlert> listAlerts(
            @RequestParam(required = false) AlertStatus status,
            @RequestParam(required = false) Long snapshotId,
            @RequestParam(defaultValue = "50") int limit) {
        return monitoringService.listAlerts(status, snapshotId, limit);
    }

    @PatchMapping("/alerts/{alertId}")
    @Operation(summary = "Record a human compliance reviewer's resolution on an alert")
    public RescreeningAlert reviewAlert(
            @PathVariable long alertId,
            @Valid @RequestBody ReviewAlertRequest request) {
        return monitoringService.reviewAlert(alertId, request.status(), request.reviewerNote());
    }
}
