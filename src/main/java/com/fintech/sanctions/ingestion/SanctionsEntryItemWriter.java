package com.fintech.sanctions.ingestion;

import com.fintech.sanctions.snapshots.SnapshotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.ItemWriter;

/**
 * Step-scoped {@link ItemWriter} that persists each chunk of parsed OFAC entries and their
 * normalized names into the current {@code STAGING} snapshot in PostgreSQL.
 */
public class SanctionsEntryItemWriter implements ItemWriter<ParsedSdnEntry> {

    private static final Logger log = LoggerFactory.getLogger(SanctionsEntryItemWriter.class);

    private final SnapshotRepository snapshotRepository;
    private final long snapshotId;

    public SanctionsEntryItemWriter(SnapshotRepository snapshotRepository, long snapshotId) {
        this.snapshotRepository = snapshotRepository;
        this.snapshotId = snapshotId;
    }

    @Override
    public void write(Chunk<? extends ParsedSdnEntry> chunk) {
        if (chunk.isEmpty()) {
            return;
        }
        snapshotRepository.upsertEntriesAndNames(snapshotId, chunk.getItems());
        log.debug("Staged chunk of {} entries for snapshotId={}", chunk.size(), snapshotId);
    }
}
