# Day 6: dashboard, webhooks and operations

## Goal
Make the system usable and observable: a React dashboard on the real backend, signed webhooks to another
system, and health and metrics that make failures visible.

## Dashboard (`web/`, React + TypeScript + Vite)
The browser only talks to the Java API through `/api/...` (nginx forwards it to the `app` container). Nothing on
the screen is hard-coded: every table is a real API response.

| Tab | Calls | Shows |
|---|---|---|
| Invoices | `GET /api/invoices`, `GET /api/invoices/{id}` | list; detail with state badge, currency, total, unit, period, cutoff, draft and source revision, rounding, tax, ledger checkpoint, ledger vs aggregate vs invoice, tier breakdown, Revenue Integrity Guard findings, repair history |
| Customers | `GET /api/customers` | customers |
| Plans | `GET /api/plans`, `GET /api/metrics` | plan versions, metrics and their units |
| Subscriptions | `GET /api/subscriptions` | subscriptions and effective dates |
| Usage | `GET /api/usage-events` | usage history, with `late` |
| Processing | `GET /api/processing`, `GET /api/aggregates` | pending, retrying, dead, how long the oldest event has waited; aggregates with revisions |
| Quota | `GET /api/quotas` | limit, remaining, whether the counter is trusted or being rebuilt |
| Webhooks (billing roles only) | `GET /api/webhooks/deliveries` | each delivery: event, status, attempts, HTTP result, times |

Invoice buttons (Reconcile, Preview repair, Rebuild aggregate, Finalize, Bill late usage) appear only for
TENANT_ADMIN and BILLING_MANAGER. That is for convenience; the Java backend decides. A VIEWER calling
`POST /api/invoices/{id}/finalize` directly gets `403 FORBIDDEN`.

Every screen shows "Loading…" while waiting and "Nothing here yet." when empty. Errors are shown in words with
their code, for example "Your role does not allow this: … (FORBIDDEN)", "Conflict: Evidence changed after
reconciliation. Run it again. (STALE_RECONCILIATION)", "Please sign in again" (401), "Not found" (404),
"Check your input" (400) and "Cannot reach the server." An expired access token is refreshed once, shared by
all requests that need it.

## Webhooks
| Endpoint | Who | What |
|---|---|---|
| `POST /api/webhooks` `{"url"}` | TENANT_ADMIN | add a target; the response shows the signing secret **once** |
| `GET /api/webhooks` | TENANT_ADMIN | targets, without secrets |
| `DELETE /api/webhooks/{id}` | TENANT_ADMIN | switch a target off |
| `GET /api/webhooks/deliveries` | TENANT_ADMIN, BILLING_MANAGER | deliveries of this tenant |
| `GET /api/webhooks/deliveries/{id}/attempts` | TENANT_ADMIN, BILLING_MANAGER | every attempt with HTTP result or error |
| `POST /api/webhooks/deliveries/{id}/retry` | TENANT_ADMIN | send a `FAILED` delivery again, same delivery ID |

**Events:** `invoice.finalized` and `invoice.adjusted`. The delivery row is written in the same database
transaction that finalizes the invoice (an outbox), and a background job sends it. So a webhook exists only for an
invoice that really committed, and a rollback leaves none.

**Stored per delivery:** delivery ID, event type, target, payload, payload SHA-256 hash, status (PENDING,
DELIVERED, FAILED), attempts, manual retries, next attempt time, last HTTP status, a short error name, created and
delivered times, and the correlation ID. Each attempt is also stored in `webhook_attempts`.

**Headers sent:**
```
Content-Type: application/json
X-MeterMind-Delivery:  <delivery UUID, the same on every retry>
X-MeterMind-Event:     invoice.finalized
X-MeterMind-Timestamp: <Unix seconds>
X-MeterMind-Signature: v1=<hex HMAC-SHA256(secret, timestamp + "." + raw body)>
X-Correlation-ID:      <correlation ID of the request that finalized the invoice>
```
**How a receiver checks it** (`tools/webhook_receiver.py` does exactly this): recompute
`HMAC-SHA256(secret, timestamp + "." + raw body)`, compare with a constant-time compare, reject a timestamp more
than 5 minutes old, and ignore a delivery ID it has already handled.

**Timeouts and retries:** 3 s to connect, 5 s for the response, redirects are never followed (a 3xx counts as a
failed attempt), 5 attempts with backoff 5, 10, 20, 40 seconds, then FAILED. An admin can retry a FAILED delivery.

