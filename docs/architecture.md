# Architecture

Watchlist Screener checks customer names against official sanctions lists, returns explainable match results, and records every decision in a tamper-evident audit trail. This document describes the intended design. It is a portfolio project that uses synthetic customer data and is not a compliance product.

![Architecture diagram](architecture-diagram.svg)

## Scope

The first version covers:

- Ingestion of the OFAC SDN files (SDN.XML and SDN_ADVANCED.XML)
- Versioned snapshots of the list
- Name matching with secondary identifiers
- An append-only audit ledger
- An evaluation harness
- An HTTP screening API

Not in scope for now: other lists (UN, UK, EU), streaming, a case-management UI, and Kafka, Kubernetes, or microservices. Any of these can be added later with a measured reason.

## Components

**Ingestion job.** A scheduled Spring Batch job fetches the list, verifies it, parses it, and activates it as a new snapshot.

**PostgreSQL.** Holds the snapshots, the active-snapshot pointer, the search indexes, and the audit ledger.

**Screening API.** Accepts a screening request, finds candidates in the active snapshot, scores them, and returns a decision with reason codes. It writes an audit record for every decision.

**Evaluation harness.** A labeled test set with precision and recall metrics. It runs in CI and blocks changes that reduce recall.

**Metrics and health.** Prometheus metrics from the ingestion job and the API, plus an alert when the active snapshot is older than expected.

## Data source and integrity

The files come from OFAC's Sanctions List Service. Confirm the current file list before implementing. The name SDN_ENHANCED.XML did not appear in the downloads checked, so verify it before building against it.

OFAC publishes SHA-256, SHA-384, and SHA-512 hash values for each list publication. The ingestion job:

1. Downloads the file and archives the raw bytes.
2. Computes the SHA-256 of the file exactly as downloaded, before any unzipping.
3. Compares it with the value OFAC publishes for the same publication date, and stops on a mismatch.

These are hash values, not digital signatures. They catch corrupted or mismatched downloads. They do not protect against a compromised source, because the hash and the file come from the same site. Document this limit rather than claiming more.

Before activation, the job also checks that:

- The XML is well-formed and parses completely.
- The publish date and record count declared in the file match what was parsed.
- Every reference ID used by an entry resolves in the file's lookup section. An unresolved ID fails the run.
- The record count has not dropped by more than a configured threshold from the previous snapshot.

A failed check leaves the previous snapshot active and raises an alert.

## Ingestion pipeline

The job has three Spring Batch steps:

1. **Fetch (tasklet).** Download the file, verify the hash, and archive the raw bytes.
2. **Parse and stage (chunked).** Stream the XML with StAX. Read the reference-value section into lookup maps first, then stream the entries, normalize them, and write them to a staging snapshot. Writes are keyed by snapshot ID and chunk position, so a restart does not duplicate rows.
3. **Validate and activate (tasklet).** Check counts, compute the diff against the active snapshot, and flip the active pointer in one transaction. On failure, mark the staging snapshot as failed.

The diff matches entries by their stable ID (uid in the XML) and classifies each as added, removed, or changed, using a content hash. Cross-check the result against OFAC's official delta file.

Database writes will likely take more time than XML parsing. Measure before optimizing.

## Snapshots

Each run produces a new snapshot, and only validated snapshots become active. Keep the last N snapshots. Every screening response records the snapshot ID and the matcher config version, so you can state which list was used on a given date. When a diff shows changes, re-screen stored customers against them.

## Matching

1. **Normalize.** Apply Unicode folding, transliterate non-Latin names (ICU4J), and remove honorifics and corporate suffixes.
2. **Generate candidates.** Use trigram similarity (pg_trgm) and phonetic keys (Double Metaphone, Beider-Morse) stored in indexed columns. Never score the whole list.
3. **Score.** Apply Jaro-Winkler to token-sorted names across primary names and aliases. Adjust for date of birth, nationality, and country when both sides have them. Give weak aliases (labeled as such in SDN.XML) less weight.
4. **Decide.** Return NO_MATCH or POTENTIAL_MATCH, where potential matches go to a human reviewer. The software recommends, and a person decides. Each result lists its reason codes and the features that drove the score.

