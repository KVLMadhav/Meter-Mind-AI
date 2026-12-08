# Day 3: Kafka outbox and aggregates

## Path of one event
HTTP 202 -> `usage_events` + `outbox_events` (one transaction) -> relay claims the row (30 s lease) ->
topic `metermind.usage.v1` -> consumer inserts `processed_events` and adds to `usage_aggregates`
(one transaction).

- Key: `tenant:customer:metric:period`, so one total's events stay ordered.
- Envelope `schemaVersion: 1`. It carries no metadata or secrets.
- Relay: 5 attempts with exponential backoff, then `DEAD`.
- Consumer: 3 attempts, then topic `metermind.usage.v1-dlt`.
- `GET /api/processing` shows unapplied work. `POST /api/processing/replay` (admin) republishes it.
- Delivery is at-least-once; processing is idempotent. It is **not** exactly-once.
- Duplicate window: published, then crashed before marking the row. The consumer ignores the second copy.
- Consumer identity is the ledger event ID, so a repaired or replayed message can never add twice.

Not tested: killing a consumer process mid-flight; several relay instances running at once.
Tests: `Day3AggregationTest`.
