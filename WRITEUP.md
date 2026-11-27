# NCD Public Issue Order Book — Technical Write-up

## 1. Atomic acceptance and capacity protection

An application can contain multiple series, but it is accepted or declined as one transaction. Money is represented in integer paise, and application quantities are stored as integer units.

The database is the source of truth for capacity. The application transaction locks the issue row in shared mode to prevent a close from crossing an in-flight application. It then obtains the relevant capacity locks in a deterministic order: category counter, the Category IV PAN allocation row when applicable, and series rows sorted by series code. The issue sequence counter is also updated transactionally. Sorting series locks makes the lock order independent of the order in which the investor supplied the lines.

The category counter serializes competing applications drawing from the same category quota. Series-row locks protect each series cap. For Category IV, a PAN allocation row shared across client codes protects the ₹10 lakh per-PAN limit. Capacity checks, reservation updates, sequence allocation, application rows, and idempotency data are committed together. If any line fails a check, the transaction rolls back, so a multi-series application cannot be partially accepted.

This design favours correctness over maximum write parallelism: requests competing for the same category counter are serialized at that counter. Requests in different categories can make progress independently, subject to shared issue, PAN, and series locks.

## 2. Idempotency

The API requires an `Idempotency-Key` for application submission. The key is stored with the application/idempotency record and is scoped to the client code and issue. A database uniqueness constraint prevents two concurrent requests with the same scoped key from creating two accepted applications.

For a retry with the same key and same request body, the service returns the original result as an idempotent replay. If the key is reused with a different body, the request is rejected with `409 idempotency_conflict`. The idempotency record is committed in the same transaction as the accepted application, so a failed transaction does not leave a successful-looking key behind.

Keys are retained in the database; this implementation does not apply a time-based expiry policy. This avoids a retry becoming a new application merely because a short cache TTL elapsed. Any future retention/archival policy must preserve uniqueness for the full period in which clients may retry.

## 3. Close and withdrawal races

Closing an issue takes an exclusive lock on the issue row. Application and withdrawal transactions first take a shared lock on that same row and verify that the issue is open. Therefore, close waits for transactions already holding the shared lock; once close commits, later application and withdrawal attempts observe the closed status and are rejected.

Withdrawal is transactional and locks the issue, application, category counter, applicable PAN allocation, and series rows in the same deterministic order used by the write paths. The application status transition ensures that only one concurrent withdrawal can release capacity. The status change and capacity release commit together, preventing duplicate withdrawals from returning units twice or available capacity from exceeding the original quota/cap.

## 4. Hot-row throughput and scaling

The category counter is the principal hot row for applications in one category. It is the deliberate serialization point that prevents concurrent transactions from overselling the category quota. The PAN allocation row and popular series rows can also become hot under concentrated demand.

A safe next step for higher throughput would be to measure lock wait time and transaction duration first, then reduce work performed while holding locks and ensure supporting indexes keep transactions short. If one category counter becomes the bottleneck, capacity could be partitioned into bounded reservation buckets, but only if a separate invariant guarantees that the sum of bucket reservations never exceeds the category quota. Simply removing the lock or using eventually consistent counters would sacrifice correctness and is not acceptable for order acceptance.

## 5. Downstream exchange upload failure

The exchange bidding-platform upload is a downstream side effect and should not be performed as an unprotected network call inside the acceptance transaction. In production, the acceptance transaction should also insert an outbox event containing the accepted application ID and immutable payload/version. A separate worker would deliver pending events, retry transient failures with backoff, and use a stable event/idempotency identifier at the exchange boundary.

The event should move through explicit states such as pending, delivered, and terminal-failure, with attempt count and last error recorded. Alerting and an operational replay/dead-letter process are required. The application remains accepted in the order book while delivery is pending; the system must not silently lose the obligation to submit it. This outbox workflow is a design recommendation, not functionality claimed as implemented in this assignment.

## 6. Consistency versus availability

For application acceptance, the service chooses consistency over availability. If the database is unreachable, the service must fail closed rather than accept based on stale or in-memory capacity. This prevents over-allotment during a database failover or network partition. Readiness checks database connectivity so an instance that cannot reach its database is not considered ready.

During a database failover, requests may temporarily fail and clients should retry using the same idempotency key. Once the database is available, the persisted idempotency record lets the service return the original outcome rather than create a duplicate. This trades short-term availability for the correctness of financial capacity accounting.

## 7. Observability and operational signals

The service exposes liveness at `/healthz`, database-aware readiness at `/readyz`, and Prometheus metrics at `/metrics`. Custom metrics include accepted and declined application counters, category and series availability gauges, withdrawal counters, and an HTTP request-latency histogram labelled by route and status. Structured JSON logs include a request ID, client code, outcome, and request metadata; full PAN values and bearer tokens must not be logged.

On issue day, alerts should cover elevated 5xx rates, readiness failures, rising p95/p99 latency, database connection-pool exhaustion, long lock waits, unexpected decline-reason spikes, and reconciliation mismatches between configured capacity, accepted units, and available units. A sustained increase in `category_exhausted`, `series_exhausted`, or `pan_limit_exceeded` can be legitimate demand, but should be visible and distinguishable from infrastructure errors.

## 8. Verification

The implementation was exercised locally with targeted concurrency checks, including a 50-way idempotency race, 10-way withdrawal race, shared-PAN concurrency, reversed multi-series lock-order requests, and close-versus-apply behaviour. The local 20,000-request burst run completed with zero 5xx/network failures and reconciled category and series capacity.

The deployed service passed health, readiness, and metrics checks. A 1,000-request burst against the live Render deployment reported 100 accepted applications, 897 `issue_closed` declines, 3 `pan_limit_exceeded` declines, zero 5xx/network failures, and successful category and series reconciliation. The live run's measured p50 was 792.9 ms and p99 was 4,601.7 ms. These are results from one test run, not a production capacity guarantee. The 20,000-request result was local, not a live Render test.

## 9. AI usage and next steps

AI assistance was used to help draft and implement parts of the application, database/API wiring, test scripts, deployment configuration, and documentation. I directed the required behaviour and constraints, ran the local and deployed verification commands, inspected their results, and made the deployment and submission decisions. I am responsible for reviewing and explaining the implementation and its trade-offs.

Next steps for a production system would include a durable outbox integration with the exchange platform, stronger automated integration tests against real PostgreSQL concurrency, database backup/restore and failover exercises, lock-wait and query-plan profiling under representative load, and an explicit operational runbook for issue opening, closing, reconciliation, and downstream replay.
