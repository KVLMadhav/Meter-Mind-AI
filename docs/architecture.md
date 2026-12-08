# Architecture (matches the code)

```mermaid
flowchart LR
  Web[React] --> API[Spring Boot]
  API --> PG[(PostgreSQL)]
  API --> Redis[(Redis quota counter)]
  API -- outbox relay --> Kafka
  Kafka -- aggregator --> API
  API -- signed webhook --> Receiver
  API -- evidence only --> AI[FastAPI explainer]
  Prom[Prometheus] --> API
  Grafana --> Prom
```

## Main entities
```mermaid
erDiagram
  TENANT ||--o{ CUSTOMER : owns
  TENANT ||--o{ MEMBERSHIP : has
  CUSTOMER ||--o{ SUBSCRIPTION : has
  PLAN_VERSION ||--o{ PRICING_TIER : contains
  PLAN_VERSION ||--o{ SUBSCRIPTION : prices
  SUBSCRIPTION ||--o{ USAGE_EVENT : covers
  USAGE_EVENT ||--|| OUTBOX_EVENT : emits
  CUSTOMER ||--o{ INVOICE : billed
  INVOICE ||--o{ INVOICE_LINE : contains
  INVOICE ||--o{ RECONCILIATION_RUN : checked_by
```

## Usage event
```mermaid
sequenceDiagram
  Client->>API: POST /api/usage-events
  API->>PostgreSQL: usage + outbox (one transaction)
  API-->>Client: 202 PENDING_PROCESSING
  Relay->>Kafka: publish, then mark published
  Kafka->>Aggregator: deliver (maybe twice)
  Aggregator->>PostgreSQL: marker + total (one transaction)
```

## Quota reservation
```mermaid
stateDiagram-v2
  [*] --> HELD: capacity available
  [*] --> DENIED: over limit
  HELD --> COMMITTED
  HELD --> RELEASED
  HELD --> EXPIRED
```

## Invoice finalization
```mermaid
stateDiagram-v2
  [*] --> DRAFT: close period
  DRAFT --> BLOCKED: reconcile fails
  DRAFT --> READY_TO_FINALIZE: reconcile passes
  BLOCKED --> DRAFT: repair aggregate
  BLOCKED --> READY_TO_FINALIZE: reconcile passes
  READY_TO_FINALIZE --> DRAFT: evidence changed
  READY_TO_FINALIZE --> FINALIZED: checks rerun and pass
```

## Not implemented (ideas for production)
HTTPS, login rate limiting, user management, secret encryption, tax, multi-instance testing, backups.
