package com.fintech.sanctions.ingestion;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;

/**
 * Downloads (or loads from local/classpath URI) raw OFAC SDN feed files, streams bytes directly to
 * an archive directory while computing their SHA-256 digest, and enforces optional hash verification
 * before any XML parsing begins.
 */
@Component
public class OfacFeedFetcher {

    private static final Logger log = LoggerFactory.getLogger(OfacFeedFetcher.class);
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    private final IngestionProperties properties;
    private final ResourceLoader resourceLoader;
    private final HttpClient httpClient;

    public OfacFeedFetcher(IngestionProperties properties, ResourceLoader resourceLoader) {
        this.properties = properties;
        this.resourceLoader = resourceLoader;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(properties.connectTimeoutSeconds()))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    /**
     * Fetches the raw bytes from {@code sourceUrl}, archives them on disk, and validates
     * the computed SHA-256 against {@code expectedSha256} when provided.
     */
    public FetchedFeed fetchAndArchive(String sourceUrl, String expectedSha256) {
        Path archiveDir = Path.of(properties.archiveDir()).toAbsolutePath().normalize();
        String normalizedExpected = normalizeExpectedHash(expectedSha256);

        try {
            Files.createDirectories(archiveDir);
        } catch (IOException e) {
            throw new IngestionValidationException("Unable to create archive directory: " + archiveDir, e);
        }

        // Write into a temporary file first so interrupted downloads never leave partial archive files
        Path tempFile = null;
        try {
            tempFile = Files.createTempFile(archiveDir, "ofac-download-", ".tmp");
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            long bytesCopied;

            log.info("Fetching OFAC feed from {}", sourceUrl);
            try (InputStream rawStream = openFeedStream(sourceUrl);
                 DigestInputStream digestStream = new DigestInputStream(rawStream, sha256);
                 OutputStream out = Files.newOutputStream(tempFile)) {
                bytesCopied = digestStream.transferTo(out);
            }

            if (bytesCopied == 0) {
                throw new IngestionValidationException("Downloaded OFAC feed is empty: " + sourceUrl);
            }

            String computedSha256 = HexFormat.of().formatHex(sha256.digest());

            // Verify raw byte hash against the OFAC-published hash before moving to final archive
            if (normalizedExpected != null && !normalizedExpected.equals(computedSha256)) {
                log.error("OFAC feed SHA-256 mismatch for {}: expected={}, actual={}",
                        sourceUrl, normalizedExpected, computedSha256);
                throw new IngestionValidationException(
                        "SHA-256 mismatch: expected " + normalizedExpected + " but computed " + computedSha256);
            }

            // Atomically move verified raw bytes into timestamped, hash-tagged archive file
            String fileName = FILE_TS.format(Instant.now()) + "_" + computedSha256.substring(0, 12) + ".xml";
            Path finalPath = archiveDir.resolve(fileName);
            Files.move(tempFile, finalPath, StandardCopyOption.REPLACE_EXISTING);
            tempFile = null;

            log.info("Archived OFAC feed: path={}, bytes={}, sha256={}, hashVerified={}",
                    finalPath, bytesCopied, computedSha256, normalizedExpected != null);

            return new FetchedFeed(sourceUrl, finalPath, computedSha256, normalizedExpected, bytesCopied);
        } catch (IngestionValidationException e) {
            throw e;
        } catch (IOException | InterruptedException | NoSuchAlgorithmException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IngestionValidationException("Failed to fetch OFAC feed from " + sourceUrl + ": " + e.getMessage(), e);
        } finally {
            // Remove temporary file if an error occurred before atomic move completed
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                    log.debug("Failed to delete temporary download file {}", tempFile);
                }
            }
        }
    }

    /**
     * Opens an input stream for HTTP(S) feeds using Java's HttpClient, or delegates {@code classpath:}
     * and {@code file:} URIs to Spring's ResourceLoader for offline and test execution.
     */
    private InputStream openFeedStream(String sourceUrl) throws IOException, InterruptedException {
        if (sourceUrl.startsWith("http://") || sourceUrl.startsWith("https://")) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(sourceUrl))
                    .timeout(Duration.ofSeconds(properties.readTimeoutSeconds()))
                    .header("User-Agent", "sanctions-screening-service/0.1")
                    .GET()
                    .build();

            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                // Close stream before throwing to avoid leaking HTTP connections
                response.body().close();
                throw new IngestionValidationException(
                        "HTTP " + response.statusCode() + " returned when fetching " + sourceUrl);
            }
            return response.body();
        }

        Resource resource = resourceLoader.getResource(sourceUrl);
        if (!resource.exists()) {
            throw new IngestionValidationException("Feed resource does not exist: " + sourceUrl);
        }
        return resource.getInputStream();
    }

    private String normalizeExpectedHash(String expectedSha256) {
        if (expectedSha256 == null || expectedSha256.isBlank()) {
            return null;
        }
        String trimmed = expectedSha256.trim().toLowerCase();
        if (!trimmed.matches("^[0-9a-f]{64}$")) {
            throw new IngestionValidationException("Invalid expected SHA-256 format (must be 64 hex chars)");
        }
        return trimmed;
    }
}
