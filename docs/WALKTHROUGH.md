# Project Walkthrough — Watchlist Screener

This guide walks through how the **OFAC Sanctions Screening Service** works from end to end—what problem it solves, how data flows through each subsystem, why specific architectural trade-offs were chosen, and how to demo it live.

- Quickstart & benchmarks: [README.md](../README.md)
- Detailed design specification: [docs/architecture.md](architecture.md)

---

## 1. What This Project Solves

Financial institutions must screen customers, counterparties, and organizations against government sanctions lists (such as the US Treasury OFAC Specially Designated Nationals list) both at **onboarding/transaction time** and **continuously** whenever the list changes.

A naive implementation (`LIKE '%name%'` against a single overwritten table) fails real-world compliance requirements in four ways:
1. **Corrupted updates break live screening** if a partial or malformed feed overwrites active data.
2. **Exact string checks miss real hits** caused by transliteration differences (`Виктор Петров` vs `Victor Petrov`), diacritics (`José María`), swapped word order (`Petrov, Viktor`), typos (`Bank Mleli Iran`), or dropped middle tokens (`Bank Iran`).
3. **Decisions cannot be audited** unless you know *which* list version, *which* matcher config, and *which* scoring signals produced a `NO_MATCH` or `POTENTIAL_MATCH` months ago—while still respecting privacy/PII erasure rules.
4. **Silent recall regressions** happen when tuning weights or thresholds without an automated precision-recall gate.

This service addresses all four in a clean Java 21 + Spring Boot 4.2.1 + PostgreSQL 16 modular monolith.

---

## 2. System Flow at a Glance

1. **Ingest (`ingestion` + `snapshots`):** Streams `SDN.XML` via StAX into an isolated `STAGING` snapshot, validates counts and drop ratios, computes entry-level diffs (`ADDED`, `REMOVED`, `CHANGED`), and atomically flips the single `ACTIVE` snapshot pointer.
2. **Screen (`matching`):** Normalizes the input name (ICU4J transliteration + diacritic/suffix stripping + phonetic keys), fetches bounded candidates from PostgreSQL indexes (`pg_trgm` GIN + Double Metaphone + Beider-Morse), scores them deterministically with Jaro-Winkler and token-level F1, adjusts for weak aliases and secondary identifiers (DOB, nationality, country), and returns explainable reason codes.
3. **Audit (`audit`):** Records every decision in an append-only, SHA-256 hash-chained `audit_ledger` table while keeping raw personal fields in a separate erasable `screening_subjects` table.
4. **Ongoing Monitoring (`monitoring`):** After a new snapshot activates, automatically re-screens enrolled synthetic customers **strictly against `ADDED`/`CHANGED` diff UIDs**, writes audit rows, and opens deduplicated review alerts.
5. **Evaluate & Observe (`evaluation` + `observability`):** Gates CI builds on precision/recall via a 104-case benchmark harness and exports Prometheus metrics + snapshot-freshness health probes.

---

## 3. Subsystem-by-Subsystem Walkthrough

### A. Versioned Snapshot Ingestion (`ingestion/`, `snapshots/`)
- **3-step Spring Batch 6 job (`OfacIngestionJobConfig`):**
  1. `fetchAndArchiveStep`: Downloads `SDN.XML` (or reads a classpath fixture in tests), computes its SHA-256 digest while streaming to disk, optionally validates `expectedSha256`, archives the raw copy, and creates a `STAGING` snapshot row.
  2. `parseAndStageStep`: Streams entries using JDK StAX (`OfacSdnStaxParser`, XXE disabled) in chunks of 500 so memory stays flat on the ~29.7 MB live feed.
  3. `validateAndActivateStep`: Refuses empty snapshots, verifies `parsedCount == declaredCount`, enforces a **20% sharp-drop circuit breaker** against the prior active snapshot, computes `snapshot_diffs`, supersedes the old snapshot, and promotes the new one in a single transaction.
- **Exclusivity at the DB level:** A partial unique index on `snapshots (status) WHERE status = 'ACTIVE'` guarantees at most one active snapshot exists at any time.
- **Batch staging optimization (`SnapshotRepository`):** Replacing per-entry JDBC inserts with 4 bulk round trips per chunk + PostgreSQL `reWriteBatchedInserts=true` reduced live 19,635-entry staging time from **3m 13s** down to **14.5s** (~13× faster).

