# Day 5: invoices and Revenue Integrity Guard

## Goal
Turn a month of usage into an invoice you can audit, and refuse to finalize it when the ledger, the aggregate,
the quota evidence and the invoice do not agree at the same cutoff.

## Closing a billing period
- **Period:** one UTC calendar month, start included, end excluded (`2026-11-01T00:00:00Z` up to but not
  including `2026-12-01T00:00:00Z`). Only a month that has ended can be closed.
- **Cutoff:** the moment the draft is created. It is stored on the invoice.
- **Eligible usage:** every usage event of that tenant, customer, metric and month that was accepted before the
  cutoff (`late = false`).
- **Processing must be finished first.** If any eligible event has not reached the aggregate yet (pending,
  leased, retrying or dead in the outbox), the draft is refused with `409 PROCESSING_INCOMPLETE`.
- **No event slips through the cutoff.** Accepting usage holds a shared lock on the period row; closing takes an
  exclusive lock on it. So an event is either fully accepted before closure (and must be processed, or the draft
  is refused) or it waits, sees the period `CLOSED`, and is stored with `late = true`.
- **Late usage is kept, never dropped.** It never changes the issued invoice. `POST /api/invoices/{id}/adjustments`
  bills it as a separate, linked `ADJUSTMENT` document: it prices the whole month again and charges only the difference.

## Invoice states
| From | To | Action | Who | Condition |
|---|---|---|---|---|
| (none) | DRAFT | `POST /api/invoices` | TENANT_ADMIN, BILLING_MANAGER | month ended, all eligible usage processed; a second call returns the same invoice |
| DRAFT, BLOCKED, READY_TO_FINALIZE | RECONCILING | `POST /api/invoices/{id}/reconcile` | same | not finalized |
| RECONCILING | BLOCKED | (same call) | the guard | any BLOCK check failed |
| RECONCILING | READY_TO_FINALIZE | (same call) | the guard | no BLOCK check failed |
| READY_TO_FINALIZE | FINALIZED | `POST /api/invoices/{id}/finalize` | TENANT_ADMIN, BILLING_MANAGER | the last run is not stale and all checks pass again inside the finalizing transaction |
| READY_TO_FINALIZE | DRAFT | (same call) | the guard | evidence changed since the run: answered `409 STALE_RECONCILIATION` |
| DRAFT, BLOCKED, READY_TO_FINALIZE | DRAFT | `POST /api/invoices/{id}/repair` | TENANT_ADMIN, BILLING_MANAGER | not finalized; the old pass is thrown away |
| FINALIZED | (none) | | | final; database triggers refuse any update or delete |

**Only one original invoice.** A unique index allows one `ORIGINAL` invoice per tenant, customer, metric and month.
Drafting locks the period row; finalizing locks the invoice row (`SELECT ... FOR UPDATE`). So 8 drafts at once
return the same invoice, and 8 finalizations at once finalize it once.

## What an invoice stores (its calculation snapshot)
Customer, metric, its unit, subscription, exact plan version, currency, quantity, total, tax (0, no tax yet),
rate scale (6), money scale (2), rounding point (`INVOICE_TOTAL`) and mode (`HALF_UP`), the cutoff, the aggregate
revision at the cutoff, and a ledger checkpoint (number of eligible events and when the newest was received).
Each tier line stores its first and last unit, quantity, rate and exact subtotal.

## The 12,000-unit invoice (observed, local, 21 Dec 2026)
| Units | Count | Rate (INR) | Subtotal (INR) |
|---|---|---|---|
| 1 to 1,000 | 1,000 | 0.00 | 0.00 |
| 1,001 to 10,000 | 9,000 | 0.10 | 900.00 |
| 10,001 and up | 2,000 | 0.07 | 140.00 |
| **Total before tax** | **12,000** | | **1,040.00** |

## The Revenue Integrity Guard
Every check compares two independent records of the same tenant, customer, metric and month at the same cutoff.
Each run is saved with its time, who ran it, the invoice revision, the aggregate revision, the ledger checkpoint and
the plan version it saw. Each finding is saved with its name, severity, outcome, expected, actual, difference and evidence.

| Check | Severity | Why it exists |
|---|---|---|
| `LEDGER_VS_AGGREGATE` | BLOCK | The fast running total could have missed or double-counted a Kafka message |
| `LEDGER_VS_INVOICE_QUANTITY` | BLOCK | The invoice must bill exactly the eligible usage |
| `PRICE_RECALCULATION` | BLOCK | Pricing the ledger again with the same plan version must give the same total |
| `LINE_RECALCULATION` | BLOCK | It must also give the same tier lines, so the bill shows the same working |
| `QUOTA_SETTLEMENT` | BLOCK | Units of committed reservations must equal reservation usage (`rsv:`) in the ledger. `NOT_COMPARABLE` when the month had none |
| `LIVE_REDIS_COUNTER` | INFO | Always `NOT_COMPARABLE`: the live counter is for the current month, includes held reservations and has no cutoff, so comparing it would pretend to agree |

