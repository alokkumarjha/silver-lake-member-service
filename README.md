# Silver Lake member service

Backend-only Java 17 / Dropwizard service for ingesting synthetic Silver Lake exports, maintaining tenant-scoped golden member records, and serving care-manager APIs.

## Run locally

```bash
mvn -DskipTests package
java -jar target/member-service-0.1.0.jar server config.yml
```

The default database is `./silver_lake.db` (SQLite). Set `DATABASE_URL` to a PostgreSQL JDBC URL or `postgres://user:password@host:5432/database?sslmode=require` for deployment. Set `PORT` for the application listener. The admin listener defaults to 8081.

## API

All data routes require `X-Tenant-ID`. For production, configure `APP_ENV=production` and `TENANT_API_KEYS` as a JSON object mapping tenant IDs to secrets; send each secret in `X-Tenant-Key`. Local development can omit keys. Requests are bounded to 1,000 records and pages to 100 rows.

- `GET /health/live`, `GET /health/ready`
- `GET /admin/status` returns aggregate counts and last ingest run.
- `POST /v1/ingest/members` accepts `{ "source": "eligibility", "records": [...] }`.
- `POST /v1/ingest/claims` accepts claim records with `claim_id`, `id` or `claim_number`.
- `GET /v1/members/{member_key}` and `GET /v1/members?page=1&page_size=25`
- `POST /v1/members/search` accepts `{ "q": "...", "page": 1, "page_size": 25 }`; search values stay out of URLs.
- `GET /v1/care-managers/{care_manager_id}/worklist?page=1&page_size=25`
- `POST /v1/outcomes` persists `{ "member_key": "...", "care_manager_id": "...", "outcome": "...", "details": {} }`; `GET /v1/outcomes` reads recent outcomes.

## Build and deploy

```bash
docker build -t silver-lake-member-service .
docker run --rm -p 8080:8080 -e DATABASE_URL=jdbc:sqlite:/tmp/silver-lake.db silver-lake-member-service
```

Use a managed PostgreSQL database for persistent deployment, and set `DATABASE_URL`, `APP_ENV=production`, and `TENANT_API_KEYS` through the host's secret manager. Configure the host to route its assigned `PORT` to the app. `/health/ready` checks database connectivity. Do not place member details in URLs or logs; application logs contain no request payloads.

## Assumptions and data issues

- A source record ID is taken from `source_record_id`, `source_member_id`, `record_id`, or `id`; if absent, a deterministic payload hash is used. Identity uses an explicit `member_key` when present, otherwise normalized name and DOB. A few common first-name aliases are normalized. This is a synthetic-data shortcut, not safe production fuzzy matching; ambiguous identity matches need a review queue.
- A missing event time is treated as the Unix epoch. The newest event replaces the golden payload; older events remain in the source-event history but cannot overwrite it. Exact source event semantics and tie-breaking should be confirmed with the API owner.
- Replays are idempotent by tenant, source, record ID, and event time. Claim replay keys are tenant, source, and claim ID.
- Worklists exclude do-not-contact and deceased members, then sort by open gap count, risk tier, no prior contact, oldest contact, and stable key. Confirm the business priority order and source field meanings with operations.
- Incremental source changes are not documented in the supplied API files. Do not promise a 15-minute freshness target until a change cursor, delta endpoint, or webhook is confirmed; until then, expose last successful ingest time and serve the latest known golden record.

## Architecture note (≤300 words)

The Dropwizard API is stateless. PostgreSQL stores tenant-scoped golden records, source events, outcomes, and ingest counters; SQLite keeps local setup simple. Every query includes tenant ID, and unique event keys make retries safe. The current version handles bounded batches synchronously to keep the initial deployment small. At 5M members per tenant, validate then enqueue batches in a durable queue partitioned by tenant, with bounded workers and backpressure. Retry transient failures with exponential backoff and jitter; route invalid records to a dead-letter store with opaque error codes. Keep idempotency keys stable across retries. PostgreSQL gives transactional updates, uniqueness, and indexed lookups with one managed store; the trade-off is that substring search and large worklists need deliberate indexing and query plans. Add tenant/member and manager/risk/gap indexes, then measure before adding read replicas or a dedicated search index. The source files only demonstrate paginated snapshots and recent claims; if the source has no incremental feed, report freshness as unmet and serve the last successful snapshot while investigating an approved delta mechanism.

## Tests

`mvn test` runs tests for idempotent replay, tenant isolation, late-event ordering, and alias identity normalization.
