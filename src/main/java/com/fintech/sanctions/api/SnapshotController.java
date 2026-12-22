package com.fintech.sanctions.api;

import com.fintech.sanctions.snapshots.SnapshotDiffRecord;
import com.fintech.sanctions.snapshots.SnapshotNotFoundException;
import com.fintech.sanctions.snapshots.SnapshotRecord;
import com.fintech.sanctions.snapshots.SnapshotRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * REST controller exposing read-only visibility into active and historical OFAC snapshots
 * as well as snapshot-to-snapshot entry diffs.
 */
@RestController
@RequestMapping("/api/v1/snapshots")
@Tag(name = "Snapshots", description = "Inspect active and historical sanctions list snapshots")
public class SnapshotController {

    private static final Logger log = LoggerFactory.getLogger(SnapshotController.class);

    private final SnapshotRepository snapshotRepository;

    public SnapshotController(SnapshotRepository snapshotRepository) {
        this.snapshotRepository = snapshotRepository;
    }

    @GetMapping("/active")
    @Operation(summary = "Get the currently active sanctions snapshot")
    public SnapshotRecord getActiveSnapshot() {
        return snapshotRepository.findActiveSnapshot()
                .orElseThrow(() -> new SnapshotNotFoundException("No active sanctions snapshot has been ingested yet"));
    }

    @GetMapping
    @Operation(summary = "List recent sanctions snapshots")
    public List<SnapshotRecord> listRecentSnapshots(@RequestParam(defaultValue = "20") int limit) {
        int safeLimit = Math.clamp(limit, 1, 100);
        log.debug("Listing up to {} recent snapshots", safeLimit);
        return snapshotRepository.findRecentSnapshots(safeLimit);
    }

    @GetMapping("/{snapshotId}/diffs")
    @Operation(summary = "List entry-level ADDED/REMOVED/CHANGED diffs for a snapshot")
    public List<SnapshotDiffRecord> getSnapshotDiffs(@PathVariable long snapshotId) {
        // Verify snapshot exists before querying its diffs so missing IDs return 404
        snapshotRepository.findById(snapshotId)
                .orElseThrow(() -> new SnapshotNotFoundException("Snapshot not found: " + snapshotId));
        return snapshotRepository.findDiffsForSnapshot(snapshotId);
    }
}
