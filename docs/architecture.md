# Architecture notes

## Atomicity

PostgreSQL is the system of record. Category quota, series caps, PAN exposure, application rows, application lines and idempotency response are updated in one transaction. A rollback restores all counters if any validation or insert fails.

## Lock order

1. Issue row `FOR SHARE`: application/withdrawal cannot cross the close transaction's exclusive update.
2. Category counter row `FOR UPDATE`.
3. Category IV PAN allocation row `FOR UPDATE`.
4. All requested series rows `FOR UPDATE` in lexicographic code order.
5. Sequence counter row `FOR UPDATE` immediately before assigning the sequence.

The stable series ordering avoids deadlocks when clients submit the same series in different body orders. The category counter is intentionally a hot row: correctness is preferred over a more complex sharded allocator for this assignment.

## Idempotency

The key is unique per `(issue_id, client_code, idempotency_key)`. The canonicalized sorted line list is SHA-256 hashed. Same key and same body returns the stored response; same key and different body returns 409. The idempotency row is committed with the application, so a declined/rolled-back request does not reserve the key.

## Close and withdraw

Close updates the issue row. It waits for transactions holding the shared issue lock. New applications and withdrawals then observe `CLOSED`. Withdrawal changes status and decrements category, series and PAN counters in one transaction; row locking makes concurrent duplicate withdrawals exactly-once.

## Partial fill

All-or-nothing: no line is accepted unless the full requested multi-series application fits category quota, each series cap and the PAN limit.

## Production extension

Exchange submission should use a transactional outbox: persist the accepted application and an outbox event in the same database transaction; a retrying worker uploads asynchronously and records delivery state. This avoids losing an accepted order when the exchange is unavailable. Under database failover/partition, fail closed (503/4xx as appropriate) rather than accept without durable state.
