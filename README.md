# Care-gap golden record service (Java 21 / Spring Boot 3)

Spring Boot + JdbcTemplate. PostgreSQL in production (compose / `JDBC_URL`), in-memory H2 (PostgreSQL mode) for local runs and tests.
Layout: `domain/Merge.java` (pure rules, no framework), `store/Repo.java` (all SQL), `service/` (ingest, queries), `web/` (API, logging, seeding).

## Run
```bash
# Postgres via compose (seeds ./data on first start)
docker compose up --build            # http://localhost:8080

# or locally (H2 in memory)
SEED_ON_START=true mvn spring-boot:run
mvn test
```
Env: `JDBC_URL`, `DB_USER`, `DB_PASSWORD`, `DB_POOL`, `DEFAULT_TENANT` (default `sierra-vista-pa-aco`), `DATA_DIR`, `SEED_ON_START`, `MEASUREMENT_YEAR` (2026), `PORT`.
Tenant comes from the `X-Tenant-ID` header (falls back to `DEFAULT_TENANT`). Every table and query is tenant-scoped.

**Verification status:** `domain/` was compiled and its rules exercised with `javac` (21 checks passed). The Spring/JDBC layer and the
JUnit/Spring tests could not be built in the authoring sandbox (no Maven Central access), so run `mvn test` first and fix any compile or
H2-dialect issue it reports. The same design was built and tested (15 tests passing) in a Python version.

## Sample requests (replace `$URL`)
```bash
curl $URL/healthz ; curl $URL/readyz
curl $URL/v1/members/SYN-M-904989                      # consolidated view; COL-E closed by claim
curl "$URL/v1/members?care_manager=engstrom"           # case/diacritic-insensitive, partial
curl "$URL/v1/care-managers/Dube%20N./worklist?limit=10"
curl $URL/v1/care-managers                              # list names
curl $URL/admin/status ; open $URL/admin                # counts, last ingest
curl -X POST $URL/v1/ingest/members -H 'content-type: application/json' -d @data/members_page_1.json   # replay-safe
curl -X POST $URL/v1/ingest/claims  -H 'content-type: application/json' -d @data/recent_claims.json
curl $URL/v1/members/SYN-M-904989 -H 'X-Tenant-ID: other-tenant'   # 404: tenant isolation
```

## Design (from the kickoff contract)
- **Idempotency:** every record lands in `ingest_records` with key `source:member_id:sha256(canonical_payload)`
  (sorted keys, sorted gap list, trimmed strings), unique per tenant. Batched `INSERT .. ON CONFLICT DO NOTHING RETURNING`;
  only new keys proceed to merge. Replays change nothing (tested on the real files, incl. a snapshot of every column).
- **Merge:** latest event timestamp wins (member = page `snapshot_date`, claim = `received_date`). Older payload = ignored (`stale`).
  Same timestamp, different payload = existing kept, `conflicting_payload_same_timestamp` warning. `deceased_date` is never
  silently dropped by a newer snapshot (flagged instead).
- **Gap closure** (`Merge.evaluateClaim`) closes a gap only if: claim member exists; `note == closes_gap`; code is a tracked
  measure (BCS-E, EED, COL-E); `service_date` is in the measurement year (2026) and not after `received_date`; the gap is open
  in the snapshot; and the claim arrived after the snapshot (otherwise the snapshot should already reflect it, so keep open + flag).
  Else: `informational` (FLU etc.), `redundant`, `review` (gap stays open, warning on member) or `orphan`. Status is recomputed from
  stored claims + member on every change, so arrival order doesn't matter and replays can't resurrect closed gaps.
- **Read model:** `members` row = golden record + denormalised summary (effective gaps, suppression, contactable, warnings).
- **Worklist** (`GET /v1/care-managers/{name}/worklist`): excludes deceased, `do_not_contact`, no open gaps, no permitted channel,
  invalid phone or last outcome `wrong_number` (those are returned separately under `needs_data_fix`). Order: risk (Very High > High >
  Moderate > Low), then more open gaps, then longest since last contact (never contacted first), then member_id.

## Assumptions (please confirm)
1. **The worklist priority rule above is my assumption** — it was not in the kickoff text I was given. It lives in one SQL `ORDER BY`.
2. `do_not_contact: true` overrides channel flags (4 members have `do_not_contact` plus a true channel flag).
3. Measurement period = calendar 2026. Evidence criteria = the claim `note` only; the feed has no status/place-of-service fields.
4. Care-manager search is normalised (NFKD, casefold); worklist accepts exact or a unique partial name.
5. Identical claim payloads are treated as one claim (the feed has no claim id).
6. Tenant = this ACO; the exports carry no tenant field.

## Data issues found
- `members_page_3.json` was not provided (metadata says `total_pages: 3`): only 100 of up to 150 members loaded.
- Invalid phones: `''`, `5550100`, `000-000-0000`, `N/A`. 19 members have last outcome `wrong_number`; 20 never contacted.
- 4 members: `do_not_contact: true` yet a channel flag is true. 1 deceased member (`SYN-M-731852`) still has open gaps and prior contact.
- Claims feed: 4 `closes_gap` claims for members whose snapshot still shows the gap open (applied); 4 FLU claims are informational
  (FLU is not a tracked gap). Some FLU claims are received weeks after service.
- BCS-E gaps on members recorded as `M` (and first names that don't match sex) — probably synthetic; flagged, not altered.
- `Engström K.` has a diacritic, so search normalises.

## Architecture note: 5M records per tenant
Put an ingestion queue (SQS/Kafka, partitioned by `tenant_id + member_id` so one member's events stay ordered) in front of stateless
workers. Producers/pages enqueue; workers batch 1–5k rows into the idempotent `ON CONFLICT DO NOTHING` landing insert, then merge and
recompute the summary in the same transaction. Backpressure: bounded queue depth, per-tenant concurrency caps and a bounded
connection pool (PgBouncer); the API returns 429/Retry-After and workers pause on DB latency. Retries use exponential backoff with
jitter; this is safe because every write is idempotent. After N failures, or on schema-invalid rows, the message goes to a dead-letter
queue with the payload and error, plus an alert and a replay tool. Reads hit only the denormalised `members` row via the
`(tenant_id, member_id)` primary key and the `(tenant_id, care_manager_norm, …)` worklist index, so p95 stays low; partition
`ingest_records` by tenant/time and archive old raw rows. **What Postgres gives up:** horizontal write scaling and cheap full-text/
analytics (a single primary caps write throughput; heavy cross-member analytics need a replica or warehouse), and the denormalised
summary trades extra write work and possible staleness for read speed. Not load-tested here.

## AI-usage note
TODO (author to complete, <=150 words): Claude (Anthropic) generated the initial scaffold, merge/gap-closure rules, tests and README
draft, and profiled the sample data. Add: one AI output YOU rejected and how you noticed, and what you did yourself.

## Cut list
Auth/JWT; Postgres not run in this sandbox (the same SQLAlchemy code runs on SQLite in tests; run compose once to confirm);
real queue and workers (synchronous API ingest here); load test; audit history/replay UI (raw payloads are kept, so replay is
possible); field-level merge; cooldown windows; claim-id based dedup; rate limiting; metrics/tracing.