Thresholds live in a versioned config, and the config version is recorded on every event.

## Audit ledger

- The ledger is an append-only table in PostgreSQL. Each row stores a hash of the previous row.
- Concurrency: a single chain-head row is locked with SELECT ... FOR UPDATE inside the insert transaction, which keeps the chain linear. Hold the lock only for the audit write, not for the whole request, and measure lock hold time under load before quoting any throughput figure.
- Permissions: the application role gets INSERT and SELECT only. No UPDATE or DELETE.
- Verification: a job recomputes the chain and reports any break.
- Tamper-evidence limit: anyone who can rewrite the table can rebuild the chain. Publish the head hash periodically to a store the application cannot write to.
- Privacy: personal fields live in a separate table keyed by a pseudonymous ID. The chain holds only the pseudonymous reference and the decision. An erasure request deletes the personal row and leaves the chain intact.

## Evaluation harness

- Positive cases come from perturbing real entries: typos, dropped or reordered tokens, removed diacritics, and transliteration variants.
- Negative cases come from common and random names.
- The harness reports precision and recall at each threshold and produces a precision-recall curve for the README.
- Spot-check samples against OFAC's public search tool. Treat it as a sanity check, not ground truth.
- CI fails if recall drops below the recorded baseline.

Build the harness before tuning any fuzzy logic.

## Stack

| Layer | Choice | Reason |
|---|---|---|
| Language and build | Java 21 (LTS), Maven | Long-term support release |
| Framework | Spring Boot, using the versions its dependency management provides | Standard Java backend stack |
| Ingestion | Spring Batch | Restartable steps with metrics |
| XML parsing | StAX (JDK built-in) | Streams the file without loading it whole |
| Database | PostgreSQL 16+, pg_trgm, fuzzystrmatch, Flyway | Candidate search, phonetic functions, transactional activation |
| Matching libraries | Apache Commons Text, Apache Commons Codec, ICU4J | Tested implementations for string similarity, phonetics, and transliteration |
| API | springdoc-openapi, Spring ProblemDetail errors | Generated docs and standard error bodies |
| Tests | JUnit 5, AssertJ, Testcontainers | Integration tests against real PostgreSQL |
| Operations | Micrometer with Prometheus, Docker, GitHub Actions, Dependabot | Metrics, container image, CI |

## Where AI fits

Decisions stay deterministic and explainable. One place AI can fit is an embedding model as a second candidate generator for hard transliteration cases. Adopt it only if the evaluation harness shows added recall without losing precision.

## Environment notes

- Java 21 class files (major version 65) are broadly supported by Spring Boot's managed bytecode tools and JaCoCo.
- On Windows, Testcontainers needs Docker Desktop with the WSL2 backend running.
- Mark fixture files as binary in .gitattributes so Git does not change line endings. A line-ending change alters the SHA-256 that tests check.

## Build order

1. Skeleton: Maven project, Flyway, a Testcontainers base class, and a CI workflow.
2. Ingest one file end to end, with validation and activation.
3. Exact and normalized matching through the API.
4. Audit ledger with the chain-head lock and a verifier.
5. Evaluation harness, then threshold tuning.
6. Fuzzy and phonetic candidate generation, measured by the harness.
7. Re-screening on diffs.
8. Docker image, metrics, and a README with results.

## Open questions

- Confirm the current OFAC file list and the published schema for the advanced format.
- Set the record-count circuit-breaker threshold from observed publications.
- Choose default match thresholds from evaluation results.
- Decide how the head hash gets anchored outside the database.
- Decide whether to add UN, UK, or EU lists.