**Unsafe destinations are refused** when a target is added and again before every attempt: anything but https,
user names or passwords in the URL, and any address that is loopback, private (10/8, 172.16/12, 192.168/16),
link-local (including the 169.254.169.254 cloud metadata address), carrier-grade NAT (100.64/10), multicast,
`0.0.0.0`, IPv6 loopback, unique-local or link-local, or 6to4. `metermind.webhooks.allow-private=true` allows
http and private addresses for local development only; it is off by default.

The signing secret is never logged and never shown after creation. Logs show only the event type and the outcome
of each attempt.

## Logs, metrics and health
- **Logs:** in Compose the app writes structured JSON logs (`LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs`). Every log
  line carries the correlation ID. It travels from the HTTP request into the outbox envelope, through Kafka into
  the aggregator, and now into the webhook delivery and its `X-Correlation-ID` header.
- **Health:** `GET /actuator/health` (includes PostgreSQL and Redis).
- **Metrics** at `GET /actuator/prometheus`, none labelled with tenant, customer, invoice, event or reservation IDs:

| Question | Metrics |
|---|---|
| Is usage delayed? | `metermind_processing_unprocessed`, `metermind_processing_lag_seconds`, `metermind_outbox_pending`, `metermind_outbox_oldest_pending_seconds`, `metermind_outbox_dead` |
| Are quotas working? | `metermind_quota_decisions_total{result}` |
| Why are invoices blocked? | `metermind_invoice_blocked_total{reason}`, `metermind_reconciliation_runs_total{outcome}` |
| Are webhooks failing? | `metermind_webhook_failures_total`, `metermind_webhook_pending`, `metermind_webhook_failed` |

**Grafana dashboard "MeterMind operations"** (provisioned automatically) has 10 panels: Is it healthy?, Usage
waiting to be processed, Oldest unpublished event, Dead outbox rows, Why are invoices blocked?, Reconciliation
outcomes, Quota decisions, Webhook failures, Webhooks waiting or given up, and Is usage delayed? (processing lag).

## Operator guide
**First run** (Docker with Compose, Python 3):
```sh
git clone https://github.com/KVLMadhav/Meter-Mind-AI.git
cd Meter-Mind-AI
cp .env.example .env          # set METERMIND_DEMO_PASSWORD, at least 12 characters
docker compose up -d --build
python3 scripts/demo.py       # 12,000 units, INR 1,040.00, block, repair, finalize, signed webhook
```
| Service | URL |
|---|---|
| Dashboard | http://127.0.0.1:3000 |
| API health | http://127.0.0.1:8080/actuator/health |
| Grafana | http://127.0.0.1:3001 (dashboard "MeterMind operations") |
| Prometheus | http://127.0.0.1:9090 |
| Webhook test receiver | http://127.0.0.1:9000 (`GET /` lists verified events and the rejected count) |

**Sign in:** tenant `acme`, `admin@acme.test` or `viewer@acme.test`, password from `.env`. These demo accounts exist
only when `METERMIND_SEED_DEMO=true`, which Compose sets for local use. `globex` is a second tenant.

**Click path:** Invoices, then Open on the row marked BLOCKED. You see INR 1040.00, the comparison
12,000 / 11,950 / 12,000 and the failing `LEDGER_VS_AGGREGATE` finding. Back, then Open on FINALIZED for the tier
breakdown. Webhooks shows the DELIVERED webhook.

**Test the webhook:** `python3 scripts/demo.py` adds a target pointing at the receiver, finalizes an invoice and
waits until the receiver has verified the signature. Then `curl http://127.0.0.1:9000/`.

**Stop without deleting data:** `docker compose stop` (never `down -v`, which deletes the database volume).

## Words explained
- **Frontend-to-backend call:** the React page sends an HTTP request with your access token to `/api/...`, and shows the JSON it gets back.
- **HMAC:** a signature made from a shared secret and the message. Anyone who changes the message cannot make a matching signature without the secret.
- **Retry:** sending again after a failure. The delivery ID stays the same, so the receiver can tell it is a repeat.
- **SSRF (server-side request forgery):** tricking a server into calling addresses inside its own network. The URL guard blocks that.
- **Health check:** a URL that says whether the service and what it depends on are working.
- **Metric:** a number measured over time, such as webhooks waiting.
- **Prometheus label:** a tag on a metric, such as `result="denied"`. Labels must have few possible values, so IDs are never used.
- **Grafana dashboard:** a page of charts built from the metrics.
- **Docker Compose:** one file that starts all the services together with the same settings.

