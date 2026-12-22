package com.fintech.sanctions.ingestion;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Streaming StAX parser for OFAC's {@code SDN.XML} feed.
 * Reads header metadata and individual {@code <sdnEntry>} elements on demand without loading
 * the full XML document into memory, with XXE protections enabled.
 */
@Component
public class OfacSdnStaxParser {

    private static final Logger log = LoggerFactory.getLogger(OfacSdnStaxParser.class);
    private static final DateTimeFormatter OFAC_US_DATE = DateTimeFormatter.ofPattern("MM/dd/yyyy");
    private static final Pattern YEAR_PATTERN = Pattern.compile("\\b(18|19|20)\\d{2}\\b");

    private final XMLInputFactory xmlInputFactory;

    public OfacSdnStaxParser() {
        // Configure StAX factory with strict XXE / DTD defenses
        this.xmlInputFactory = XMLInputFactory.newInstance();
        this.xmlInputFactory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, Boolean.FALSE);
        this.xmlInputFactory.setProperty(XMLInputFactory.SUPPORT_DTD, Boolean.FALSE);
        this.xmlInputFactory.setProperty(XMLInputFactory.IS_COALESCING, Boolean.TRUE);
    }

    /**
     * Opens a namespace-aware streaming {@link XMLStreamReader} over the supplied input stream.
     */
    public XMLStreamReader openReader(InputStream inputStream) throws XMLStreamException {
        return xmlInputFactory.createXMLStreamReader(inputStream, StandardCharsets.UTF_8.name());
    }

    /**
     * Advances the stream until the header element ({@code <publshInformation>} or {@code <publishInformation>})
     * has been read, or stops immediately before the first {@code <sdnEntry>} if no header is present.
     */
    public ParsedSdnHeader readHeader(XMLStreamReader reader) throws XMLStreamException {
        Instant publishedAt = null;
        Integer declaredCount = null;

        while (reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                String name = reader.getLocalName();
                if ("publshInformation".equals(name) || "publishInformation".equals(name)) {
                    // Consume child elements inside the header block
                    while (reader.hasNext()) {
                        int inner = reader.next();
                        if (inner == XMLStreamConstants.START_ELEMENT) {
                            String child = reader.getLocalName();
                            if ("Publish_Date".equals(child)) {
                                publishedAt = parsePublishDate(reader.getElementText().trim());
                            } else if ("Record_Count".equals(child)) {
                                String rawCount = reader.getElementText().trim();
                                declaredCount = Integer.parseInt(rawCount);
                            }
                        } else if (inner == XMLStreamConstants.END_ELEMENT
                                && ("publshInformation".equals(reader.getLocalName())
                                || "publishInformation".equals(reader.getLocalName()))) {
                            log.info("Parsed OFAC XML header: publishedAt={}, declaredCount={}",
                                    publishedAt, declaredCount);
                            return new ParsedSdnHeader(publishedAt, declaredCount);
                        }
                    }
                } else if ("sdnEntry".equals(name)) {
                    // Header was absent; leave cursor on the first <sdnEntry> START_ELEMENT
                    log.warn("OFAC XML did not contain a <publshInformation> header");
                    return new ParsedSdnHeader(null, null);
                }
            }
        }
        return new ParsedSdnHeader(publishedAt, declaredCount);
    }

    /**
     * Reads the next {@code <sdnEntry>} from the StAX stream, returning {@code null} at end-of-document.
     */
    public ParsedSdnEntry readNextEntry(XMLStreamReader reader) throws XMLStreamException {
        // Position cursor on the next <sdnEntry> start tag (or use current if already positioned there)
        while (true) {
            if (reader.getEventType() == XMLStreamConstants.START_ELEMENT
                    && "sdnEntry".equals(reader.getLocalName())) {
                return parseSingleEntry(reader);
            }
            if (!reader.hasNext()) {
                return null;
            }
            reader.next();
        }
    }

    /**
     * Parses one {@code <sdnEntry>} element until its matching closing tag and computes its content hash.
     */
    private ParsedSdnEntry parseSingleEntry(XMLStreamReader reader) throws XMLStreamException {
        String uid = null;
        String firstName = null;
        String lastName = null;
        String sdnType = "UNKNOWN";
        Set<String> programs = new LinkedHashSet<>();
        Set<Integer> dobYears = new LinkedHashSet<>();
        Set<String> nationalities = new LinkedHashSet<>();
        Set<String> countries = new LinkedHashSet<>();
        List<ParsedSdnName> aliases = new ArrayList<>();

        // Track nested block context as we walk child events
        boolean inAka = false;
        boolean inAddress = false;
        boolean inNationality = false;
        String akaFirst = null;
        String akaLast = null;
        String akaCategory = null;

        while (reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                String tag = reader.getLocalName();
                switch (tag) {
                    case "aka" -> {
                        inAka = true;
                        akaFirst = null;
                        akaLast = null;
                        akaCategory = null;
                    }
                    case "address" -> inAddress = true;
                    case "nationality" -> inNationality = true;
                    case "uid" -> {
                        // Only capture the top-level <sdnEntry>/<uid>, ignoring nested aka/address/dob UIDs
                        String text = reader.getElementText().trim();
                        if (uid == null && !inAka && !inAddress && !inNationality) {
                            uid = text;
                        }
                    }
                    case "firstName" -> {
                        String text = reader.getElementText().trim();
                        if (inAka) {
                            akaFirst = text;
                        } else {
                            firstName = text;
                        }
                    }
                    case "lastName" -> {
                        String text = reader.getElementText().trim();
                        if (inAka) {
                            akaLast = text;
                        } else {
                            lastName = text;
                        }
                    }
                    case "category" -> {
                        if (inAka) {
                            akaCategory = reader.getElementText().trim().toUpperCase(Locale.ROOT);
                        }
                    }
                    case "sdnType" -> sdnType = reader.getElementText().trim().toUpperCase(Locale.ROOT);
                    case "program" -> {
                        String program = reader.getElementText().trim();
                        if (!program.isEmpty()) {
                            programs.add(program);
                        }
                    }
                    case "dateOfBirth" -> extractYears(reader.getElementText(), dobYears);
                    case "country" -> {
                        String country = reader.getElementText().trim();
                        if (!country.isEmpty()) {
                            if (inNationality) {
                                nationalities.add(country);
                            } else if (inAddress) {
                                countries.add(country);
                            }
                        }
                    }
                    default -> {
                        // Ignore non-indexed informational tags (remarks, title, idList, etc.)
                    }
                }
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                String tag = reader.getLocalName();
                if ("aka".equals(tag)) {
                    String aliasDisplay = combineName(akaFirst, akaLast);
                    if (!aliasDisplay.isEmpty()) {
                        String strength = "WEAK".equalsIgnoreCase(akaCategory) ? "WEAK" : "STRONG";
                        aliases.add(new ParsedSdnName("ALIAS", strength, aliasDisplay));
                    }
                    inAka = false;
                } else if ("address".equals(tag)) {
                    inAddress = false;
                } else if ("nationality".equals(tag)) {
                    inNationality = false;
                } else if ("sdnEntry".equals(tag)) {
                    // Advance one event past </sdnEntry> so the next readNextEntry call won't re-read this tag
                    if (reader.hasNext()) {
                        reader.next();
                    }
                    break;
                }
            }
        }

        if (uid == null || uid.isBlank()) {
            throw new IngestionValidationException("Encountered <sdnEntry> missing required <uid>");
        }

        // Assemble primary name followed by aliases
        List<ParsedSdnName> allNames = new ArrayList<>();
        String primaryName = combineName(firstName, lastName);
        if (!primaryName.isEmpty()) {
            allNames.add(new ParsedSdnName("PRIMARY", null, primaryName));
        }
        allNames.addAll(aliases);

        List<String> sortedPrograms = programs.stream().sorted().toList();
        List<Integer> sortedDobYears = dobYears.stream().sorted().toList();
        List<String> sortedNationalities = nationalities.stream().sorted().toList();
        List<String> sortedCountries = countries.stream().sorted().toList();

        // Compute deterministic content hash for snapshot diffing
        String contentHash = computeContentHash(
                uid, sdnType, sortedPrograms, sortedDobYears, sortedNationalities, sortedCountries, allNames);

        return new ParsedSdnEntry(
                uid,
                sdnType,
                sortedPrograms,
                sortedDobYears,
                sortedNationalities,
                sortedCountries,
                List.copyOf(allNames),
                contentHash
        );
    }

    /**
     * Combines optional firstName and lastName into a single display name.
     */
    private String combineName(String firstName, String lastName) {
        String first = firstName != null ? firstName.trim() : "";
        String last = lastName != null ? lastName.trim() : "";
        if (!first.isEmpty() && !last.isEmpty()) {
            return first + " " + last;
        }
        return !last.isEmpty() ? last : first;
    }

    /**
     * Extracts 4-digit birth years from OFAC free-text date strings (e.g., "14 Mar 1975", "circa 1981").
     */
    private void extractYears(String rawDob, Set<Integer> target) {
        if (rawDob == null || rawDob.isBlank()) {
            return;
        }
        Matcher matcher = YEAR_PATTERN.matcher(rawDob);
        while (matcher.find()) {
            target.add(Integer.parseInt(matcher.group()));
        }
    }

    /**
     * Parses OFAC header dates in either US format ({@code MM/dd/yyyy}) or ISO format ({@code yyyy-MM-dd}).
     */
    private Instant parsePublishDate(String rawDate) {
        if (rawDate == null || rawDate.isBlank()) {
            return null;
        }
        try {
            LocalDate date = LocalDate.parse(rawDate, OFAC_US_DATE);
            return date.atStartOfDay(ZoneOffset.UTC).toInstant();
        } catch (DateTimeParseException ignored) {
            try {
                LocalDate date = LocalDate.parse(rawDate, DateTimeFormatter.ISO_LOCAL_DATE);
                return date.atStartOfDay(ZoneOffset.UTC).toInstant();
            } catch (DateTimeParseException e) {
                log.warn("Unrecognized OFAC Publish_Date format '{}'; storing null publishedAt", rawDate);
                return null;
            }
        }
    }

    /**
     * Computes a deterministic SHA-256 hash over canonicalized fields of an entry
     * so changes to programs, aliases, DOBs, or countries are reliably flagged as CHANGED.
     */
    private String computeContentHash(
            String uid,
            String entryType,
            List<String> programs,
            List<Integer> dobYears,
            List<String> nationalities,
            List<String> countries,
            List<ParsedSdnName> names) {

        StringBuilder canonical = new StringBuilder();
        canonical.append("uid=").append(uid)
                .append("|type=").append(entryType)
                .append("|programs=").append(String.join(",", programs))
                .append("|dobs=").append(dobYears.stream().map(String::valueOf).toList())
                .append("|nats=").append(String.join(",", nationalities))
                .append("|countries=").append(String.join(",", countries));

        // Sort names canonically so XML element reordering does not trigger false CHANGED diffs
        names.stream()
                .sorted(Comparator.comparing(ParsedSdnName::nameType)
                        .thenComparing(n -> n.aliasStrength() == null ? "" : n.aliasStrength())
                        .thenComparing(ParsedSdnName::rawName))
                .forEach(n -> canonical.append("|name=")
                        .append(n.nameType()).append(':')
                        .append(n.aliasStrength() == null ? "" : n.aliasStrength()).append(':')
                        .append(n.rawName()));

        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
