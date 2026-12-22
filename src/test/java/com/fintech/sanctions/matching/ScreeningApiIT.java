package com.fintech.sanctions.matching;

import com.fintech.sanctions.ingestion.IngestionService;
import com.fintech.sanctions.support.AbstractIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.lessThan;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end integration tests for {@code POST /api/v1/screen} running against PostgreSQL 16.
 * Verifies exact, transliterated, diacritic-folded, token-reordered, fuzzy typo, dropped-token,
 * hard-negative, weak-alias + DOB mismatch, missing-snapshot, and validation cases.
 */
@AutoConfigureMockMvc
class ScreeningApiIT extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(ScreeningApiIT.class);

    @Autowired
    private IngestionService ingestionService;

    @Autowired
    private MockMvc mockMvc;

    @BeforeEach
    void resetSnapshots() {
        resetDatabaseState();
    }

    @Test
    void returnsNotFoundWhenNoActiveSnapshotExists() throws Exception {
        mockMvc.perform(post("/api/v1/screen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Viktor Petrov"
                                }
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.title").value("Snapshot Not Found"));
    }

    @Test
    void screensExactTransliteratedFuzzyTypoAndDroppedTokenNames() throws Exception {
        // Seed active snapshot from fixture
        var run = ingestionService.runIngestion("classpath:fixtures/sdn-v1.xml", null);
        log.info("Seeded active snapshotId={} for screening tests", run.snapshotId());

        // 1. Cyrillic alias input matches UID 10001 via transliteration
        mockMvc.perform(post("/api/v1/screen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Виктор Петров",
                                  "dobYear": 1975,
                                  "nationality": "Russia"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.snapshotId").value(run.snapshotId()))
                .andExpect(jsonPath("$.matcherConfigVersion").value("v2.0-fuzzy"))
                .andExpect(jsonPath("$.decision").value("POTENTIAL_MATCH"))
                .andExpect(jsonPath("$.matches[0].uid").value("10001"))
                .andExpect(jsonPath("$.matches[0].score").value(1.0))
                .andExpect(jsonPath("$.reasonCodes", hasItem("EXACT_NORMALIZED_MATCH")))
                .andExpect(jsonPath("$.audit.seqNo").value(1))
                .andExpect(jsonPath("$.audit.subjectRef").isNotEmpty())
                .andExpect(jsonPath("$.audit.entryHash").isNotEmpty());

        // 2. Reordered tokens ("Petrov, Viktor") match via sorted_tokens index
        mockMvc.perform(post("/api/v1/screen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Petrov, Viktor"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("POTENTIAL_MATCH"))
                .andExpect(jsonPath("$.matches[0].uid").value("10001"))
                .andExpect(jsonPath("$.matches[0].score").value(0.95))
                .andExpect(jsonPath("$.reasonCodes", hasItem("EXACT_SORTED_TOKEN_MATCH")));

        // 3. Fuzzy typo ("Vitkor Petrov") retrieved by pg_trgm and scored by Jaro-Winkler
        mockMvc.perform(post("/api/v1/screen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Vitkor Petrov"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("POTENTIAL_MATCH"))
                .andExpect(jsonPath("$.matches[0].uid").value("10001"))
                .andExpect(jsonPath("$.matches[0].score", greaterThanOrEqualTo(0.90)))
                .andExpect(jsonPath("$.reasonCodes", hasItem("FUZZY_JARO_WINKLER_MATCH")));

        // 4. Latin transliteration spelling variant ("Victor Petrov") matched via phonetic + fuzzy scoring
        mockMvc.perform(post("/api/v1/screen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Victor Petrov"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("POTENTIAL_MATCH"))
                .andExpect(jsonPath("$.matches[0].uid").value("10001"))
                .andExpect(jsonPath("$.matches[0].score", greaterThanOrEqualTo(0.90)));

        // 5. Dropped middle token ("Jose Mendoza Cruz") matches UID 10003 via TOKEN_SUBSET_MATCH
        mockMvc.perform(post("/api/v1/screen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Jose Mendoza Cruz",
                                  "entityType": "INDIVIDUAL"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("POTENTIAL_MATCH"))
                .andExpect(jsonPath("$.matches[0].uid").value("10003"))
                .andExpect(jsonPath("$.reasonCodes", hasItem("TOKEN_SUBSET_MATCH")));

        // 6. Corporate suffix stripped ("AL SHAM TRADING" matches "AL-SHAM TRADING CO. LLC")
        mockMvc.perform(post("/api/v1/screen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "AL SHAM TRADING",
                                  "country": "Syria",
                                  "entityType": "ENTITY"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("POTENTIAL_MATCH"))
                .andExpect(jsonPath("$.matches[0].uid").value("10002"))
                .andExpect(jsonPath("$.matches[0].reasonCodes", hasItem("COUNTRY_MATCH")));
    }

    @Test
    void demotesWeakAliasWithDobMismatchAndRejectsHardNegativeAndCleanSubject() throws Exception {
        ingestionService.runIngestion("classpath:fixtures/sdn-v1.xml", null);

        // Weak alias ("Vitya", 1.0 - 0.12 = 0.88) + wrong DOB year (-0.15) = 0.73 < 0.85 -> NO_MATCH
        mockMvc.perform(post("/api/v1/screen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Vitya",
                                  "dobYear": 1995
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("NO_MATCH"))
                .andExpect(jsonPath("$.topScore").value(0.73))
                .andExpect(jsonPath("$.reasonCodes", hasItem("BELOW_THRESHOLD")))
                .andExpect(jsonPath("$.reasonCodes", hasItem("WEAK_ALIAS_MATCH")))
                .andExpect(jsonPath("$.reasonCodes", hasItem("DOB_YEAR_MISMATCH")));

        // Hard negative ("Viktor Ivanov") shares first name only -> must remain NO_MATCH below 0.85
        mockMvc.perform(post("/api/v1/screen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Viktor Ivanov"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("NO_MATCH"))
                .andExpect(jsonPath("$.topScore", lessThan(0.85)));

        // Completely benign name -> NO_MATCH with empty matches array
        mockMvc.perform(post("/api/v1/screen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Jane Elizabeth Carter"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("NO_MATCH"))
                .andExpect(jsonPath("$.topScore").value(0.0))
                .andExpect(jsonPath("$.matches").isEmpty())
                .andExpect(jsonPath("$.reasonCodes", hasItem("NO_CANDIDATES_FOUND")));
    }

    @Test
    void returnsProblemDetailOnInvalidRequest() throws Exception {
        mockMvc.perform(post("/api/v1/screen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "   ",
                                  "entityType": "INVALID_TYPE"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("Invalid Request"))
                .andExpect(jsonPath("$.errors.name").exists())
                .andExpect(jsonPath("$.errors.entityType").exists());
    }
}
