# Architecture (matches the code as of 22 Dec 2026)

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
  API->>PostgreSQL: usage row + outbox row (one transaction, period row shared lock)
  API-->>Client: 202 PENDING_PROCESSING
  API->>Redis: add quantity to the quota counter if one exists (or queue a rebuild)
  Relay->>PostgreSQL: claim due outbox rows (30 s lease, SKIP LOCKED)
  Relay->>Kafka: publish (key tenant:customer:metric:period)
  Relay->>PostgreSQL: mark PUBLISHED after the broker acknowledges
  Kafka->>Aggregator: deliver (maybe twice)
  Aggregator->>PostgreSQL: processed marker + aggregate total (one transaction)
```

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
  DeliveryJob->>DeliveryJob: check URL again (https, public address)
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
HTTPS, login rate limiting, user and tenant management APIs, encrypted webhook secrets, DNS pinning for webhooks,
a counter generation check against stale Redis snapshots, tax, more than one metric per invoice, tested
multi-instance deployment, backups, a live AI provider run, policy-document retrieval (RAG).
