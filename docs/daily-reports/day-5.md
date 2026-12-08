# Day 5: invoices and Revenue Integrity Guard

## States
| From | Action | To |
|---|---|---|
| none | draft (closes the period) | DRAFT |
| DRAFT, BLOCKED, READY | reconcile | BLOCKED or READY_TO_FINALIZE |
| READY | finalize, evidence unchanged | FINALIZED |
| READY | finalize, evidence changed | DRAFT (409 stale) |
| not finalized | repair aggregate | DRAFT |

Only TENANT_ADMIN and BILLING_MANAGER may act.

## Closure and late usage
Closure locks the period row, so it waits for usage being accepted. It refuses while any event is
unprocessed. Usage arriving later is stored as `late` and billed by `POST /api/invoices/{id}/adjustments`,
which prices the whole month and charges the difference. Issued invoices never change (database triggers).

## Guard checks
Ledger vs aggregate, ledger vs invoice quantity, price recalculation, and quota settlement
(`NOT_COMPARABLE` without reservations). The live Redis counter is always `NOT_COMPARABLE`.
Finalizing re-runs the checks inside the same transaction.

## Demonstrated mismatch (deliberate test corruption, not an incident)
Ledger 12,000, aggregate set to 11,950 -> BLOCKED -> preview shows 50 -> rebuild -> PASS -> one invoice of INR 1,040.00.

No tax. One metric per invoice. Tests: `Day5InvoiceTest`.
