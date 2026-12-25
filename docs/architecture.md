# Architecture (matches the code as of 25 Dec 2026)

Everything drawn here exists in the code. Ideas for a production version are listed separately at the end.

```mermaid
flowchart LR
  Web[React dashboard] -->|/api via nginx| API[Spring Boot API]
  API --> PG[(PostgreSQL: ledger, outbox, aggregates, reservations, invoices, webhook deliveries)]
  API --> Redis[(Redis: live quota counter)]
  API -- outbox relay --> Kafka[(Kafka topic metermind.usage.v1)]
  Kafka -- aggregator --> API
  API -- delivery job, HMAC signed --> Receiver[Webhook receiver]
  API -- evidence only, service token --> AI[FastAPI explainer, fake provider by default]
  Prom[Prometheus] -->|/actuator/prometheus| API
  Grafana --> Prom
```

## Main entities
```mermaid
erDiagram
  TENANT ||--o{ MEMBERSHIP : has
  USER ||--o{ MEMBERSHIP : has
  TENANT ||--o{ CUSTOMER_ACCOUNT : owns
  TENANT ||--o{ API_KEY : issues
  TENANT ||--o{ METRIC_DEFINITION : defines
  METRIC_DEFINITION ||--o{ PLAN_VERSION : priced_by
  PLAN_VERSION ||--o{ PRICING_TIER : contains
  CUSTOMER_ACCOUNT ||--o{ SUBSCRIPTION : has
  PLAN_VERSION ||--o{ SUBSCRIPTION : prices
  SUBSCRIPTION ||--o{ USAGE_EVENT : covers
  USAGE_EVENT ||--|| OUTBOX_EVENT : emits
  USAGE_EVENT ||--o| PROCESSED_EVENT : applied_as
  CUSTOMER_ACCOUNT ||--o{ USAGE_AGGREGATE : totals
  CUSTOMER_ACCOUNT ||--o{ QUOTA_LIMIT : limited_by
  QUOTA_LIMIT ||--o{ RESERVATION : allows
  RESERVATION ||--o| USAGE_EVENT : committed_as
  QUOTA_LIMIT ||--o{ QUOTA_RECOVERY_QUEUE : may_need_rebuild
  CUSTOMER_ACCOUNT ||--o{ INVOICE : billed
  INVOICE ||--o{ INVOICE_LINE : contains
  INVOICE ||--o{ RECONCILIATION_RUN : checked_by
  RECONCILIATION_RUN ||--o{ RECONCILIATION_FINDING : records
  INVOICE ||--o{ AGGREGATE_REPAIR : repaired_by
  INVOICE ||--o{ INVOICE : adjusted_by
  TENANT ||--o{ WEBHOOK_TARGET : configures
  WEBHOOK_TARGET ||--o{ WEBHOOK_DELIVERY : receives
  INVOICE ||--o{ WEBHOOK_DELIVERY : announced_by
  WEBHOOK_DELIVERY ||--o{ WEBHOOK_ATTEMPT : tried_as
```

## Usage event
```mermaid
sequenceDiagram
  Client->>API: POST /api/usage-events
  API->>PostgreSQL: begin, shared lock on the quota scope, usage row + outbox row
  API->>Redis: add quantity to the quota counter if the customer has a quota (or queue a rebuild)
  API->>PostgreSQL: commit
  API-->>Client: 202 PENDING_PROCESSING
  Relay->>PostgreSQL: claim up to 200 due outbox rows (30 s lease, SKIP LOCKED)
  Relay->>Kafka: publish the batch (key tenant:customer:metric:period)
  Relay->>PostgreSQL: mark PUBLISHED the rows the broker acknowledged
  Kafka->>Aggregator: deliver (maybe twice)
  Aggregator->>PostgreSQL: processed marker + aggregate total (one transaction)
```

Redis is counted before PostgreSQL commits on purpose. A crash between the two leaves the counter too high, which
refuses too much and is fixed by a rebuild. The other order leaves it too low, which approves too much, and nothing
would notice. [The crash drill](performance/results.md) shows both.