**When a pass goes stale.** A passing run only describes the evidence it saw. Finalizing checks, inside its own
transaction, that the invoice revision, the aggregate revision, the plan version and the ledger checkpoint are all
unchanged, and runs every check again. If anything differs it answers `409 STALE_RECONCILIATION` and moves the
invoice back to DRAFT. An old screen or a cached PASS is never trusted.

## Repair (derived data only)
- `GET /api/invoices/{id}/repair-preview` shows the aggregate now, the aggregate after a rebuild, and the difference.
- `POST /api/invoices/{id}/repair` with a reason rebuilds **only the aggregate** from the immutable ledger.
  Raw usage and finalized invoices are never edited.
- Each repair records who asked, the reason, the quantity and revision before and after, and the result.
- A repair bumps the invoice revision and throws away the old pass, so a fresh reconciliation is required.

## The full demonstration (observed, local, 21 Dec 2026, IDs shortened)
```sh
# 1. Draft for November (12,000 requests were sent on 20 Nov)
POST /api/invoices {"customerId":"3c9c...","metricId":"d9cb...","periodStart":"2026-11-01"}
-> {"id":"c6be...","state":"DRAFT","quantity":12000,"total":1040.00,"currency":"INR","unit":"request",
    "rateScale":6,"moneyScale":2,"roundingMode":"HALF_UP","roundingPoint":"INVOICE_TOTAL","taxTotal":0.00,
    "sourceAggregateRevision":1,"ledgerEventCount":1,...}

# 2. The tier lines (GET /api/invoices/c6be...)
-> 1-1000: 1000 x 0.00 = 0 | 1001-10000: 9000 x 0.10 = 900 | 10001+: 2000 x 0.07 = 140

# 3. Deliberate test mismatch (not a real incident)
psql -c "UPDATE usage_aggregates SET quantity = 11950, revision = revision + 1 WHERE customer_id = '3c9c...'"

# 4. Reconcile
POST /api/invoices/c6be.../reconcile
-> {"outcome":"BLOCKED","aggregateRevision":2,"findings":[
     {"check":"LEDGER_VS_AGGREGATE","severity":"BLOCK","outcome":"FAIL","expected":"12000","actual":"11950","difference":"-50"},
     {"check":"LEDGER_VS_INVOICE_QUANTITY","outcome":"PASS"}, {"check":"PRICE_RECALCULATION","outcome":"PASS"},
     {"check":"LINE_RECALCULATION","outcome":"PASS"}, {"check":"QUOTA_SETTLEMENT","outcome":"NOT_COMPARABLE"},
     {"check":"LIVE_REDIS_COUNTER","severity":"INFO","outcome":"NOT_COMPARABLE"}]}

# 5. Finalize is refused
POST /api/invoices/c6be.../finalize   -> 409 {"code":"INVOICE_BLOCKED","message":"A passing reconciliation is required"}

# 6. Preview and run the repair
GET  /api/invoices/c6be.../repair-preview -> {"aggregateNow":11950,"aggregateAfterRepair":12000,"difference":50,"revision":2}
POST /api/invoices/c6be.../repair {"reason":"demo: aggregate lost 50 units"} -> {"before":11950,"after":12000,"revision":3}

# 7. The old pass is gone; a fresh run is needed
POST /api/invoices/c6be.../finalize   -> 409 {"code":"NOT_RECONCILED"}
POST /api/invoices/c6be.../reconcile  -> {"outcome":"PASS",...}
POST /api/invoices/c6be.../finalize   -> 200 {"state":"FINALIZED","total":1040.00,"reconciledAggregateRevision":3,...}

# 8. Immutability
psql -c "UPDATE invoices SET total = 1 WHERE id = 'c6be...'"
-> ERROR:  finalized invoices are immutable

# 9. Late usage becomes a linked adjustment
POST /api/usage-events {"eventId":"nov-late","quantity":100,"occurredAt":"2026-11-25T10:00:00Z",...} -> 202 {"late":true}
POST /api/invoices/c6be.../adjustments
-> {"kind":"ADJUSTMENT","adjustsInvoiceId":"c6be...","state":"FINALIZED","quantity":100,"total":7.00,...}
```

