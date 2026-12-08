# Day 4: Redis quotas

Reserve before the work, commit after success, release after cancel. Limits apply to the current UTC month.

## States
| From | To | How |
|---|---|---|
| new | HELD / DENIED | reserve |
| HELD | COMMITTED | commit (records usage event `rsv:<id>`) |
| HELD | RELEASED | release |
| HELD | EXPIRED | background sweep |

Responses: 429 `QUOTA_EXCEEDED`, 503 `QUOTA_UNAVAILABLE`, 409 conflict.

## Redis and PostgreSQL failure windows
| Failure | Effect | Recovery |
|---|---|---|
| Redis down during reserve | transaction rolls back, 503 | retry |
| Redis holds, PostgreSQL commit fails | counter too high | rebuild |
| Release or expiry committed, Redis update fails | counter too high | rebuild |
| Redis times out but runs the command later | counter too high (seen in testing) | rebuild |
| Counter lost (restart) | 503 until rebuilt | `POST /api/quotas/rebuild` |

## What the guarantee does not cover
- Direct `POST /api/usage-events` is not limited by quota. It exists so completed work is never lost,
  including a commit that arrives after expiry (the client then submits a usage event).
- A Redis that restores an **old** snapshot or fails over to a stale replica could count too little.
  Local Redis has persistence off for this reason. Production would need a counter generation check.
- Tested on one Redis and one application instance.

Tests: `Day4QuotaTest` (50 parallel requests, limit 2, exactly 2 held).
