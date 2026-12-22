package com.fintech.sanctions.ingestion;

import com.fintech.sanctions.snapshots.SnapshotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemStreamException;
import org.springframework.batch.infrastructure.item.ItemStreamReader;

import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Step-scoped streaming {@link ItemStreamReader} for OFAC {@code SDN.XML} files.
 * Reads header metadata on {@link #open(ExecutionContext)}, persists it onto the staging snapshot,
 * streams entries one at a time via StAX, and tracks item position in the step ExecutionContext
 * so failed runs can resume cleanly without duplicating committed chunks.
 */
public class OfacSdnItemReader implements ItemStreamReader<ParsedSdnEntry> {

    private static final Logger log = LoggerFactory.getLogger(OfacSdnItemReader.class);
    private static final String STEP_READ_COUNT_KEY = "ofac.reader.readCount";

    private final OfacSdnStaxParser parser;
    private final SnapshotRepository snapshotRepository;
    private final long snapshotId;
    private final Path archivedPath;

    private InputStream inputStream;
    private XMLStreamReader xmlReader;
    private long readCount = 0;

    public OfacSdnItemReader(
            OfacSdnStaxParser parser,
            SnapshotRepository snapshotRepository,
            long snapshotId,
            Path archivedPath) {
        this.parser = parser;
        this.snapshotRepository = snapshotRepository;
        this.snapshotId = snapshotId;
        this.archivedPath = archivedPath;
    }

    @Override
    public void open(ExecutionContext executionContext) throws ItemStreamException {
        try {
            // Open a buffered stream over the archived raw XML bytes
            this.inputStream = new BufferedInputStream(Files.newInputStream(archivedPath), 64 * 1024);
            this.xmlReader = parser.openReader(this.inputStream);

            // Parse header metadata and persist publish date + declared count onto the staging snapshot
            ParsedSdnHeader header = parser.readHeader(this.xmlReader);
            snapshotRepository.updateHeaderMetadata(snapshotId, header.publishedAt(), header.declaredCount());

            // On a step restart, skip entries that were already committed in prior chunks
            long previouslyRead = executionContext.containsKey(STEP_READ_COUNT_KEY)
                    ? executionContext.getLong(STEP_READ_COUNT_KEY)
                    : 0L;
            this.readCount = 0;
            while (this.readCount < previouslyRead) {
                if (parser.readNextEntry(this.xmlReader) == null) {
                    break;
                }
                this.readCount++;
            }

            if (previouslyRead > 0) {
                log.info("Resumed OFAC StAX reader for snapshotId={} after skipping {} committed items",
                        snapshotId, previouslyRead);
            }
        } catch (IOException | XMLStreamException e) {
            close();
            throw new ItemStreamException("Failed to open OFAC XML archive " + archivedPath, e);
        }
    }

    @Override
    public ParsedSdnEntry read() throws Exception {
        if (xmlReader == null) {
            return null;
        }
        try {
            ParsedSdnEntry entry = parser.readNextEntry(xmlReader);
            if (entry != null) {
                readCount++;
            }
            return entry;
        } catch (XMLStreamException e) {
            // Wrap StAX parse errors clearly so the step fails and leaves the previous snapshot active
            throw new IngestionValidationException("Malformed OFAC XML encountered after " + readCount + " entries", e);
        }
    }

    @Override
    public void update(ExecutionContext executionContext) throws ItemStreamException {
        executionContext.putLong(STEP_READ_COUNT_KEY, readCount);
    }

    @Override
    public void close() throws ItemStreamException {
        try {
            if (xmlReader != null) {
                xmlReader.close();
            }
        } catch (XMLStreamException e) {
            log.warn("Error closing XMLStreamReader", e);
        } finally {
            xmlReader = null;
        }

        try {
            if (inputStream != null) {
                inputStream.close();
            }
        } catch (IOException e) {
            log.warn("Error closing archived XML InputStream", e);
        } finally {
            inputStream = null;
        }
    }
}
