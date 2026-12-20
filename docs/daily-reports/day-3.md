# Day 3: Kafka outbox and reliable aggregates

## Goal
Move accepted usage through Kafka and keep a fast running total per customer, metric and month,
without ever counting one event twice when Kafka delivers it more than once.

## The path of one event
```
POST /api/usage-events
   |  one PostgreSQL transaction
   v
usage_events row  +  outbox_events row (status PENDING)          -> HTTP 202 PENDING_PROCESSING
   |
   |  OutboxRelay (every 300 ms, any number of app instances)
   |  claims up to 20 due rows with a 30-second lease (FOR UPDATE SKIP LOCKED)
   v
Kafka topic metermind.usage.v1   key = tenant:customer:metric:period
   |
   |  Aggregator (consumer group metermind-aggregator)
   |  one PostgreSQL transaction:
   |     INSERT processed_events (consumer, usage_event_id)  -- already there? stop, it is a duplicate
   |     usage_aggregates.quantity += usage quantity, revision += 1
   v
GET /api/aggregates             GET /api/processing/period?...   -> ready = true
```
The outbox row is marked `PUBLISHED` only after Kafka acknowledges the send (`acks=all`). The relay only ever sees
rows from transactions that have committed, so nothing is published for a request that rolled back.

## Event envelope (schema version 1)
`schemaVersion`, `envelopeId` (unique per envelope), `externalEventId`, `usageEventId`, `tenantId`, `customerId`,
`metricId`, `periodStart`, `quantity`, `late`, `occurredAt`, `receivedAt`, `correlationId`.
It carries no metadata and no secrets.

**Kafka key** `tenantId:customerId:metricId:periodStart`. Kafka keeps order within a key, so all events of one
running total go to one partition in order. Different totals spread over the 3 partitions.

## Tables
| Table | Purpose |
|---|---|
| `outbox_events` | Work still to publish: `status` (PENDING, PUBLISHED, DEAD), `attempts`, `last_error`, `next_attempt_at`, `claim_owner`, `claim_expires_at`, `published_at` |
| `processed_events` | "Consumer X already applied usage event Y". Primary key `(consumer, usage_event_id)` |
| `usage_aggregates` | Running total per tenant, customer, metric and month, with a `revision` that goes up on every change |

The consumer's duplicate check uses the ledger's `usage_event_id`, not the envelope ID. That is deliberate: if a
message is replayed or republished with a new envelope, it still points at the same ledger row, so it can never add twice.
The quantity added is read from the ledger row, not from the message.

## Retries, dead letters and replay
| Where | Policy | After that |
|---|---|---|
| Relay to Kafka | 5 attempts, waiting 2, 4, 8, 16 seconds between them | row becomes `DEAD` |
| Consumer | 3 attempts, 1 second apart | message goes to topic `metermind.usage.v1-dlt` |
| A relay instance crashes holding a lease | the lease runs out after 30 seconds | another instance claims the row |

To see stuck work: `GET /api/processing` (whole tenant: pending, retrying, dead, published but not applied) or
`GET /api/processing/period?customerId=...&metricId=...&periodStart=2026-12-01` (one billing period).
To retry it: `POST /api/processing/replay` (TENANT_ADMIN). Replaying is always safe because of the processed marker.

**A period is ready** only when every non-late usage event of it has a processed marker. Pending, leased, retrying
and dead rows all keep `ready = false`, and Day 5 refuses to draft the invoice (`409 PROCESSING_INCOMPLETE`).

**The duplicate window we cannot remove:** if the relay publishes to Kafka and crashes before marking the row
`PUBLISHED`, the row is published again later. The consumer sees the processed marker and ignores the second copy.
So this is **at-least-once delivery plus idempotent processing**, not exactly-once across Kafka and PostgreSQL.

