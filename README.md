# Silver Lake member service

Backend-only Java 17 / Dropwizard API for ingesting synthetic Silver Lake member exports, maintaining tenant-scoped golden records, and serving care-manager workflows.

## Run locally

Requirements: JDK 17 or newer and Maven 3.9+.

```bash
mvn package
PORT=8080 java -jar target/member-service-0.1.0.jar server config.yml
```

The default database is SQLite at `./silver_lake.db`. For PostgreSQL, set `DATABASE_URL` to a JDBC URL (`jdbc:postgresql://host:5432/db`) or a `postgres://user:password@host:5432/db?sslmode=require` URL. The app uses `PORT` for its HTTP listener; locally it defaults to 8080. Dropwizard's admin listener defaults to 8081.

## API

Every data request requires `X-Tenant-ID`; all database reads and writes are tenant-scoped. In development, no API key is required. In production, set `APP_ENV=production` and `TENANT_API_KEYS` to a JSON object of tenant IDs and secrets, then send the matching secret in `X-Tenant-Key`. For example:

```bash
APP_ENV=production
TENANT_API_KEYS='{"demo-plan":"replace-with-a-long-random-secret"}'
```

Ingest requests are limited to 1,000 records. List and worklist page sizes are limited to 100.

| Method and path | Purpose |
| --- | --- |
| `GET /health/live` | Process liveness |
| `GET /health/ready` | Database readiness |
| `GET /admin/status` | Tenant aggregate counts and most recent ingest run |
| `POST /v1/ingest/members` | Ingest member records: `{ "source": "eligibility", "records": [...] }` |
| `POST /v1/ingest/claims` | Ingest claims with `claim_id`, `id`, or `claim_number` |
| `GET /v1/members/{member_key}` | Fetch one golden record |
| `GET /v1/members?page=1&page_size=25` | Paginated member list |
| `POST /v1/members/search` | Search with body `{ "q": "...", "page": 1, "page_size": 25 }` |
| `GET /v1/care-managers/{care_manager_id}/worklist` | Paginated prioritized call list |
| `POST /v1/outcomes` | Persist `{ "member_key": "...", "care_manager_id": "...", "outcome": "...", "details": {} }` |
| `GET /v1/outcomes?member_key=...` | Read recent outcomes |

Search text is sent in a POST body, not a URL. Do not put member details or PHI in URLs or logs. Application logs do not include request payloads.

## Test

Run the automated service tests:

```bash
mvn test
```

The tests use temporary SQLite databases and cover replay idempotency, tenant isolation, late-event ordering, and synthetic identity alias normalization.

To exercise the HTTP API locally, start the app in one terminal, then run these commands in another. This example uses only fictional data:

```bash
curl -i http://localhost:8080/health/live
curl -i http://localhost:8080/health/ready

curl -i -X POST http://localhost:8080/v1/ingest/members \
  -H 'Content-Type: application/json' -H 'X-Tenant-ID: demo-plan' \
  -d '{"source":"eligibility","records":[{"source_record_id":"demo-1","event_time":"2026-12-20T10:00:00Z","first_name":"Asha","last_name":"Rao","date_of_birth":"1980-01-02","risk_tier":"high","open_gaps":2,"care_manager_id":"cm-1","enrollment_status":"active"}]}'

# Repeat the same POST: expect accepted=0 and duplicates=1.
curl -i -H 'X-Tenant-ID: demo-plan' 'http://localhost:8080/admin/status'
curl -i -H 'X-Tenant-ID: demo-plan' 'http://localhost:8080/v1/care-managers/cm-1/worklist'
```

The ingest response includes `member_key`. Use it to call `GET /v1/members/{member_key}`, then POST an outcome to `/v1/outcomes` and verify it with `GET /v1/outcomes?member_key={member_key}`. A different tenant ID should not see the demo member.

## Deployment

The service is deployed at [https://silver-lake-member-service.onrender.com](https://silver-lake-member-service.onrender.com). Render health checks can use `/health/ready`; `/health/live` and `/health/ready` have both returned successful responses. The API was smoke-tested on Render for member ingest, duplicate replay, status, prioritized worklist, and outcome persistence using synthetic data.

Render builds the Dockerfile in this repository. It supplies `PORT`, so no manual `PORT` setting is needed there. For a quick smoke deployment, the app can use its default SQLite file, but Render's default filesystem is ephemeral and the data can be lost on restart or redeploy. For persistent data, provision PostgreSQL and set `DATABASE_URL`, `APP_ENV=production`, and `TENANT_API_KEYS` as Render environment variables/secrets. Do not commit secrets to this repository.

## Assumptions and known limits

- A source ID comes from `source_record_id`, `source_member_id`, `record_id`, or `id`; absent IDs use a deterministic payload hash. Identity uses explicit `member_key` where available, otherwise normalized name and DOB with a few common first-name aliases. This synthetic shortcut is not production fuzzy matching; ambiguous candidates need manual review.
- Missing event times are treated as the Unix epoch. Newer events replace the golden payload; older events are retained as source events without overwriting the golden record. Replays are keyed by tenant, source, source record ID, and event time. Claim replays use tenant, source, and claim ID.
- Worklists exclude do-not-contact and deceased members, then sort by open-gap count, risk tier, no prior contact, oldest contact, and stable key. Confirm priority rules and source field semantics with operations.
- The supplied API materials show paginated snapshots and recent claims, but no incremental member cursor or delta endpoint. Do not claim a 15-minute freshness target until a delta mechanism is confirmed. Expose the last successful ingest time and serve the most recent known golden record in the meantime.
- The first version processes bounded batches synchronously. There is no worklist UI. Search is a simple substring query and needs a dedicated index/strategy at larger scale.

## Architecture note (≤300 words)

The Dropwizard API is stateless. PostgreSQL stores tenant-scoped golden records, source events, outcomes, and ingest counters; SQLite keeps local setup simple. Every query includes tenant ID, and unique event keys make retries safe. The current version handles bounded batches synchronously to keep the initial deployment small. At 5M members per tenant, validate then enqueue batches in a durable queue partitioned by tenant, with bounded workers and backpressure. Retry transient failures with exponential backoff and jitter; route invalid records to a dead-letter store with opaque error codes. Keep idempotency keys stable across retries. PostgreSQL gives transactional updates, uniqueness, and indexed lookups with one managed store; the trade-off is that substring search and large worklists need deliberate indexing and query plans. Add tenant/member and manager/risk/gap indexes, then measure before adding read replicas or a dedicated search index. The source files only demonstrate paginated snapshots and recent claims; if the source has no incremental feed, report freshness as unmet and serve the last successful snapshot while investigating an approved delta mechanism.

## AI-use note

I used Codex to help scaffold the Dropwizard endpoints, persistence logic, tests, and documentation. I checked the implementation against the brief, ran the automated tests, and exercised ingest, replay, worklist, and outcome endpoints on the deployed service with synthetic data. I rejected an assumption that the source supports incremental member changes after checking the supplied quickstart and metadata; they show pagination and recent claims, but no delta cursor. I made and reviewed the choices for tenant scoping, event-time merge behavior, and the deployment setup.
