# Day 2: plans, pricing and usage ledger

## Goal
Record billable usage as facts that never change, and price it with graduated tiers.
The main proof: 12,000 `ai_requests` cost **INR 1,040.00** before tax.

## The billing words, explained simply
| Concept | Table | What it means |
|---|---|---|
| MetricDefinition | `metric_definitions` | What is counted, for example `ai_requests`, its unit (`request`) and whether it is still active |
| PlanVersion | `plan_versions` | A priced plan: plan code, version number and currency. It can never be changed after it is created (a database trigger refuses updates and deletes), so an old bill can always be recalculated from the same prices |
| PricingTier | `pricing_tiers` | One price band inside a plan, in order. `upTo` is the last unit of the band; the last band has no limit |
| Subscription | `subscriptions` | Puts one customer on one plan version from `startsAt` until `endsAt` (or open-ended) |
| BillingPeriod | `billing_periods` | One UTC calendar month. The start is included and the end is not: an event at `2026-12-01T00:00:00Z` is December usage, an event exactly at `2027-01-01T00:00:00Z` is January usage |
| UsageEvent | `usage_events` | One accepted fact: "customer X used N units of metric Y at time T". Rows can never be updated or deleted |
| OutboxEvent | `outbox_events` | A note saying "this usage still has to be sent to Kafka", written in the same transaction as the usage row (Day 3 sends it) |

What a usage row stores: the client's `eventId`, tenant, customer, metric, subscription, billing period, integer `quantity`,
`occurred_at` (time sent by the client), `received_at` (time set by the server), a `payload_hash` of the business fields,
the metadata (at most 2,048 characters as JSON), and a `late` flag.

**Plan changes.** For this MVP a plan change takes effect at the next month boundary. You end the current subscription at a
future month boundary (`POST /api/subscriptions/{id}/end`) and start a new one there. Old periods are never repriced with a new plan.

## Endpoints
| Method and path | Who may call it | What it does |
|---|---|---|
| `POST /api/metrics`, `GET /api/metrics` | create: TENANT_ADMIN, BILLING_MANAGER; read: any role | Create and list metrics |
| `POST /api/metrics/{id}/deactivate` | TENANT_ADMIN, BILLING_MANAGER | Stop accepting new usage for a metric. Old usage stays |
| `POST /api/plans`, `GET /api/plans`, `GET /api/plans/{id}` | create: TENANT_ADMIN, BILLING_MANAGER; read: any role | Create a plan version with its tiers, list them, read one with its tiers |
| `GET /api/plans/{id}/quote?quantity=N` | any role | Price N units and show how (see below) |
| `POST /api/subscriptions`, `GET /api/subscriptions`, `POST /api/subscriptions/{id}/end` | write: TENANT_ADMIN, BILLING_MANAGER; read: any role | Subscribe a customer, list, end at a month boundary |
| `POST /api/usage-events` | TENANT_ADMIN, BILLING_MANAGER, or an API key with `usage:write` | Submit usage. Returns `202` |
| `GET /api/usage-events` | any role | List the latest 200 usage events |

Every query and insert is filtered by the tenant from the login. Tables point at each other with tenant-safe composite foreign keys
such as `(tenant_id, customer_id) REFERENCES customer_accounts (tenant_id, id)`, so even a bug in Java could not attach one
tenant's usage to another tenant's customer.