## Metrics (no tenant or customer labels)
`metermind_outbox_pending`, `metermind_outbox_oldest_pending_seconds`, `metermind_outbox_dead`,
`metermind_outbox_publish_failures_total`, `metermind_consumer_failures_total`, `metermind_consumer_duplicates_total`,
`metermind_processing_unprocessed`, `metermind_processing_lag_seconds` (age of the oldest event not yet aggregated).
All at `GET /actuator/prometheus`.

## Words explained
- **Kafka topic:** a named stream of records. Producers write to it, consumers read from it.
- **Partition:** a topic is split into partitions; order is kept inside one partition. The key picks the partition.
- **Producer / consumer:** the relay is our producer; the aggregator is our consumer.
- **Consumer group:** consumers sharing one group split the partitions, so each record is handled by one member.
- **Outbox:** a table row written in the same transaction as the business data, so the event cannot be forgotten
  even if Kafka is down at that moment.
- **Lease:** a claim on a row that runs out by itself, so a crashed instance cannot hold work forever.
- **Redelivery:** Kafka giving a record again because it is not sure it was handled. Normal, and must be harmless.
- **Dead-letter queue:** where a record goes after it keeps failing, so an operator can look at it and replay it.
- **Idempotency:** doing the same thing twice has the same result as doing it once.

## Commands run (20 Dec 2026, local)
Java 21, PostgreSQL 16, Redis 7 and Kafka 4.1.0 (KRaft mode, one broker) running for real.
```sh
TEST_DB_URL=jdbc:postgresql://localhost:5432/metermind_test mvn -B verify
# Day3AggregationTest: Tests run: 7, Failures: 0, Errors: 0, Skipped: 0
```
Observed on a local app after submitting the 12,000-unit event from the Day 2 report:
```
GET /api/aggregates -> [{"customerId":"921ca3d1-...","metricId":"b195f1f0-...","periodStart":"2026-12-01T00:00:00.000Z",
                         "quantity":12000,"revision":1,...}]
```

## Acceptance checks
| Check | Test | Result |
|---|---|---|
| Usage travels HTTP, outbox, Kafka, processed marker, aggregate; total equals the ledger (7 + 5 = 12) | `sumsQuantitiesThroughKafkaAndIgnoresRedelivery` | PASS |
| The same Kafka message delivered again does not add again | `sumsQuantitiesThroughKafkaAndIgnoresRedelivery` | PASS |
| The aggregate sums quantities, not rows (an event of 999,983 units adds 999,983) | `failedUpdateRollsBackTheProcessedMarker` | PASS |
| A failed aggregate update rolls back the processed marker too, and a replay then succeeds | `failedUpdateRollsBackTheProcessedMarker` | PASS |
| Broker unreachable: attempts recorded, row becomes DEAD, visible in `/api/processing`, replay recovers it; an expired lease of a dead instance is taken over | `unreachableBrokerRetriesThenMarksDeadAndExpiredLeaseIsRecovered` | PASS |
| Two extra relays running at the same time as the app's own: 30 rows, each claimed once (max attempts 1), aggregate 465 | `twoRelaysRunningTogetherClaimEachRowOnce` | PASS |
| A period is not ready while one event waits, and becomes ready when the aggregate catches up | `periodIsNotReadyWhileAnEventIsStillWaiting` | PASS |
| Another tenant sees none of our aggregates or period status | `otherTenantSeesNoAggregate`, `periodIsNotReadyWhileAnEventIsStillWaiting` | PASS |
| The operational metrics are exposed, without tenant or customer labels | `operationalMetricsAreExposed` | PASS |
| Killing the consumer process right after its database commit | | NOT TESTED (covered in logic by the redelivery test, but no process was killed) |
| Several separate application processes (not just several relays in one process) | | NOT TESTED |

## Limitations
- One Kafka broker in tests; no broker failover was tried.
- Consumer dead letters are written to the `-dlt` topic, but there is no API to read that topic; replay works from the outbox table.

## Read first
1. `src/main/java/ai/metermind/events/OutboxRelay.java`
2. `src/main/java/ai/metermind/events/Aggregator.java`
3. `src/test/java/ai/metermind/Day3AggregationTest.java`
