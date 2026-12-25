# Final verification

Last updated 25 Dec 2026. Every result says where it was observed. "CI" means GitHub Actions run 51750105915 at commit
c7128a1 unless another run is named; its key lines are saved in
[performance/raw/ci-checks.txt](performance/raw/ci-checks.txt).

## Test counts by command
| Command | Where | Result |
|---|---|---|
| `mvn -B verify` (Java, real PostgreSQL, Redis, Kafka) | CI | 115 run, 0 failed, 0 skipped |
| `npm test && npm run build` (web) | CI | PASS, 2 tests |
| `python -m pytest -q` (AI service and receiver) | CI | PASS, 19 tests |

Java tests by class: Day1AcceptanceTest 9, Day2LedgerTest 14, Day3AggregationTest 9, Day4QuotaTest 12,
Day5InvoiceTest 11, Day6WebhookTest 6, Day7AiServiceTest 5, Day7AiTest 1, FinalizedInvoiceTest 2, PeriodsTest 4,
PricingEdgeTest 19, PricingTest 11, QuotaCountingTest 3, SecurityHardeningTest 5, WebhookSecretTest 4.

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
| Finalized invoices are immutable: every column, every line, DELETE and TRUNCATE; corrections are new adjustments | `FinalizedInvoiceTest` | PASS |
| Pricing at 0, each tier edge, one past each edge, 10^12 units and Long.MAX_VALUE; 6,000 random price lists against a unit-by-unit sum | `PricingEdgeTest` | PASS |
| Quota counter is never too low when a commit fails or a rebuild runs at the same time | `QuotaCountingTest`, failure drills | PASS |
| Concurrent finalization and drafting issue one original invoice | same, `concurrentDraftsCreateOneOriginalInvoice` | PASS |
| Webhook signature, retry, manual retry, no redirects | `Day6WebhookTest` | PASS |
| Webhook secrets are encrypted in the database; V10 converts old rows and leaves no clear text in the table file | `WebhookSecretTest`, `Day6WebhookTest` | PASS |
| Login limit: 10 failures, also in parallel, same answer for unknown accounts, works without Redis | `SecurityHardeningTest` | PASS |
| Only TENANT_ADMIN creates ingestion keys; DEVELOPER can revoke | `aDeveloperCannotCreateAnIngestionKeyButCanRevokeOne` | PASS |
| AI: only allowlisted evidence, no tenant ID, changes nothing, clear outage answer | `Day7AiServiceTest` | PASS |
| AI: citations checked, size limits, live request built correctly (network replaced), a key never appears in an error | `ai-service/test_app.py` | PASS |
| AI: attack text in a customer name or repair reason is never sent; in evidence it stays data | `instructionsInACustomerNameOrRepairReasonNeverReachTheAi`, `test_injected_instructions_are_sent_as_data_only` | PASS |

## System checks
| Check | Command | Result |
|---|---|---|
| Migrations on a clean database; restart leaves them unchanged | verify job step | PASS (local and CI) |
| Redis really stopped and started | `scripts/redis-outage-drill.py` | PASS (CI) |
| `docker compose config`, stack starts, Postgres and Redis healthy | stack job | PASS (CI) |
| Full billing demo: 12,000 units, INR 1,040.00, 11,950 mismatch, BLOCKED, repair, fresh PASS, FINALIZED, signed webhook | `python3 scripts/demo.py` | PASS (CI stack job) |
| Receiver verified the webhook, 0 rejected | stack job step | PASS (CI) |
| Dashboard in a real browser: INR 1040.00, BLOCKED finding, viewer has no Finalize, viewer's direct API call gets 403 | `scripts/browser-check.mjs` | PASS (CI) |
| Prometheus scrapes the app; Grafana dashboard and panels loaded | stack job | PASS (CI) |
| Java to Python explanation with the fake provider | demo with `AI_ENABLED=true` | PASS (CI) |
| Live AI provider | | NOT TESTED (no API key and no approved budget) |
| Load test at 10 and 50 users, ledger = accepted events | `scripts/load_test.py` | PASS ([results](performance/results.md)) |
| App killed 5 times under load: nothing lost or doubled | `scripts/failure_drills.py crash` | PASS after a fix ([results](performance/results.md)) |
| Two app instances: quota limit never passed, same event stored once | `scripts/failure_drills.py instances` | PASS after a fix ([results](performance/results.md)) |
| Windows, PowerShell and macOS instructions | README | NOT TESTED |
| Killing PostgreSQL or Kafka mid-work, more than two instances | | NOT TESTED |
| Independent review | | NOT TESTED (all review so far is by the author) |

## Known limitations
- **Financial:** no tax; one metric per invoice; subscriptions in whole UTC months; adjustments are finalized without their own reconciliation.
- **Concurrency:** tested with up to two app instances. After a crash the quota counter can be too high until a rebuild. A Redis that restores an old snapshot could count too little until the next rebuild. Direct usage is never refused, so it can push consumption past a quota.
- **Infrastructure:** one Kafka broker; `/actuator/prometheus` needs no login; the database user owns the tables and could drop the protecting triggers.
- **Security:** no HTTPS or user management (demo accounts only, local use); the login limit is per account and is off while Redis is down; the webhook encryption key cannot be rotated; backups made before V10 hold clear-text webhook secrets; DNS rebinding reduced, not eliminated.
- **AI:** only the fake provider has run. A citation shows which evidence a sentence names, not that the sentence is true. No policy documents or retrieval.