## Commands run
Local, 22 Dec 2026 (Java 21, PostgreSQL 16, Redis 7, Kafka 4.1.0):
```sh
TEST_DB_URL=jdbc:postgresql://localhost:5432/metermind_test mvn -B verify
# Day6WebhookTest: Tests run: 6, Failures: 0, Errors: 0, Skipped: 0
# All Java tests: Tests run: 75, Failures: 0, Errors: 0, Skipped: 0
```
GitHub Actions run 51096178929 on commit cd20e6a, 22 Dec 2026, all 4 jobs passed:
```
web:    npm run typecheck; npm test -> Test Files 1 passed, Tests 2 passed; npm run build -> built
verify: Tests run: 75, Failures: 0, Errors: 0, Skipped: 0; migration restart check; Redis outage drill PASS
stack:  docker compose config --quiet; docker compose up -d --build; postgres and redis Healthy
        Draft INR 1040.0 ... BLOCKED by 11,950 vs 12,000 ... Repair preview: difference 50 ... FINALIZED
        Webhook received and signature verified
        viewer direct finalize API call: 403 as expected
        browser checks passed
        Prometheus scrapes the app; Grafana has "MeterMind operations" and "Webhooks waiting or given up"
        1 verified events, 0 rejected
```
Screenshots `blocked.png`, `finalized.png` and `webhooks.png` were taken by Playwright in that run and are saved as
the run's `screenshots` artifact.

## Acceptance checks
| Check | Evidence | Result |
|---|---|---|
| The browser shows the real INR 1,040.00 invoice and a BLOCKED finding | `scripts/browser-check.mjs` (CI stack job) | PASS |
| Admin sees Finalize; viewer does not | browser check | PASS |
| Viewer cannot finalize by calling the API directly (403) | browser check, `Day5InvoiceTest.viewerAndOtherTenantCannotAct` | PASS |
| The local receiver validates a signed webhook; 0 rejected | `scripts/demo.py` and the receiver step (CI) | PASS |
| The signature is `v1=HMAC-SHA256(secret, timestamp.body)`; a retry keeps the delivery ID and creates no second invoice | `signedDeliveryRetriesWithoutIssuingASecondInvoice` | PASS |
| A FAILED delivery after 5 attempts can be retried by an admin only, same tenant only, same delivery ID | `failedDeliveryCanBeRetriedByAnAdminWithTheSameDeliveryId` | PASS |
| Redirects are not followed | `redirectsAreNotFollowed` | PASS |
| The correlation ID reaches the receiver; the secret is not listed or logged | `deliveryCarriesTheCorrelationIdAndTheSecretIsNeverShownAgain` | PASS |
| Unsafe webhook URLs are refused (12 kinds) | `unsafeDestinationsAreRejected` | PASS |
| Only admins configure webhooks; metrics exposed without ID labels | `onlyAdminsConfigureWebhooksAndMetricsAreExposed`, `Day3AggregationTest.operationalMetricsAreExposed` | PASS |
| Frontend typecheck, tests (2), production build | CI web job | PASS |
| `docker compose config`, stack starts, health endpoints and main URLs answer | CI stack job | PASS |
| Prometheus scrapes the app; Grafana dashboard is loaded with the new panels | CI stack job | PASS |
| The dashboard handles every error state (403, 404, 409, 5xx) on screen | | NOT TESTED in a browser; only the error wording has unit tests |
| Grafana panels show sensible charts | | NOT TESTED (the dashboard is loaded, but no one looked at the charts) |
| Docker Compose on Windows or macOS | | NOT TESTED (CI runs Linux) |

## Limitations
- DNS rebinding is reduced, not eliminated: the address is checked just before each attempt, but DNS could change
  between the check and the connection.
- Signing secrets are stored in clear text, because the server needs them to sign.
- `/actuator/prometheus` needs no login: keep it on a local or private network.
- Prometheus and Grafana images are not version-pinned.
- The dashboard cannot create customers, plans or webhook targets; use the API for those.

## Read first
1. `src/main/java/ai/metermind/webhook/Webhooks.java`
2. `src/main/java/ai/metermind/webhook/UrlGuard.java`
3. `web/src/main.tsx`
4. `scripts/browser-check.mjs`
