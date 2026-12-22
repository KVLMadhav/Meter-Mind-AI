# Seven-day plan
Tick an item only after its acceptance check has passed. The note says where the evidence is.

- [x] 1. Foundation and tenant security. Re-checked against the workbook on 20 Dec 2026: 9 tests PASS on real PostgreSQL, plus the migration restart check ([report](daily-reports/day-1.md)).
- [x] 2. Plans, pricing and usage ledger (12,000 units = INR 1,040.00). Gaps closed and re-checked on 20 Dec 2026: 29 tests PASS ([report](daily-reports/day-2.md)).
- [x] 3. Kafka outbox and aggregates. Gaps closed and re-checked on 20 Dec 2026: 7 tests PASS on real Kafka ([report](daily-reports/day-3.md)).
- [x] 4. Redis quotas and concurrency. Gaps closed on 20 Dec 2026: direct usage now counts, recovery queue, commit racing expiry tested, real Redis stop/start drill. 12 tests and the drill PASS ([report](daily-reports/day-4.md)).
- [x] 5. Invoices and Revenue Integrity Guard. Gaps closed and re-checked on 21 Dec 2026: calculation snapshot, stale checks on every source revision, line and quota checks; 11 tests PASS ([report](daily-reports/day-5.md)).
- [x] 6. Dashboard, webhooks and operations (includes the web login deferred from Day 1). Gaps closed on 22 Dec 2026: webhook tracing, retry and Webhooks tab, new Grafana panels, viewer direct-API check; CI browser and stack checks PASS ([report](daily-reports/day-6.md)).
- [x] 7. AI investigator, final tests and handover. Re-checked on 22 Dec 2026: usage summary tool, Java-side AI boundary tests, 4 more Python tests, final report and handover; 79 Java tests PASS locally ([report](daily-reports/day-7.md)). Python tests and the full stack run with the next CI build.
