package com.fintech.sanctions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Main entry point for the OFAC Sanctions Screening Service.
 * Bootstraps Spring Boot auto-configuration (including JDBC-backed Spring Batch 6),
 * scans strongly-typed configuration properties, and enables scheduled ingestion jobs.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class SanctionsScreeningApplication {

    private static final Logger log = LoggerFactory.getLogger(SanctionsScreeningApplication.class);

    public static void main(String[] args) {
        // Emit an early startup marker before Spring initializes beans and Flyway migrations
        log.info("Starting Sanctions Screening Service");
        SpringApplication.run(SanctionsScreeningApplication.class, args);
    }
}
