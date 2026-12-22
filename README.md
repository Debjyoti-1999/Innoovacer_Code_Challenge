# Care-gap golden record service (Java 21 / Spring Boot 3)
You can run in your local using the docker compose/Dockerfile (both works).Docker-compose sets up a Postgres database. When seting up using only the  Dockerfile, in-memory H2 DB is used. The in-memory data will be removed once the application restarts.

Currently, out application is deployed using only Dockerfile (hence uses in-memory H2 db) at Render.com, since it doesnot support DockerCompose file setup.

## Run using compose
```bash
docker compose up --build            # http://localhost:8080

# or locally (H2 in memory)
SEED_ON_START=true mvn spring-boot:run
mvn test
```
Env: `JDBC_URL`, `DB_USER`, `DB_PASSWORD`, `DB_POOL`, `DEFAULT_TENANT` (default `sierra-vista-pa-aco`), `DATA_DIR`, `SEED_ON_START`, `MEASUREMENT_YEAR` (2026), `PORT`.
Tenant comes from the `X-Tenant-ID` header (if not then falls back to `DEFAULT_TENANT`). Every table and query is tenant-scoped.


## Working CURLs (replace `$URL`)
## Sample requests

Base URL (use `http://localhost:8080` when running locally):

```powershell
$URL = "https://innoovacer-code-challenge-1.onrender.com"
```

> **Windows PowerShell:** use `curl.exe`, not `curl` (which is an alias for `Invoke-WebRequest`).
> The first request on Render's free tier can take 30–60 s while the service wakes up.
> All requests use the default tenant. To use another, add `-H "X-Tenant-ID: <tenant>"` to every request.

### 1. Health and status

```powershell
curl.exe -s "$URL/healthz"          # liveness: {"status":"ok"}
curl.exe -s "$URL/readyz"           # readiness (checks the database): {"status":"ready"}
curl.exe -s "$URL/admin/status"     # counts, claims by status, last ingest (JSON)
```

Status page for browsers: `$URL/admin`

```powershell
Start-Process "$URL/admin"          # Windows; macOS: open "$URL/admin"
```

### 2. Load the sample files (members first, then claims)

Run from the folder containing the files (`data/`):

```powershell
$J = "Content-Type: application/json"
curl.exe -s -X POST "$URL/v1/ingest/members" -H $J -d "@members_page_1.json"
curl.exe -s -X POST "$URL/v1/ingest/members" -H $J -d "@members_page_2.json"
curl.exe -s -X POST "$URL/v1/ingest/claims"  -H $J -d "@recent_claims.json"
```

Expected: `inserted: 50` per members page and `new_payloads: 8` for claims.
Re-sending a file is safe: the response shows `new_payloads: 0` and `duplicates: N`, and nothing changes.

### 3. Add a single member

Save this as `new_member.json`:

```json
{
  "snapshot_date": "2026-12-21",
  "page": 1,
  "total_pages": 1,
  "data": [
    {
      "member_id": "SYN-M-900001",
      "first_name": "Asha",
      "last_name": "Verma",
      "sex": "F",
      "birth_year": 1958,
      "preferred_language": "en",
      "phone": "(504) 555-0142",
      "care_manager": "Dube N.",
      "risk_level": "High",
      "open_gaps": ["EED", "COL-E"],
      "last_contact_at": null,
      "last_contact_outcome": null,
      "contact_prefs": { "phone": true, "sms": false, "do_not_contact": false },
      "deceased_date": null
    }
  ]
}
```

```powershell
curl.exe -s -X POST "$URL/v1/ingest/members" -H $J -d "@new_member.json"
```

Expected: `received: 1`, `new_payloads: 1`, `inserted: 1`.

### 4. Read APIs

```powershell
curl.exe -s "$URL/v1/members/SYN-M-900001"                          # consolidated member view
curl.exe -s "$URL/v1/members?care_manager=engstrom"                 # search (case/accent-insensitive, partial)
curl.exe -s "$URL/v1/care-managers"                                 # list care managers
curl.exe -s "$URL/v1/care-managers/Dube%20N./worklist?limit=10"     # ranked call list for one care manager
```

### 5. Behaviour checks

```powershell
# Idempotency: repeat any ingest request -> "new_payloads": 0, "duplicates": N
curl.exe -s -X POST "$URL/v1/ingest/members" -H $J -d "@new_member.json"

# Tenant isolation: the same member in another tenant -> 404
curl.exe -s -o NUL -w "%{http_code}`n" "$URL/v1/members/SYN-M-900001" -H "X-Tenant-ID: other-tenant"

# Gap closed by a claim: COL-E should appear under care_gaps.closed_by_claims
curl.exe -s "$URL/v1/members/SYN-M-904989"
```

<details>
<summary>Bash equivalents</summary>

```bash
URL='https://innoovacer-code-challenge.onrender.com'
curl -s "$URL/healthz"
curl -s -X POST "$URL/v1/ingest/members" -H 'Content-Type: application/json' -d @members_page_1.json
curl -s -X POST "$URL/v1/ingest/claims"  -H 'Content-Type: application/json' -d @recent_claims.json
curl -s "$URL/v1/members/SYN-M-900001"
open "$URL/admin"   # macOS; Linux: xdg-open
```
</details>

## Design and Assumptions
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


