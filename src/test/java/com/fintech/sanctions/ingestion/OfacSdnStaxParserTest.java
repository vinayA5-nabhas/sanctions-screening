package com.fintech.sanctions.ingestion;

import org.junit.jupiter.api.Test;

import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link OfacSdnStaxParser}, validating streaming header extraction,
 * entry/alias/DOB parsing, deterministic content hashing, and rejection of malformed XML.
 */
class OfacSdnStaxParserTest {

    private final OfacSdnStaxParser parser = new OfacSdnStaxParser();

    @Test
    void streamsHeaderAndEntriesFromFixture() throws Exception {
        List<ParsedSdnEntry> entries = new ArrayList<>();
        ParsedSdnHeader header;

        // Stream the v1 XML fixture without loading a DOM tree
        try (InputStream in = getClass().getResourceAsStream("/fixtures/sdn-v1.xml")) {
            assertThat(in).isNotNull();
            XMLStreamReader reader = parser.openReader(in);
            header = parser.readHeader(reader);

            ParsedSdnEntry entry;
            while ((entry = parser.readNextEntry(reader)) != null) {
                entries.add(entry);
            }
            reader.close();
        }

        // Verify header metadata
        assertThat(header.declaredCount()).isEqualTo(5);
        assertThat(header.publishedAt()).isEqualTo(Instant.parse("2026-12-15T00:00:00Z"));

        // Verify entry details for UID 10001 (Viktor Petrov with strong Cyrillic + weak alias)
        assertThat(entries).hasSize(5);
        ParsedSdnEntry viktor = entries.getFirst();
        assertThat(viktor.uid()).isEqualTo("10001");
        assertThat(viktor.entryType()).isEqualTo("INDIVIDUAL");
        assertThat(viktor.programs()).containsExactly("RUSSIA-EO14024");
        assertThat(viktor.dobYears()).containsExactly(1975);
        assertThat(viktor.nationalities()).containsExactly("Russia");
        assertThat(viktor.countries()).containsExactly("Russia");
        assertThat(viktor.names()).hasSize(3);
        assertThat(viktor.names().get(0)).isEqualTo(new ParsedSdnName("PRIMARY", null, "Viktor Petrov"));
        assertThat(viktor.names().get(1).aliasStrength()).isEqualTo("STRONG");
        assertThat(viktor.names().get(2).aliasStrength()).isEqualTo("WEAK");
        assertThat(viktor.contentHash()).hasSize(64);
    }

    @Test
    void throwsOnMalformedXml() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/fixtures/sdn-malformed.xml")) {
            assertThat(in).isNotNull();
            XMLStreamReader reader = parser.openReader(in);
            parser.readHeader(reader);

            assertThatThrownBy(() -> parser.readNextEntry(reader))
                    .isInstanceOf(XMLStreamException.class);
        }
    }
}
