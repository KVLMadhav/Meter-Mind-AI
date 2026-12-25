# Progress
One line per phase. This file is the current state; the daily reports are history.

| Phase | Status | Date | Gate | Evidence |
|---|---|---|---|---|
| 1. Baseline and JavaScript web app | done | 25 Dec 2026 | PASS: all checks pass, demo gives INR 1,040.00, no .ts or .tsx files (CI checks this) | [ci-checks.txt](performance/raw/ci-checks.txt) |
| 2. Measure | done | 25 Dec 2026 | PASS: table filled, ledger = accepted events at both levels | [results.md](performance/results.md), [after-fix-load.json](performance/raw/after-fix-load.json) |
| 3. Real AI provider | prepared | 25 Dec 2026 | NOT TESTED: no API key and no approved budget, so no live call was made | `ai-service/live_check.py`, `ai-service/test_app.py` |
| 4. Security limitations | done | 25 Dec 2026 | PASS: secrets unreadable in the database and its files, signing still verifies | `WebhookSecretTest`, `SecurityHardeningTest`, `Day6WebhookTest` |
| 5. Failure drills | done | 25 Dec 2026 | PASS after fixing two bugs that the drills found | [before](performance/raw/before-fix-crash.json) and [after](performance/raw/after-fix-crash.json), [before](performance/raw/before-fix-instances.json) and [after](performance/raw/after-fix-instances.json) |
| 6. Billing correctness | done | 25 Dec 2026 | PASS: new tests pass, rounding rule in [architecture.md](architecture.md) | `PricingEdgeTest`, `FinalizedInvoiceTest` |
| 7. Hand-over | done | 25 Dec 2026 | PASS: the CI `stack` job starts a fresh checkout with the README commands | [ci-checks.txt](performance/raw/ci-checks.txt), [interview-defense.md](interview-defense.md) |

## To finish phase 3
1. Take a model ID and its prices from the provider's site.
2. `cd ai-service && AI_MODEL=... ANTHROPIC_API_KEY=... python live_check.py --input-price ... --output-price ... --budget-usd 0`
   prints the most the run can cost and stops.
3. Run it again with a budget that covers it. It writes `docs/ai/live-explanations.json` with model, tokens, latency
   and a citation check for each of the 10 findings in `ai-service/live_findings.json`.