## Money and rounding
Unit prices have up to 6 decimals and tier subtotals are exact: BigDecimal in Java, numeric in PostgreSQL, never double.
Only the final total is rounded, once, HALF_UP to 2 decimals, and the invoice stores the scale and rounding mode it used.
An adjustment is the rounded price of all usage minus what was already billed, so original plus adjustments always equals one bill for everything.

## Quota reservation
```mermaid
stateDiagram-v2
  [*] --> HELD: Lua script finds room
  [*] --> DENIED: over the limit (429)
  HELD --> COMMITTED: commit before expiresAt (one usage event)
  HELD --> RELEASED: release
  HELD --> EXPIRED: sweeper after expiresAt
  note right of HELD
    Redis unreachable, counter missing or scope in quota_recovery_queue:
    no reservation, 503 QUOTA_UNAVAILABLE, rebuild from PostgreSQL
  end note
```
Reserve, commit and direct usage hold a shared PostgreSQL advisory lock on the customer, metric and month until they
commit. A rebuild takes the same lock exclusively, so it never reads half of a change. This also works across instances.

## Login limit and stored secrets
| What | How it is kept | Why |
|---|---|---|
| Passwords | bcrypt | slow to guess |
| Access tokens, refresh tokens, ingestion keys | SHA-256 hash | random and only ever compared |
| Webhook signing secrets | AES-256-GCM, key in `WEBHOOK_SECRET_KEY`, target ID authenticated | the original is needed to sign |
| Failed logins | Redis counter per tenant and email (hashed), 10 in 5 minutes, then `429` | shared by all instances |

If Redis is down, logins continue without the limit (fail open), while quotas refuse (fail closed). A wrong quota answer
costs money; refusing logins would lock everyone out during an outage.

## Invoice finalization
```mermaid
stateDiagram-v2
  [*] --> DRAFT: close period (all eligible usage processed)
  DRAFT --> RECONCILING: reconcile
  BLOCKED --> RECONCILING: reconcile
  READY_TO_FINALIZE --> RECONCILING: reconcile
  RECONCILING --> BLOCKED: a BLOCK check failed
  RECONCILING --> READY_TO_FINALIZE: all BLOCK checks passed
  BLOCKED --> DRAFT: repair aggregate
  READY_TO_FINALIZE --> DRAFT: evidence changed (409 stale)
  READY_TO_FINALIZE --> FINALIZED: checks rerun and pass in the same transaction
  FINALIZED --> [*]: immutable; late usage becomes a linked ADJUSTMENT
```

## Webhook delivery
```mermaid
sequenceDiagram
  API->>PostgreSQL: finalize invoice + webhook_deliveries row (one transaction)
  DeliveryJob->>PostgreSQL: claim due delivery (60 s lease)
  DeliveryJob->>DeliveryJob: check URL again (https, public address), decrypt the signing secret
  DeliveryJob->>Receiver: POST, X-MeterMind-Signature v1 HMAC, X-Correlation-ID
  Receiver-->>DeliveryJob: 2xx, or anything else = retry with backoff (5 attempts)
  DeliveryJob->>PostgreSQL: webhook_attempts row, status DELIVERED / PENDING / FAILED
```

## AI explanation
```mermaid
sequenceDiagram
  User->>API: POST /api/ai/explain {topic, invoiceId}
  API->>PostgreSQL: tenant-scoped read-only queries (allowlisted tools)
  API->>AI: evidence E1..E3 only, no tenant ID, service token
  AI->>AI: fake provider (default) or configured model
  AI->>AI: drop claims that cite evidence not in this request
  AI-->>API: observed facts, calculations, hypotheses, missing evidence
  API-->>User: the answer (503 AI_DISABLED or AI_UNAVAILABLE otherwise)
```

## Not implemented (ideas for a production version)
HTTPS, a login limit per IP address, user and tenant management APIs, rotation of the webhook encryption key, DNS pinning
for webhooks, a counter generation check against stale Redis snapshots, an automatic check for a quota counter that is
too high after a crash, tax, more than one metric per invoice, backups, a live AI provider run, policy-document
retrieval (RAG).
