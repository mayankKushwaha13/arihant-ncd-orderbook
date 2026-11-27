# Arihant NCD Order Book

Java 21, Spring Boot 3.5, PostgreSQL 16. This is a JSON API; no UI is required.

## Run locally

1. Copy `.env.example` to `.env` in this directory. Replace the three application secrets with long random values before deployment.
2. Start PostgreSQL: `docker compose up -d postgres`
3. Run `NcdOrderbookApplication` from IntelliJ. The local defaults in `application.yml` are for development only. Flyway applies the schema migrations on startup.
4. Health: `GET http://localhost:8080/healthz`; readiness: `GET http://localhost:8080/readyz`.

For a fully containerized run use `docker compose up --build -d`. The app service reads secrets from `.env`.

## API

Admin endpoints require `X-Admin-Key` (local IntelliJ default: `local-admin-key-change-me`; in Compose use `ADMIN_API_KEY` from `.env`).

- `POST /clients` body: `{"client_code":"AC10023","pan":"ABCDE1234F","category":"IV"}`
- `POST /auth/token` body: `{"client_code":"AC10023"}`; use returned token as `Authorization: Bearer ...`
- `POST /issues` creates issue with `name`, `face_value_paise`, `min_units`, `series[]`, `categories[]`
- `POST /issues/{id}/applications` requires `Idempotency-Key` and body `{"lines":[{"series":"S1","units":20}]}`
- `POST /applications/{id}/withdraw` (owner only)
- `POST /issues/{id}/close` (admin)
- `GET /issues/{id}`

Applications use an all-or-nothing rule: every requested series line is accepted, or none is. Money is integer paise. PAN is HMAC-SHA256 hashed for matching and only the masked PAN is stored for display.

## Concurrency design

Application transactions acquire locks in a deterministic order: issue row (`FOR SHARE`, which excludes a concurrent close), category counter row, PAN allocation row for Category IV, series rows sorted by series code, then the issue sequence counter. The category row serializes quota decisions; series rows protect series caps; PAN row protects a shared PAN across client codes. All capacity updates and application/idempotency inserts commit in one transaction. The sequence-counter lock is held until commit, so sequence allocation follows commit order within the serialized category stream. Close updates the issue row and therefore waits for in-flight shared issue locks. Withdrawal locks the issue, application, category, PAN and sorted series rows and releases all counters in one transaction.

## Verification status

The implementation has passed the following local verification:

- **Concurrency smoke tests:** 50-way idempotency race, 10-way withdrawal race, shared-PAN concurrency, reversed multi-series lock-order race, close-versus-application race, and unknown-issue handling.
- **20,000-request burst:** 20,000 application requests, 100 accepted applications, 1,802 PAN-limit declines, 18,098 issue-closed declines, and zero 5xx/network failures.
- **Latency:** p50 195.9 ms and p99 1,055 ms in the local burst run.
- **Reconciliation:** Category IV and series availability reconciled exactly with their quotas.
- **Observability:** Prometheus metrics and structured JSON request/application logs were verified.

These results are from local Docker-based testing, not a production deployment or a guarantee of equivalent performance on other infrastructure. The deployed service must still be independently verified.

## AI usage

AI assistance was used to draft the initial implementation, schema, API wiring and documentation. The developer must review, run tests, inspect generated code and be able to explain the locking, transaction and idempotency design.


## Observability

`GET /metrics` exposes Prometheus text format. Database-backed metrics include accepted applications (including applications later withdrawn), declined attempts by reason (including idempotent replays), category and series units available, and withdrawals. HTTP request latency is exported as a Prometheus histogram by normalized route, method and status. Request and application outcome logs are JSON and include request IDs/client codes; PAN values and bearer tokens are never logged.

Decline reasons are persisted in `application_declines` by Flyway migration V3. The HTTP latency histogram is process-local and resets on restart; business counters and capacity gauges are read from PostgreSQL and survive restarts.


## 20,000-request burst test

With the app running and `ADMIN_API_KEY` present in this project's `.env`, run from the project root:

```powershell
python tools/burst_test.py
```

The script seeds Category IV client codes sharing one PAN, creates a fresh issue, fires 20,000 applications with stable idempotency keys and retries for transient failures, and closes the issue during the burst. It reports outcomes by decline reason, 5xx/network failures, p50/p99 latency, and category/series reconciliation. It does not delete or reset the database volume.

Optional smaller rehearsal:

```powershell
python tools/burst_test.py --requests 1000 --workers 100
```

The default run is the assignment-scale 20,000-request test. Run it against a local instance first; do not run multiple copies simultaneously.
