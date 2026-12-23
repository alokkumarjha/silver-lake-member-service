# Silver Lake member service

Backend-only synthetic member ingest and golden-record API for Stage 2.

## Run locally

```bash
python -m venv .venv
source .venv/bin/activate
pip install -e '.[dev]'
uvicorn silver_lake_service.main:app --reload
```

The default database is a local SQLite file. Set `DATABASE_URL` to a PostgreSQL URL for deployment. The API listens on `PORT` when deployed and defaults to 8000 locally.

## API

- `GET /health/live`, `GET /health/ready`
- `GET /admin/status` returns aggregate counts and the last ingest run only.
- `POST /v1/ingest/members` accepts `{ "source": "eligibility", "records": [...] }`.
- `POST /v1/ingest/claims` accepts a source name and claim records with `claim_id`, `id` or `claim_number`.
- `GET /v1/members/{member_key}` fetches a tenant-scoped golden member.
- `GET /v1/members?page=1&page_size=25` lists a tenant-scoped page.
- `POST /v1/members/search` searches and paginates; search terms are sent in the body, not a URL.
- `GET /v1/care-managers/{care_manager_id}/worklist` returns eligible members in priority order.
- `POST /v1/outcomes` stores a care-manager outcome; `GET /v1/outcomes` reads recent outcomes.

Every data route requires `X-Tenant-ID`. Set `TENANT_API_KEYS` to a JSON map of tenant IDs to secret keys for deployment, and send the matching key in `X-Tenant-Key`; production mode refuses requests if tenant credentials are not configured. Local development accepts the tenant header without a key. Do not put member details or PHI in URLs or logs.

## Build and deploy

```bash
docker build -t silver-lake-member-service .
docker run --rm -p 8000:8000 -e DATABASE_URL=sqlite:////tmp/silver-lake.db silver-lake-member-service
```

For a persistent deployment, use a managed PostgreSQL database and set `DATABASE_URL`, `APP_ENV=production`, and a secret `TENANT_API_KEYS` JSON map. Configure the host to send traffic to the port in `PORT`. `GET /health/ready` checks database connectivity.

## Assumptions and data issues

- Source exports provide a stable member key and source record ID where possible. The service uses deterministic synthetic fallbacks when IDs are absent; in production, fuzzy identity matches should be reviewed rather than automatically merged.
- A missing event time is treated as the Unix epoch, so a dated update supersedes it. Timestamps are normalized to UTC.
- Replays are idempotent by tenant, source, source record ID and event time. A strictly newer event replaces the current source payload; older events are retained as source events but cannot overwrite the golden row.
- The API accepts batches of at most 1,000 records. Production ingestion should add a durable queue, bounded workers, retry/backoff, and dead-letter handling before scaling to millions of records.
- Priority sorts by open-gap count, risk tier, never-contacted first, then oldest last-contact time. Confirm the exact source field semantics and risk ordering with operations.
- Call lists exclude `contact_prefs.do_not_contact` and `enrollment_status=deceased`.

## Architecture note (≤300 words)

The API is stateless; PostgreSQL stores tenant-scoped golden records, source events, outcomes and ingest-run counters. A unique key on (tenant, source, source record ID, event time) makes page replays safe. Tenant ID is required on every data route and is included in all database predicates. The first version ingests bounded batches synchronously to keep the deployment small. At 5M members per tenant, put validated batches on a durable queue, partition by tenant, and run a bounded worker pool with backpressure. Retry transient failures with exponential backoff and jitter; route poison records to a dead-letter table with opaque error codes. Keep the event key stable so retries cannot double-apply data. PostgreSQL provides transactions, uniqueness and indexed lookup/worklist queries with one managed service, at the cost of more careful indexing and horizontal read scaling than a purpose-built search store. Add indexes for tenant/member lookup, event time and manager assignment; use read replicas only after measuring. If the source lacks incremental changes, report freshness as unmet rather than disguising a full scan as a 15-minute feed.

## Tests

Install `.[dev]` and run `pytest`. Tests cover replay idempotency, tenant isolation, late event ordering and call-list eligibility/priority.