### B. Multi-Stage Fuzzy & Phonetic Matching (`matching/`)
Matching is split into **indexed candidate retrieval** (PostgreSQL) and **explainable deterministic scoring** (Java):
1. **Normalization (`NameNormalizer`):**
   - ICU4J `Any-Latin; NFD; [:Nonspacing Mark:] Remove; NFC` converts Cyrillic/Arabic scripts to Latin and strips diacritics.
   - Removes noise tokens (`Mr`, `Dr`, `LLC`, `Ltd`, `Corp`, `Co`, etc.) unless stripping would leave an empty string.
   - Produces four indexed forms: `normalized_name`, alphabetically `sorted_tokens`, `phonetic_key` (Double Metaphone), and `beider_morse_key` (bounded-cache Beider-Morse).
2. **Candidate Retrieval (`MatchingRepository`):**
   - Scoped strictly to one `snapshot_id`.
   - Uses transaction-local `set_config('pg_trgm.similarity_threshold', ..., true)` inside `@Transactional(readOnly = true)` so GIN trigram indexes engage without leaking connection state in HikariCP.
   - Combines exact normalized, exact sorted-token, `pg_trgm` `%` similarity, Double Metaphone, and Beider-Morse predicates, capped by `maxCandidatesPerQuery`.
3. **Scoring & Disambiguation (`MatchScorer`):**
   - Exact normalized (`1.0`), exact sorted tokens (`0.95`), or fuzzy blend (`0.40` whole-string Jaro-Winkler + `0.60` bidirectional token-level Jaro-Winkler F1).
   - **Unmatched-token penalty:** Penalizes multi-token queries containing a clearly conflicting surname/word so hard lookalikes (`"Viktor Ivanov"` vs `"Viktor Petrov"`, `"Bank Markazi Iran"` vs `"Bank Melli Iran"`) stay below the `0.85` alert threshold.
   - **Token-subset matching:** Recognizes dropped middle tokens (`"Bank Iran"` → `"BANK MELLI IRAN"`) only when every query token strongly matches a candidate token and meets minimum token coverage.
   - **OFAC alias & secondary weighting:** Applies a `-0.12` penalty to OFAC `WEAK` aliases, `+0.05`/`-0.15` for DOB year match/mismatch, `+0.03` nationality match, `+0.02` country match, deduplicates by OFAC `uid`, and emits structured `ReasonCode` + `MatchScoreBreakdown` objects.
   - The service recommends `POTENTIAL_MATCH` for human compliance review and never auto-blocks.

### C. Tamper-Evident Audit Ledger & Privacy Separation (`audit/`)
- **Linear SHA-256 hash chain (`AuditHashCalculator`, `AuditLedgerRepository`):**
  - Each row stores `prev_hash` and `entry_hash = SHA256(seq|prev|subjectRef|fingerprint|snapshotId|configVersion|decision|score|uid|reasons|timestampMillis)`.
  - Concurrent screening requests serialize only during the short final audit insert using `SELECT ... FOR UPDATE` on the single-row `audit_chain_head` table (`ScreeningService.screen` is intentionally non-transactional so search/scoring never holds the lock).
- **Database-level immutability (`V4`):** A PostgreSQL `BEFORE UPDATE OR DELETE` trigger (`trg_audit_ledger_append_only`) blocks row mutations on `audit_ledger`.
- **Privacy by design:** Raw customer attributes (`raw_name`, `dob_year`, `nationality`, `country`) live in `screening_subjects` keyed by a pseudonymous UUID `subject_ref`. Calling `DELETE /api/v1/audit/subjects/{subjectRef}` erases personal data while `GET /api/v1/audit/verify` continues to return `valid: true` (`200 OK`; returns `409 Conflict` pinpointing `brokenAtSeqNo` if tampering is detected).
- **Zero-PII logs:** Application logs and `ProblemDetail` validation responses never print customer names or dates of birth.

### D. Ongoing Diff-Based Monitoring (`monitoring/`)
- Synthetic customers are enrolled via `POST /api/v1/customers`.
- Whenever a new snapshot activates, `IngestionService` invokes `MonitoringService.rescreenForSnapshot(snapshotId)`.
- Instead of re-screening the whole portfolio against all ~19.6k sanctions entries, `MatchingRepository.findCandidatesForUids` restricts candidate search strictly to `ADDED` and `CHANGED` UIDs from `snapshot_diffs` (short-circuiting immediately when diffs are empty).
- Every re-screen writes an immutable audit entry and idempotently opens `OPEN` alerts (`ON CONFLICT DO NOTHING`) for human review via `PATCH /api/v1/monitoring/alerts/{alertId}` (`CONFIRMED_HIT` or `FALSE_POSITIVE`).