## What is validated
| Rule | Response |
|---|---|
| `quantity` must be a whole number from 1 to 1,000,000,000 (0 and negatives are rejected) | 400 `INVALID_REQUEST` |
| `eventId` is 1 to 100 characters from `A-Z a-z 0-9 . _ : -` | 400 `INVALID_REQUEST` |
| `occurredAt` is not more than 5 minutes in the future and not more than 120 days old | 400 `TIMESTAMP_OUT_OF_RANGE` |
| The metric must be active | 422 `METRIC_INACTIVE` |
| A subscription must cover this customer, metric and `occurredAt` (another tenant's customer looks the same as no subscription) | 422 `NO_ACTIVE_SUBSCRIPTION` |
| Metadata at most 2,048 characters | 400 `METADATA_TOO_LARGE` |
| Subscriptions start and end at 00:00 UTC on the first of a month | 400 `NOT_BILLING_BOUNDARY` |
| A subscription needs a customer of your own tenant | 404 `NOT_FOUND` "Customer not found" |
| Two subscriptions for the same customer and metric cannot overlap (`EXCLUDE USING gist`) | 409 `CONFLICT` |

## Idempotency: what happens when the same event is sent twice
- The database has `UNIQUE (tenant_id, event_id)`.
- Before saving, the server builds the business fields (customer, metric, quantity, `occurredAt`, sorted metadata) as JSON and stores
  a SHA-256 hash of them. The correlation ID is **not** part of the hash, because it is a transport detail: a client retrying with a
  new correlation ID is still sending the same event.
- Same `eventId` and same hash: the original result comes back with `"duplicate": true`. No second row is stored.
- Same `eventId` but different fields: `409 EVENT_ID_CONFLICT`.
- Two copies arriving at the same moment: the insert uses `ON CONFLICT DO NOTHING`, so one wins and the other is answered as a replay.

## Transaction boundary
`UsageService.accept` runs in one PostgreSQL transaction: it inserts the usage row, then the outbox row. If anything fails after
the usage insert, the whole transaction rolls back and neither row is left. The response is `202` with status `PENDING_PROCESSING`.
It does **not** claim that Kafka aggregation has happened.

## Graduated pricing
Pure Java in `Pricing.java`, using `BigDecimal`, never `float` or `double`.

| Setting | Value |
|---|---|
| Currency | from the plan version (`INR`, `USD` or `EUR`); one currency per plan |
| Rate scale | up to 6 decimals per unit, for example `0.000125` |
| Money scale | 2 decimals |
| When rounding happens | once, on the final total. Tier subtotals are kept exact |
| Rounding mode | `HALF_UP` |
| Tax | none (amounts are before tax) |

Each band only prices the units that fall inside it. For the workbook plan (first 1,000 free, units 1,001 to 10,000 at INR 0.10,
above 10,000 at INR 0.07):

| Units | Count | Rate (INR) | Subtotal (INR) |
|---|---|---|---|
| 1 to 1,000 | 1,000 | 0.00 | 0.00 |
| 1,001 to 10,000 | 9,000 | 0.10 | 900.00 |
| 10,001 and up | 2,000 | 0.07 | 140.00 |
| **Total before tax** | **12,000** | | **1,040.00** |

## Example requests and the responses we observed
Run on 20 Dec 2026 against a local app with demo data. IDs are shortened.

```sh
# Metric, plan and subscription (as admin@acme.test)
POST /api/metrics        {"code":"ai_requests","unit":"request"}                       -> 201 {"id":"b195f1f0-..."}
POST /api/plans          {"planCode":"standard","version":1,"metricId":"b195f1f0-...","currency":"INR",
                          "tiers":[{"upTo":1000,"unitPrice":0},{"upTo":10000,"unitPrice":0.10},{"unitPrice":0.07}]}
                                                                                         -> 201 {"id":"524d2218-..."}
POST /api/subscriptions  {"customerId":"921ca3d1-...","planVersionId":"524d2218-...","startsAt":"2026-12-01T00:00:00Z"}
                                                                                         -> 201

# The 12,000-unit fixture
POST /api/usage-events   {"eventId":"evt-12000","customerId":"921ca3d1-...","metricId":"b195f1f0-...",
                          "quantity":12000,"occurredAt":"2026-12-19T10:00:00Z","metadata":{"model":"small"}}
-> 202 {"id":"68811cc7-...","eventId":"evt-12000","status":"PENDING_PROCESSING","duplicate":false,"late":false,...}

# Same request again
-> 202 {"id":"68811cc7-...","eventId":"evt-12000","status":"PENDING_PROCESSING","duplicate":true,...}

# Same eventId, quantity 12001
-> 409 {"code":"EVENT_ID_CONFLICT","message":"This eventId was already used with different data",...}

# The price, with evidence
GET /api/plans/524d2218-.../quote?quantity=12000
-> 200 {"planVersionId":"524d2218-...","planCode":"standard","version":1,"currency":"INR","quantity":12000,
        "lines":[{"fromUnit":1,"toUnit":1000,"quantity":1000,"unitPrice":0.000000,"subtotal":0.000000},
                 {"fromUnit":1001,"toUnit":10000,"quantity":9000,"unitPrice":0.100000,"subtotal":900.000000},
                 {"fromUnit":10001,"toUnit":null,"quantity":2000,"unitPrice":0.070000,"subtotal":140.000000}],
        "total":1040.00,"rateScale":6,"moneyScale":2,"roundingMode":"HALF_UP",
        "roundingRule":"Tier subtotals are exact. Only the final total is rounded, once."}
```

Tier rates and subtotals keep the 6 stored decimals because they are not rounded. Only `total` has 2 decimals.

## Late events (decided now, built on Day 5)
Usage that arrives after its billing period was closed is kept, never dropped, and marked `late = true`. It does not change an
invoice that was already issued; Day 5 bills it as a separate adjustment. Day 2 stores both `occurred_at` and `received_at`, so
that later step has the evidence it needs.

## Commands run (20 Dec 2026, local)
```sh
TEST_DB_URL=jdbc:postgresql://localhost:5432/metermind_test mvn -B verify
# PricingTest:    Tests run: 11, Failures: 0, Errors: 0, Skipped: 0
# PeriodsTest:    Tests run: 4,  Failures: 0, Errors: 0, Skipped: 0
# Day2LedgerTest: Tests run: 14, Failures: 0, Errors: 0, Skipped: 0
```
PostgreSQL 16, Redis 7 and Kafka 4.1.0 were running for real; nothing here is mocked.

## Acceptance checks
| Check | Test | Result |
|---|---|---|
| 12,000 units cost INR 1,040.00 (1,000 free, 9,000 at 0.10, 2,000 at 0.07) | `PricingTest.boundaries`, `showsEachTier`, `Day2LedgerTest.twelveThousandUnitsCost1040` | PASS |
| 12,000 units submitted as three ledger events sum to 12,000 and the quote shows plan, currency, tiers, subtotals, rounding | `twelveThousandUnitsInTheLedgerPriceTo1040WithEvidence` | PASS |
| Boundaries 0, 1, 1,000, 1,001, 10,000, 10,001, 12,000 and 1,000,000,000 units | `PricingTest.boundaries` | PASS |
| Rounding happens once on the total, HALF_UP | `roundsOnlyTheTotalHalfUp` | PASS |
| Quantity 0 and negative are rejected | `validation`, `rejectsBadInput` | PASS |
| Identical replay returns the original and stores nothing new; changed data gives 409 | `identicalRetryReturnsOriginalAndChangedDataConflicts` | PASS |
| 12 parallel copies of one event store one row | `concurrentRetriesStoreOneEvent` | PASS |
| A retry with a different correlation ID is still a duplicate | `correlationIdIsNotPartOfTheBusinessHash` | PASS |
| Forced failure after the usage insert leaves neither the usage row nor the outbox row | `forcedFailureLeavesNeitherUsageNorOutbox` | PASS |
| Another tenant cannot use our customer or plan, read our plan, or subscribe our customer | `anotherTenantCannotUseOurCustomerOrPlan`, `planCanBeReadWithItsTiersOnlyByItsOwnTenant`, `subscriptionsNeedMonthBoundariesAndOurOwnCustomer` | PASS |
| `occurredAt` before the subscription, in the future, or older than 120 days is rejected | `validation`, `timestampsAndEventIdsAreChecked` | PASS |
| Bad `eventId` format and too-large metadata are rejected | `timestampsAndEventIdsAreChecked`, `validation` | PASS |
| Inactive metric accepts no new usage; only billing roles of the same tenant can deactivate | `inactiveMetricAcceptsNoNewUsage` | PASS |
| Period start belongs to the period, period end belongs to the next | `PeriodsTest` | PASS |
| Plan change takes effect at the next month boundary | `planChangeTakesEffectAtTheNextMonth` | PASS |
| Ledger rows cannot be edited | `ledgerRowsCannotBeEdited` | PASS |

## Limitations
- One metric per plan version and per invoice.
- No tax.
- Subscriptions are whole UTC months.
- `GET /api/usage-events` returns the latest 200 rows with no paging.

## Read in this order
1. `src/main/java/ai/metermind/billing/Pricing.java`
2. `src/main/resources/db/migration/V2__pricing_and_usage_ledger.sql`
3. `src/main/java/ai/metermind/billing/UsageService.java`
4. `src/test/java/ai/metermind/Day2LedgerTest.java`
