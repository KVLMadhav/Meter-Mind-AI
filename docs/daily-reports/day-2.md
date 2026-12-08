# Day 2: plans, pricing and usage ledger

## What exists
Metrics, immutable plan versions with graduated tiers, monthly UTC subscriptions, a quote endpoint,
and `POST /api/usage-events`, which stores the usage row and an outbox row in one transaction.

## 12,000-unit calculation (INR)
| Units | Count | Rate | Subtotal |
|---|---|---|---|
| 1 to 1,000 | 1,000 | 0.00 | 0.00 |
| 1,001 to 10,000 | 9,000 | 0.10 | 900.00 |
| above 10,000 | 2,000 | 0.07 | 140.00 |
| **Total before tax** | | | **1,040.00** |

Rates keep 6 decimals, subtotals are exact, only the total is rounded, once, HALF_UP to 2 decimals. No tax.

## Rules
- Same `eventId` and same business data returns the original. Different data returns 409. `UNIQUE (tenant_id, event_id)` enforces it.
- Periods are UTC calendar months, start inclusive, end exclusive. Plan changes therefore take effect at a month boundary.
- Usage rows, plan versions and tiers cannot be updated or deleted (database triggers).
- `occurredAt` may be up to 120 days old. Late usage (period already closed) is kept and flagged; Day 5 bills it as an adjustment.
- 202 `PENDING_PROCESSING` means stored, not aggregated.

Tests: `PricingTest`, `Day2LedgerTest`. Results: see `docs/final-verification-report.md`.