### E. Evaluation Harness & CI Recall Gate (`evaluation/`)
- `EvalDatasetGenerator` deterministically generates **104 labeled cases** from `sdn-eval-corpus.xml` across 6 positive categories (`EXACT`, `DIACRITICS_AND_PUNCTUATION`, `REORDERED_TOKENS`, `TRANSLITERATION_VARIANT`, `TYPO`, `DROPPED_TOKEN`) and 2 negative categories (`NEGATIVE_COMMON`, `NEGATIVE_HARD`).
- `EvaluationHarnessService` runs `ScreeningService.evaluateWithoutAudit` (strictly read-only—never touches `audit_ledger`), sweeps thresholds `0.50`–`1.00`, and exports `target/evaluation/pr-curve.csv` and `target/evaluation/evaluation-report.md`.
- `EvaluationHarnessIT` fails `mvn -B verify` and GitHub Actions CI if recall drops below `0.90` or precision drops below `0.95` (configured in `src/test/resources/evaluation/baseline.properties`).

### F. Observability & Containerization (`observability/`, `monitoring/`, `Dockerfile`)
- **`SanctionsMetrics`:** Exposes cached gauges (`sanctions_snapshot_active_id`, `sanctions_snapshot_active_entries`, `sanctions_snapshot_active_age_seconds`, `sanctions_alerts_open_count`, `sanctions_audit_chain_head_seq`) plus counters/timers (`sanctions_screening_decisions_total`, `sanctions_screening_duration_seconds`, `sanctions_ingestion_runs_total`, `sanctions_monitoring_alerts_total`). Gauges read from in-memory atomics refreshed on events and on a schedule so Prometheus scrapes never block PostgreSQL.
- **`SnapshotFreshnessHealthIndicator`:** Reports `OUT_OF_SERVICE` (`503`) before first ingestion, `UP` (`200`) when fresh, and `DOWN` (`503`) if active snapshot age exceeds 48 hours. Excluded from `/actuator/health/liveness` so containers stay alive while awaiting initial ingestion.
- **Container profiles:** Multi-stage non-root Alpine `Dockerfile` (`eclipse-temurin:21-jre-alpine`) and `docker-compose.yml` supporting Postgres-only local dev or `--profile full --profile monitoring` (App + Postgres + Prometheus with `monitoring/alert-rules.yml`).

---

## 4. Database Migrations Tour (`src/main/resources/db/migration/`)

| Migration | Purpose |
|---|---|
| `V1__init_schema.sql` | Enables `pg_trgm` & `fuzzystrmatch`; creates `snapshots` (with partial unique `ACTIVE` index), `sanctions_entries`, `sanctions_names` (GIN trigram + B-tree indexes), `snapshot_diffs`, `audit_chain_head` (genesis row), and `audit_ledger`. |
| `V2__spring_batch_schema.sql` | Flyway-managed Spring Batch 6 JDBC metadata tables (`batch_job_instance`, `batch_job_execution`, etc.). |
| `V3__matching_indexes.sql` | Adds `(snapshot_id, sorted_tokens)` B-tree index for order-independent normalized lookups. |
| `V4__audit_privacy_and_immutability.sql` | Adds `screening_subjects` PII table, links `audit_ledger.subject_ref`, and installs the `BEFORE UPDATE OR DELETE` append-only trigger. |
| `V5__fuzzy_phonetic_indexes.sql` | Adds `beider_morse_key` column + B-tree index and GIN `pg_trgm` index on `sorted_tokens`. |
| `V6__monitored_customers.sql` | Creates `monitored_customers` and `rescreening_alerts` (deduplicated per snapshot/customer/UID and FK-linked to `audit_ledger`). |

---

## 5. Test Suite Map (17 Unit + 16 Integration Tests)

Run everything (including Testcontainers PostgreSQL 16 and the CI recall gate) with `mvn -B verify`:

- **Unit Tests (Surefire — 17 tests):**
  - `OfacSdnStaxParserTest` — StAX parsing, XML header metadata, multi-alias/DOB/program extraction
  - `NameNormalizerTest` — Cyrillic transliteration, diacritic folding, suffix stripping, Double Metaphone & Beider-Morse keys
  - `MatchScorerTest` — exact/sorted/fuzzy/subset scoring, hard-negative separation, weak-alias & DOB adjustments, UID deduplication
  - `AuditHashCalculatorTest` — request fingerprinting & hash sensitivity to field changes
  - `EvalDatasetGeneratorTest` — deterministic 104-case generation across all 8 categories
  - `MonitoringServiceTest` — zero-diff short-circuit & invalid alert-review status guards
  - `SnapshotFreshnessHealthIndicatorTest` — `OUT_OF_SERVICE`, `UP`, and `DOWN` (>48h) clock-injected checks
  - `CorrelationIdFilterTest` — `X-Correlation-Id` header propagation and MDC cleanup
