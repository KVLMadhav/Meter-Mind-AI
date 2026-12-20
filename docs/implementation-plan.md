# Seven-day plan
Tick an item only after its acceptance check has passed. The note says where the evidence is.

- [x] 1. Foundation and tenant security. Re-checked against the workbook on 20 Dec 2026: 9 tests PASS on real PostgreSQL, plus the migration restart check ([report](daily-reports/day-1.md)).
- [x] 2. Plans, pricing and usage ledger (12,000 units = INR 1,040.00). Gaps closed and re-checked on 20 Dec 2026: 29 tests PASS ([report](daily-reports/day-2.md)).
- [ ] 3. Kafka outbox and aggregates. Built earlier; being re-checked against the workbook.
- [ ] 4. Redis quotas and concurrency. Built earlier; known gaps: direct usage bypasses quotas, Redis outage only simulated, commit racing expiry untested.
- [x] 5. Invoices and Revenue Integrity Guard
- [x] 6. Dashboard, webhooks and operations (includes the web login deferred from Day 1)
- [x] 7. AI investigator, final tests and handover
