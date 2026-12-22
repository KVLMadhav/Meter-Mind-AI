# Final verification

Last updated 22 Dec 2026. Every result says where it was observed. "CI" means the GitHub Actions workflow `ci`
on `main` (jobs `verify`, `web`, `ai`, `stack`). "Local" means a Linux workspace with Java 21, PostgreSQL 16,
Redis 7 and Kafka 4.1.0 running for real (no Docker there).

## Test counts by command
| Command | Where | Result |
|---|---|---|
| `mvn -B verify` (Java, real PostgreSQL, Redis, Kafka) | local, day 7 code | 79 run, 0 failed, 0 skipped |
| `mvn -B verify` | CI run 51097655003 (day 6 code) | 75 run, 0 failed, 0 skipped |
| `npm run typecheck && npm test && npm run build` (web) | CI run 51097655003 | PASS, 2 tests |
| `python -m pytest -q` (AI service and receiver) | CI run 51097655003 (day 6 code) | PASS, 7 tests |
| `python -m pytest -q` with the 4 Python tests added on day 7 | | NOT TESTED until the next CI run (11 tests expected) |

Java tests by class (local, day 7 code): Day1AcceptanceTest 9, Day2LedgerTest 14, Day3AggregationTest 7,
Day4QuotaTest 12, Day5InvoiceTest 11, Day6WebhookTest 6, Day7AiServiceTest 4, Day7AiTest 1, PeriodsTest 4, PricingTest 11.

## P0 behaviour
| Behaviour | Evidence | Result |
|---|---|---|
| Tenant isolation (customers, plans, usage, quotas, invoices, webhooks, AI) | `anotherTenant*`, `otherTenant*`, `viewerAndOtherTenantCannotAct`, `anotherTenantsInvoiceIsNeverSentToTheAi` | PASS |
| Duplicate and conflicting usage events | `identicalRetryReturnsOriginalAndChangedDataConflicts`, `concurrentRetriesStoreOneEvent` | PASS |
| Usage row and outbox row roll back together | `forcedFailureLeavesNeitherUsageNorOutbox` | PASS |
| Graduated pricing, 12,000 units = INR 1,040.00 | `PricingTest`, `twelveThousandUnitsInTheLedgerPriceTo1040WithEvidence` | PASS |
| Kafka redelivery and replay add nothing twice | `sumsQuantitiesThroughKafkaAndIgnoresRedelivery`, `failedUpdateRollsBackTheProcessedMarker` | PASS |
| Quota contention: 50 requests for 2 units hold exactly 2 | `fiftyRequestsForTwoUnitsAllocateExactlyTwo` | PASS |
| Quota fails closed when Redis is down, rebuilds after | `redis-outage-drill.py` (local and CI), `directUsageThatRedisMissesBlocksReservationsUntilRebuilt` | PASS |
| Period closure with late usage; nothing lost | `usageArrivingDuringClosureIsEitherBilledOrLateNeverLost`, `lateUsageBecomesALinkedAdjustment` | PASS |
| Stale reconciliation is refused | `passBecomesStale*` | PASS |
| Finalized invoices are immutable | `mismatchBlocksThenRepairAllowsExactlyOneImmutableInvoice` | PASS |
| Concurrent finalization and drafting issue one original invoice | same, `concurrentDraftsCreateOneOriginalInvoice` | PASS |
| Webhook signature, retry, manual retry, no redirects | `Day6WebhookTest` | PASS |
| AI: only allowlisted evidence, no tenant ID, changes nothing, clear outage answer | `Day7AiServiceTest` | PASS |
| AI: citations checked, prompt-injection text stays data, size limits | `ai-service/test_app.py` | PASS in CI for the 7 earlier tests; 4 new ones NOT TESTED yet |

## System checks
| Check | Command | Result |
|---|---|---|
| Migrations on a clean database; restart leaves them unchanged | verify job step | PASS (local and CI) |
| Redis really stopped and started | `scripts/redis-outage-drill.py` | PASS (local 20 Dec, CI 20 to 22 Dec) |
| `docker compose config`, stack starts, Postgres and Redis healthy | stack job | PASS (CI) |
| Full billing demo: 12,000 units, INR 1,040.00, 11,950 mismatch, BLOCKED, repair, fresh PASS, FINALIZED, signed webhook | `python3 scripts/demo.py` | PASS (CI stack job) |
| Receiver verified the webhook, 0 rejected | stack job step | PASS (CI) |
| Dashboard in a real browser: INR 1040.00, BLOCKED finding, viewer has no Finalize, viewer's direct API call gets 403 | `scripts/browser-check.mjs` | PASS (CI) |
| Prometheus scrapes the app; Grafana dashboard and panels loaded | stack job | PASS (CI) |
| Java to Python explanation with the fake provider | demo with `AI_ENABLED=true` | PASS (CI) |
| Live AI provider | | NOT TESTED (no credentials used) |
| k6 load script | `load/usage.k6.js` | NOT TESTED; no performance numbers are claimed |
| Windows, PowerShell and macOS instructions | README | NOT TESTED |
| Killing processes mid-work, several app instances | | NOT TESTED |
| Independent review | | NOT TESTED (all review so far is by the author) |

## Known limitations
- **Financial:** no tax; one metric per invoice; subscriptions in whole UTC months; adjustments are finalized without their own reconciliation.
- **Concurrency:** tested with one application process. A Redis that restores an old snapshot could count too little until the next rebuild. Direct usage is never refused, so it can push consumption past a quota.
- **Infrastructure:** one Kafka broker; Prometheus and Grafana images not version-pinned; `/actuator/prometheus` needs no login.
- **Security:** no HTTPS, login rate limiting or user management (demo accounts only, local use); webhook secrets stored in clear text; DNS rebinding reduced, not eliminated; a DEVELOPER can create an ingestion key and submit usage with it.
- **AI:** only the fake provider has run. A citation shows which evidence a sentence names, not that the sentence is true. No policy documents or retrieval.