## Words explained
- **Cutoff:** the exact moment that decides which usage belongs to this invoice.
- **Immutable invoice:** once finalized, the database refuses any change to it or its lines.
- **Adjustment:** a new document linked to the original, used to add or correct amounts without rewriting it.
- **Reconciliation:** comparing independent records that should describe the same quantity and amount.
- **Source revision:** a version number or checkpoint that says exactly which state was checked.
- **Stale result:** a result that was true once but can no longer be trusted because what it checked has changed.
- **Optimistic locking:** remembering the version you read and refusing to save if it changed meanwhile. Here the
  run remembers revisions and the ledger checkpoint, and finalize refuses if any changed. Row locks
  (`FOR UPDATE`) and a unique index handle the concurrency.
- **Repair:** rebuilding derived data (the aggregate) from the source of truth (the ledger), with a record of who and why.

## Commands run (21 Dec 2026, local)
Java 21, PostgreSQL 16, Redis 7, Kafka 4.1.0.
```sh
TEST_DB_URL=jdbc:postgresql://localhost:5432/metermind_test mvn -B verify
# Day5InvoiceTest: Tests run: 11, Failures: 0, Errors: 0, Skipped: 0
# Closure race: 412 units billed, 53 units late     (the split changes run to run; the total is always 465)
# All tests: Tests run: 72, Failures: 0, Errors: 0, Skipped: 0
```

## Acceptance checks
| Check | Test | Result |
|---|---|---|
| 12,000 units make a draft of INR 1,040.00, with every tier line and the full calculation snapshot | `draftKeepsTheWholeCalculationAndRebuildsTheSame` | PASS |
| Rebuilding from the same evidence gives the same total and the same lines | `draftKeepsTheWholeCalculationAndRebuildsTheSame` (`PRICE_RECALCULATION`, `LINE_RECALCULATION`) | PASS |
| Ledger 12,000, aggregate 11,950: BLOCKED and finalize refused | `mismatchBlocksThenRepairAllowsExactlyOneImmutableInvoice` | PASS |
| Repair preview shows 50; repair rebuilds from the ledger, invalidates the pass; a fresh PASS allows finalize | same | PASS |
| Repair records who, why, revisions and result, and leaves raw usage untouched; viewer and other tenant cannot repair | `repairIsRecordedWithWhoWhyAndRevisions` | PASS |
| After a PASS, a new aggregate revision makes it stale | `passBecomesStaleWhenEvidenceChanges` | PASS |
| After a PASS, a new invoice revision or a new eligible ledger row makes it stale | `passBecomesStaleWhenTheInvoiceOrLedgerChanges` | PASS |
| 8 finalizations at once issue one original invoice | `mismatchBlocksThenRepairAllowsExactlyOneImmutableInvoice` | PASS |
| 8 drafts at once create one original invoice | `concurrentDraftsCreateOneOriginalInvoice` | PASS |
| Finalized invoice and line amounts cannot be updated or deleted | `mismatchBlocksThenRepairAllowsExactlyOneImmutableInvoice` | PASS |
| A period cannot close while usage is still being processed | `periodCannotCloseWhileUsageIsStillBeingProcessed` | PASS |
| Usage arriving during closure is billed or kept as late, never lost (465 units every time) | `usageArrivingDuringClosureIsEitherBilledOrLateNeverLost` | PASS |
| Late usage becomes a linked adjustment (100 units = INR 7.00); the original stays INR 1,040.00 | `lateUsageBecomesALinkedAdjustment` | PASS |
| Reservation usage with no committed reservation blocks finalization | `reservationUsageWithoutACommittedReservationBlocks` | PASS |
| Viewer and other tenants cannot draft, reconcile, finalize or adjust | `viewerAndOtherTenantCannotAct` | PASS |
| Live Redis counter compared to the invoice | | NOT_COMPARABLE (different month, scope and cutoff) |
| Quota settlement with real committed reservations in a closed month | | NOT TESTED end to end (reservations are always for the current month, which cannot be invoiced yet; tested with deliberate test data instead) |

## Limitations
- No tax. One metric per invoice. Subscriptions are whole UTC months.
- An adjustment is finalized at once, without its own reconciliation run.
- Invoices created before 21 Dec 2026 have no calculation snapshot or ledger checkpoint; their next finalize treats
  the old pass as stale and asks for a fresh reconciliation.

## Read first
1. `src/main/java/ai/metermind/invoice/InvoiceService.java`
2. `src/main/resources/db/migration/V5__invoices.sql` and `V8__invoice_snapshot_and_source_revisions.sql`
3. `src/test/java/ai/metermind/Day5InvoiceTest.java`
