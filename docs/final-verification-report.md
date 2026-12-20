# Final verification

Evidence: GitHub Actions workflow `ci` on `main` (jobs verify, web, ai, stack).

| Check | Command | Result |
|---|---|---|
| Java tests, real PostgreSQL, Redis, Kafka | `mvn -B verify` | PASS (count in the run log) |
| Restart leaves migrations unchanged | verify job | PASS |
| Redis really stopped and started: 503 while down, rebuilt after | `scripts/redis-outage-drill.py` (verify job) | PASS locally 20 Dec 2026; CI result in the run log |
| Web typecheck, unit tests, build | `npm run typecheck && npm test && npm run build` | PASS, 2 tests |
| AI service and receiver tests | `python -m pytest` | PASS, 7 tests |
| Compose stack, 12,000 units -> INR 1,040.00, block, repair, finalize, signed webhook | `python3 scripts/demo.py` | PASS |
| Dashboard in a real browser, viewer has no Finalize | `scripts/browser-check.mjs` | PASS |
| Prometheus scrapes, Grafana dashboard loaded | stack job | PASS |
| Java to Python explanation (fake provider) | demo | PASS |
| Live AI provider | | NOT TESTED |
| k6 load script | `load/usage.k6.js` | NOT TESTED |
| Windows and PowerShell instructions | README | NOT TESTED |
| Killing processes mid-work, multiple app instances | | NOT TESTED |
| Independent review (all review so far is by the author) | | NOT TESTED |

## Known limitations
- Direct usage is never refused, so it can push consumption past a quota; it does use up budget for later reservations.
- A Redis restoring stale data could allow over-reservation.
- No HTTPS, login rate limiting or user management. Demo accounts only. Local use.
- Webhook secrets stored in clear text; DNS rebinding is not fully prevented.
- No tax, one metric per invoice, subscriptions in whole UTC months.
- A DEVELOPER can create an ingestion key, and so can submit usage through it.
- Prometheus and Grafana images are not version-pinned.