- **Integration Tests (Failsafe + Testcontainers PostgreSQL 16 — 16 tests):**
  - `SchemaSmokeIT` — Flyway `V1`–`V6`, `pg_trgm`/`fuzzystrmatch` extensions, single-`ACTIVE` partial unique index
  - `OfacIngestionPipelineIT` — V1→V2 snapshot diffs, SHA-256 mismatch rejection, declared-count mismatch, 20% circuit breaker, malformed XML rollback, REST API
  - `ScreeningApiIT` — Cyrillic, reordered tokens, fuzzy typos, transliterations, dropped tokens, weak-alias + DOB demotion, hard negatives, RFC 9457 validation errors
  - `AuditLedgerIT` — 12-thread concurrent screening chain linearity, DB append-only trigger, rogue tamper detection (`409 Conflict`), and PII erasure preserving chain integrity
  - `EvaluationHarnessIT` — 104-case benchmark sweep, CSV/Markdown export, and CI recall/precision baseline gate
  - `OngoingMonitoringIT` — automatic V1→V2 diff re-screening, idempotent manual re-runs, alert resolution, customer deactivation, and audit chain verification
  - `ObservabilityIT` — `/actuator/health/liveness` vs `/actuator/health` (`snapshotFreshness`) and `/actuator/prometheus` custom metric assertions

---

## 6. 2-Minute Live Demo Script (PowerShell 5.1)

```powershell
# 1. Start Postgres and the service
docker compose up -d
mvn spring-boot:run
```

In a second terminal:
```powershell
# 2. Check health before first ingest (liveness=UP, overall=503 OUT_OF_SERVICE)
Invoke-RestMethod -Method Get -Uri http://localhost:8080/actuator/health/liveness | ConvertTo-Json

# 3. Ingest live OFAC SDN.XML (~19,635 entries)
Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/v1/ingestion/run -ContentType "application/json" -Body '{}' | ConvertTo-Json -Depth 5

# 4. Screen a fuzzy typo ("Bank Mleli Iran" -> BANK MELLI IRAN, score ~0.9827)
$res = Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/v1/screen -ContentType "application/json" -Body '{"name":"Bank Mleli Iran","entityType":"ENTITY"}'
$res | ConvertTo-Json -Depth 5

# 5. Verify the SHA-256 audit chain, erase subject PII, and verify the chain stays valid
Invoke-RestMethod -Method Get -Uri http://localhost:8080/api/v1/audit/verify | ConvertTo-Json -Depth 5
Invoke-RestMethod -Method Delete -Uri "http://localhost:8080/api/v1/audit/subjects/$($res.audit.subjectRef)"
Invoke-RestMethod -Method Get -Uri http://localhost:8080/api/v1/audit/verify | ConvertTo-Json -Depth 5

# 6. Enroll a monitored customer, re-screen against Snapshot 1's diff, and inspect alerts
Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/v1/customers -ContentType "application/json" -Body '{"externalCustomerId":"CUST-001","fullName":"Bank Mleli Iran","entityType":"ENTITY"}' | ConvertTo-Json -Depth 5
Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/v1/monitoring/rescreen/1 | ConvertTo-Json -Depth 5
Invoke-RestMethod -Method Get -Uri http://localhost:8080/api/v1/monitoring/alerts | ConvertTo-Json -Depth 5

# 7. Inspect Prometheus metrics
(Invoke-WebRequest -UseBasicParsing -Uri http://localhost:8080/actuator/prometheus).Content -split "`n" | Select-String "^sanctions_"
```

---

## 7. Known Trade-Offs & Production Hardening Notes

- **Audit write throughput:** Serializing on the single `audit_chain_head` row guarantees a strict global chain order. For very high-throughput production deployments, partition chains by tenant/shard or batch-anchor Merkle roots asynchronously.
- **Privileged DBA threat model:** A database superuser can disable triggers and rewrite history; in production, periodically export `headHash` to an external write-once store (e.g., AWS S3 Object Lock) and restrict the application DB role to `INSERT` + `SELECT` on `audit_ledger`.
- **Feed authenticity:** SHA-256 verification protects against transport corruption or mismatches against an expected hash, not against compromise of the upstream OFAC server itself.
- **Authentication & multi-list support:** Adding Spring Security (OAuth2/JWT + role-based access for reviewer/admin endpoints) and additional sanctions sources (UN Consolidated List, EU Financial Sanctions, UK OFSI) are natural next extensions.
