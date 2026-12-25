# MeterMind AI

[![ci](https://github.com/KVLMadhav/Meter-Mind-AI/actions/workflows/ci.yml/badge.svg)](https://github.com/KVLMadhav/Meter-Mind-AI/actions/workflows/ci.yml)
![Java 21](https://img.shields.io/badge/Java-21-orange) ![Spring Boot 4.2](https://img.shields.io/badge/Spring_Boot-4.2-6DB33F) ![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-blue) ![Kafka](https://img.shields.io/badge/Kafka-4.1-231F20) ![Redis](https://img.shields.io/badge/Redis-7-DC382D) ![React](https://img.shields.io/badge/React-JavaScript-61DAFB) ![FastAPI](https://img.shields.io/badge/FastAPI-Python-009688)

Companies that charge by usage must count every event once, even when clients retry and servers crash.
A wrong count becomes a wrong invoice, and nobody notices until a customer complains.
MeterMind counts usage, enforces quotas, prices it, and refuses to issue an invoice that its own records do not support.

A portfolio project, **not production software**.

```mermaid
flowchart LR
  Web[React dashboard] --> API[Spring Boot API]
  API -- usage + outbox, one transaction --> PG[(PostgreSQL ledger)]
  API -- atomic reservations --> Redis[(Redis quota counter)]
  PG -- outbox relay --> Kafka
  Kafka -- idempotent aggregator --> PG
  API -- signed webhook --> Receiver
  API -- evidence only --> AI[FastAPI explainer]
  Prom[Prometheus + Grafana] --> API
```

## Run it
Needs Docker with Compose, and Python 3.

```sh
git clone https://github.com/KVLMadhav/Meter-Mind-AI.git && cd Meter-Mind-AI
python3 scripts/init_env.py      # creates .env with random secrets and prints the login
docker compose up -d --build
```

Dashboard: http://127.0.0.1:3000 · Grafana: http://127.0.0.1:3001 · Prometheus: http://127.0.0.1:9090 ·
API health: http://127.0.0.1:8080/actuator/health. Windows (not tested): use `python` instead of `python3`.

## Measured results
Whole system on one 4-CPU GitHub Actions runner, 25 Dec 2026. Method, limits and raw files:
[docs/performance/results.md](docs/performance/results.md).

| What | Result |
|---|---|
| Sending usage, 10 users, 30 s | 2,149 requests/s, p50 3.92 ms, p95 8.06 ms, p99 12.66 ms, 0 errors |
| Sending usage, 50 users, 30 s | 2,254 requests/s, p50 19.10 ms, p95 47.11 ms, p99 101.07 ms, 0 errors |
| Accepted events found in the ledger and aggregate | 61,410 of 61,410 and 64,406 of 64,406, none twice |
| App killed 5 times under load | 18,228 events acknowledged, 18,228 stored, 0 lost, 0 doubled |
| Two app instances against limits of 200, 300 and 400 | exactly 200, 300 and 400 reservations approved |

These runs found three problems, now fixed: quota units lost in a crash (204 too few after five kills), a race that
approved 403 of 400 units, and an outbox relay that aggregated 41.7 events/s (759.5 after batching, on the same machine).

## Key decisions
| Decision | Why | What it costs |
|---|---|---|
| Append-only ledger plus a running aggregate | The ledger is evidence; the aggregate is fast and can be rebuilt | Two numbers that can disagree, so they are compared before billing |
| Transactional outbox, at-least-once delivery, idempotent consumer | No lost or invented events when Kafka or the app fails | A delay, and a marker row for each event |
| Quota reservation in a Redis Lua script, PostgreSQL as the record | "Check and take" is one atomic step across instances | When Redis is unsure the answer is `503` until the counter is rebuilt |
| Redis is counted before PostgreSQL commits | A crash can only make the counter too high (refuses), never too low (overspends) | After a crash some quota stays unused until a rebuild |
| Revenue Integrity Guard | The invoice is recalculated from the ledger inside the finalizing transaction; a mismatch gives `409 INVOICE_BLOCKED` | An extra reconcile step for the billing team |
| Finalized invoices never change | Database triggers refuse it; late usage becomes a linked adjustment | A correction is a second document |
| The AI only explains | Java sends a few read-only facts; Python has no database and claims without evidence are dropped | It cannot answer questions outside those facts |

## 3-minute demo
1. **Run the story (1 min).** `python3 scripts/demo.py` sends 12,000 units, drafts an invoice of **INR 1,040.00**
   (1,000 free + 9,000 × 0.10 + 2,000 × 0.07), damages the aggregate to 11,950 on purpose, and shows the invoice BLOCKED.
   It then repairs, reconciles and finalizes it, and checks the signed webhook.
2. **Show the guard (1 min).** Sign in to the dashboard as `admin@acme.test`, open the invoice marked BLOCKED, and point
   at `LEDGER_VS_AGGREGATE`: expected 12000, found 11950. Press Finalize: `409`. Press Rebuild aggregate, Reconcile, Finalize.
3. **Break it (1 min).** `python3 scripts/failure_drills.py crash` kills the app five times under load and prints the
   checks. It takes 2 to 3 minutes, so start it before you talk.

## What is implemented
| Area | |
|---|---|
| Access | Tenants, 4 roles, hashed access, refresh and ingestion keys, login limit |
| Pricing | Versioned plans with graduated tiers, subscriptions, quotes that show their working |
| Usage | Idempotent ingestion, outbox, Kafka, aggregates, replay |
| Quotas | Reserve, commit, release, expiry, recovery queue |
| Invoices | Draft, reconcile, block, repair, finalize, adjust |
| Webhooks | HMAC-SHA256 signatures, retries, delivery log, encrypted secrets, URL guard |
| AI | Explanations with checked citations. Off by default; the default provider is a deterministic fake |
| Operations | Metrics, Grafana dashboard, correlation IDs, structured logs |

For AI explanations set `AI_ENABLED=true` in `.env`. A live model also needs `AI_PROVIDER=anthropic`, `AI_MODEL` and
`ANTHROPIC_API_KEY`; that path has never been called live.

## Verification status
From CI on 25 Dec 2026, saved in [ci-checks.txt](docs/performance/raw/ci-checks.txt).

| Check | Status |
|---|---|
| 115 Java tests on real PostgreSQL, Redis and Kafka; Redis stop and start drill | PASS |
| Web: 2 tests and build | PASS |
| AI service and webhook receiver: 19 Python tests | PASS |
| Fresh checkout started with the commands above, full demo, INR 1,040.00, signed webhook | PASS |
| Dashboard in a real browser; a viewer cannot finalize, also not through the API | PASS |
| Load test, crash drill, two-instance drill | PASS |
| Live AI provider | NOT TESTED (needs an API key and a budget) |
| Windows and macOS | NOT TESTED |
| Independent review | NOT TESTED |

Run the tests yourself (Java 21, Maven, Node 22, Python 3.12):

```sh
docker compose up -d postgres redis kafka && docker compose stop app
docker compose exec postgres createdb -U metermind metermind_test   # once
mvn verify
(cd web && npm ci && npm test && npm run build)
(cd ai-service && pip install -r requirements.txt pytest && python -m pytest)
```

## Limitations
- Direct usage is never refused (it already happened), so it can push consumption past a quota.
- After a crash the quota counter can be too high until `POST /api/quotas/rebuild` or the next month; nothing corrects it by itself.
- A Redis that restores an old snapshot could allow over-reservation.
- The login limit is per account. Someone can lock a user out for up to 5 minutes, and trying one password on many accounts is not limited. Without Redis there is no limit.
- `WEBHOOK_SECRET_KEY` cannot be rotated yet. Backups made before migration V10 still hold clear-text webhook secrets.
- No HTTPS and no user management: demo accounts, local use only. DNS rebinding is reduced, not eliminated.
- A `DEVELOPER` can read and can revoke an ingestion key, nothing more.
- Graduated pricing only (no volume pricing), no tax, one metric per invoice, subscriptions in whole UTC months.
- The database user owns the tables, so someone with that login could drop the triggers that protect invoices.

## Troubleshooting
- Port in use: free 3000, 3001, 5432, 6379, 8080, 9000, 9090 or 9092.
- `docker compose` asks for a missing variable: run `python3 scripts/init_env.py` again. It keeps your values and adds what is missing.
- `docker compose logs app --tail 100` shows startup errors. Stop without deleting data: `docker compose stop`.

## Read next
[Architecture](docs/architecture.md) · [Results](docs/performance/results.md) · [Interview defence](docs/interview-defense.md) · [Progress](docs/progress.md) · [Final verification](docs/final-verification-report.md) · [Daily build reports](docs/daily-reports/)
