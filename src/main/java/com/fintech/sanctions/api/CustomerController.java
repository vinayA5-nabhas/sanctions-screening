package com.fintech.sanctions.api;

import com.fintech.sanctions.monitoring.MonitoredCustomer;
import com.fintech.sanctions.monitoring.MonitoringService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * REST controller for enrolling, listing, and deactivating synthetic customers
 * in ongoing diff-based sanctions monitoring.
 */
@RestController
@RequestMapping("/api/v1/customers")
@Tag(name = "Customers", description = "Manage synthetic customers enrolled in ongoing sanctions monitoring")
public class CustomerController {

    private final MonitoringService monitoringService;

    public CustomerController(MonitoringService monitoringService) {
        this.monitoringService = monitoringService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Enroll or update a synthetic customer for ongoing monitoring")
    public MonitoredCustomer registerCustomer(@Valid @RequestBody RegisterCustomerRequest request) {
        return monitoringService.registerCustomer(
                request.externalCustomerId(),
                request.fullName(),
                request.dobYear(),
                request.nationality(),
                request.country(),
                request.entityType()
        );
    }

    @GetMapping
    @Operation(summary = "List active monitored customers")
    public List<MonitoredCustomer> listActiveCustomers(@RequestParam(defaultValue = "50") int limit) {
        return monitoringService.listActiveCustomers(limit);
    }

    @DeleteMapping("/{customerId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Deactivate a monitored customer")
    public void deactivateCustomer(@PathVariable long customerId) {
        monitoringService.deactivateCustomer(customerId);
    }
}
