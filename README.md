# MeterMind AI

**A multi-tenant usage-metering and billing backend: ingest usage events, aggregate them through Kafka, enforce quotas, price with graduated tiers, and refuse to finalize any invoice that fails reconciliation.**

[![ci](https://github.com/KVLMadhav/Meter-Mind-AI/actions/workflows/ci.yml/badge.svg)](https://github.com/KVLMadhav/Meter-Mind-AI/actions/workflows/ci.yml)
![Java 21](https://img.shields.io/badge/Java-21-orange) ![Spring Boot 4.2](https://img.shields.io/badge/Spring_Boot-4.2-6DB33F) ![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-blue) ![Kafka](https://img.shields.io/badge/Kafka-4.1-231F20) ![Redis](https://img.shields.io/badge/Redis-7-DC382D) ![React](https://img.shields.io/badge/React-TypeScript-61DAFB) ![FastAPI](https://img.shields.io/badge/FastAPI-Python-009688)

A portfolio project, **not production software**. Everything below is implemented and exercised end to end by the CI `stack` job, except where marked NOT TESTED.

## What it does

The end-to-end demo (`scripts/demo.py`, run on every CI build) tells the story:

1. A customer on a tiered plan sends **12,000** usage units. The event and an outbox row are written in one transaction (`202 PENDING_PROCESSING`).
2. An outbox relay publishes to Kafka; an idempotent aggregator updates the period total, so a redelivered message is not counted twice.
3. Closing the period produces a draft invoice of **INR 1,040.00** from graduated pricing.
4. The demo deliberately corrupts the aggregate to 11,950. Reconciliation compares it with raw events and marks the invoice **BLOCKED**; finalize returns `409`.
5. A billing manager previews and applies a repair, reconciliation passes, and the invoice is **FINALIZED**.
6. A finalization webhook is delivered with an **HMAC-SHA256 signature**, and the test receiver verifies it.
7. Optionally, a separate FastAPI service explains the blocked invoice using only evidence that Java hands it (a deterministic fake model by default).

## Features

| Area | What is implemented |
|---|---|
| Tenancy and auth | Tenants, memberships, opaque random access and refresh tokens (stored as SHA-256 hashes), roles `TENANT_ADMIN`, `BILLING_MANAGER`, `DEVELOPER`, `VIEWER`, plus scoped ingestion API keys |
| Catalog | Customers, metrics, versioned plans with graduated pricing tiers, subscriptions, price quotes |
| Usage pipeline | Idempotent ingestion, transactional outbox, Kafka relay, deduplicating aggregator, processing status and replay |
| Quotas | Redis-backed reservations (`HELD` then `COMMITTED`, `RELEASED` or `EXPIRED`); direct usage also uses up budget; a recovery queue fails closed and rebuilds the counter from PostgreSQL after a Redis outage |
| Invoicing | Draft, reconcile, `BLOCKED` / `READY_TO_FINALIZE`, repair with preview, adjustments, finalize (checks rerun at finalize time) |
| Webhooks | Signed delivery, delivery log, outbound URL guard |
| AI explanations | Read-only Python service, strict request schema, citations must point to supplied evidence; off by default |
| Dashboard | React + TypeScript; viewers cannot see Finalize |
| [Finance console](finance-console/README.md) | Optional Servlet and JSP application. Posts finalized invoices to an Oracle double-entry ledger through a PL/SQL package, with reversals and a trial balance |
| Observability | Prometheus metrics, provisioned Grafana dashboard, correlation IDs |

Architecture diagrams (components, entities, usage sequence, quota and invoice state machines) are in [docs/architecture.md](docs/architecture.md).

```mermaid
flowchart LR
  Web[React] --> API[Spring Boot]
  API --> PG[(PostgreSQL)]
  API --> Redis[(Redis quota counter)]
  API -- outbox relay --> Kafka
  Kafka -- aggregator --> API
  API -- signed webhook --> Receiver
  API -- signed webhook --> Console[Finance console, Servlets and JSP]
  Console -- PL/SQL package --> Oracle[(Oracle ledger)]
  API -- evidence only --> AI[FastAPI explainer]
  Prom[Prometheus] --> API
  Grafana --> Prom
```

## Run it

Needs Docker with Compose and Python 3 (for the demo script).

```sh
git clone https://github.com/KVLMadhav/Meter-Mind-AI.git
cd Meter-Mind-AI
cp .env.example .env          # set METERMIND_DEMO_PASSWORD (12+ characters)
docker compose up -d --build
python3 scripts/demo.py       # full billing story above
```

On Windows PowerShell use `Copy-Item .env.example .env` and `python scripts/demo.py`.

| What | URL |
|---|---|
| Dashboard | http://127.0.0.1:3000 |
| API health | http://127.0.0.1:8080/actuator/health |
| Grafana | http://127.0.0.1:3001 |
| Prometheus | http://127.0.0.1:9090 |
| Webhook test receiver | http://127.0.0.1:9000 |
| Finance console (needs `--profile finance`) | http://127.0.0.1:8081 |

Sign in with tenant `acme` as `admin@acme.test` or `viewer@acme.test`, using the password from `.env` (`globex` is a second tenant). Open an invoice marked BLOCKED to see the reconciliation findings. Stop without deleting data: `docker compose stop`.

### AI explanations (optional, off by default)

Set `AI_ENABLED=true` in `.env`. The default provider is a deterministic **fake**. For a live model also set `AI_PROVIDER=anthropic`, `AI_MODEL` and `ANTHROPIC_API_KEY`; this path has **never been tested live**. Call `POST /api/ai/explain` with `{"topic":"FINDING","invoiceId":"..."}`.

## Tests

CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) runs five jobs on every push: Java tests against real PostgreSQL, Redis and Kafka, plus a restart check that applied migrations do not change; web typecheck, tests and build; Python tests; the finance console on a real Oracle database, from a finalized invoice to the JSP pages; and the full Compose stack with the demo, a Playwright browser check and Prometheus/Grafana checks.

To run locally (Java 21, Maven, Node 22, Python 3.12):

```sh
docker compose up -d postgres redis kafka
docker compose stop app
docker compose exec postgres createdb -U metermind metermind_test   # once
mvn verify
(cd web && npm ci && npm test && npm run build)
(cd ai-service && pip install -r requirements.txt pytest && python -m pytest)
```

## Verification status

From [docs/final-verification-report.md](docs/final-verification-report.md):

| Check | Status |
|---|---|
| Java tests on real PostgreSQL, Redis, Kafka; migration restart check; real Redis stop/start drill | PASS (CI, 75 tests on 22 Dec; 79 locally with the day 7 tests) |
| Web typecheck, 2 unit tests, build | PASS (CI) |
| AI service and receiver tests | PASS (CI, 7 tests; the 4 added on day 7 run on the next CI build) |
| Compose demo: 12,000 units to INR 1,040.00, block, repair, finalize, signed webhook | PASS (CI) |
| Dashboard in a real browser; viewer has no Finalize and is refused by the API | PASS (CI) |
| Finance console: PL/SQL package on real Oracle, servlet and JSP tests, invoice to ledger end to end | PASS (CI) |
| Live AI provider, k6 load script, killing processes mid-work, multiple app instances | NOT TESTED |
| Independent review | NOT TESTED (all review so far is by the author) |

## Limitations

- Direct usage is never refused (it already happened), so it can push consumption past a quota; it does use up budget for later reservations.
- A Redis instance restoring stale data could allow over-reservation.
- No HTTPS, login rate limiting or user management. Demo accounts only; local use.
- Webhook secrets are stored in clear text; DNS rebinding is not fully prevented.
- No tax, one metric per invoice, subscriptions in whole UTC months.
- A `DEVELOPER` can create an ingestion key and so can submit usage through it.
- Prometheus and Grafana images are not version-pinned.

## Troubleshooting

- Port in use: free 3000, 5432, 6379, 8080 or 9092.
- `docker compose logs app --tail 100` shows startup errors.
- `503 QUOTA_UNAVAILABLE` after restarting Redis is intended. The counter is rebuilt from PostgreSQL within a few seconds; `POST /api/quotas/rebuild` does it at once.

## Read next

[Architecture](docs/architecture.md) · [Final verification](docs/final-verification-report.md) · [Implementation plan](docs/implementation-plan.md) · [Daily build reports](docs/daily-reports/)

## License

Copyright 2026 KVL Madhav. Licensed under the [Apache License 2.0](LICENSE).
Third-party dependencies keep their own licenses.
