# Day 4: Redis quotas and concurrency

## Goal
Stop callers from reserving more than a quota allows, even when many requests arrive at once.
PostgreSQL keeps the durable evidence; Redis is the fast counter. When the counter cannot be trusted, the answer is
"no" (503), never a guess.

## The workflow
1. **Reserve** before the client does its external work: `POST /api/quotas/reservations`.
2. **Commit** when the work succeeded: `POST /api/quotas/reservations/{id}/commit`. MeterMind records one usage
   event, with ID `rsv:<reservationId>`.
3. **Release** when the work was cancelled: `POST /api/quotas/reservations/{id}/release`.
4. If the client disappears, the hold **expires** after its `ttlSeconds` (default 300, at most 3600).

Quotas are per tenant, customer, metric and current UTC month.

**Consumed budget = all usage in the ledger for that month + reservations still HELD.**
"All usage" includes usage sent straight to `POST /api/usage-events`, so sending usage directly does not dodge the
quota. That usage has already happened, so it is never refused, but it uses up budget and later reservations see
less room. (Before 20 Dec 2026 direct usage did not count at all.)

## Reservation states
| From | To | Caused by | Notes |
|---|---|---|---|
| (new) | HELD | reserve, enough room | the Lua script took the units |
| (new) | DENIED | reserve, not enough room | answered 429 `QUOTA_EXCEEDED`; kept as evidence |
| HELD | COMMITTED | commit before `expiresAt` | linked to exactly one usage event |
| HELD | RELEASED | release | units go back |
| HELD | EXPIRED | background sweep after `expiresAt` | units go back |
| COMMITTED, RELEASED, EXPIRED | (none) | | final; a later commit or release gets 409 `RESERVATION_NOT_HELD` |

Every change is also written to `reservation_audit`. Reserve, commit, release and expiry are idempotent: the same
request again returns the same reservation (`reason` tells you which case it was: `RESERVED`, `REPLAYED`,
`COMMITTED`, `ALREADY_COMMITTED`, `RELEASED`, `ALREADY_RELEASED`). The same `reservationId` with different data
gets 409 `RESERVATION_CONFLICT`.

**Commit, release and expiry race safely.** All three lock the same reservation row (`SELECT ... FOR UPDATE`), so one
wins and the others see the final state. **Commit racing expiry:** the deadline decides, not timing. A commit at or
after `expiresAt` is refused even if the sweeper has not run yet. A client whose work may take longer than the hold
should ask for a longer `ttlSeconds`; if the hold expired anyway and the work happened, it submits the usage as a
normal usage event, which is recorded and counted against the quota.

## How over-reservation is prevented
One Lua script in Redis checks `used + quantity <= limit` and adds the hold in the same step. Redis runs a script as
one indivisible operation, so two requests can never both see the last free unit. The key is
`mm:quota:<tenant>:<customer>:<metric>:<month>`, so one tenant can never touch another tenant's counter.

## Redis and PostgreSQL failure windows
Redis and PostgreSQL cannot share one transaction. This is every place where one can succeed and the other fail:

| What fails | Effect on the counter | What happens |
|---|---|---|
| Redis down or too slow during reserve | unknown | 503 `QUOTA_UNAVAILABLE`; PostgreSQL rolls back; the scope goes into `quota_recovery_queue` |
| Redis took the hold, then PostgreSQL failed to commit | too high (a phantom hold) | safe; the next rebuild (by hand or from the queue) removes it |
| Redis ran a timed-out command late | too high | safe; scope queued, rebuilt |
| Release or expiry committed, Redis update failed | too high | safe; scope queued (`RELEASE_NOT_APPLIED`), rebuilt |
| Direct usage stored, Redis update failed | **too low** | scope queued (`DIRECT_USAGE_NOT_COUNTED`); every new reservation gets 503 until the rebuild |
| Counter lost (Redis restarted empty) | missing | 503 and queued (`COUNTER_MISSING`), unless PostgreSQL shows the month has no usage and no holds at all |

**Recovery queue.** `quota_recovery_queue` lists scopes whose counter may be wrong. While a scope is listed, reserving
is refused with 503 (fail closed). A background job (`QuotaService.reconcile`, every 2 seconds) rebuilds each listed
counter from PostgreSQL. If Redis is still down it keeps trying. `POST /api/quotas/rebuild` does the same by hand.

**A rebuild** reads the limit, the ledger total and the HELD reservations, under an exclusive advisory lock that waits
for any reservation in progress, then replaces the Redis counter in one script. A counter is never started at zero
unless PostgreSQL proves the month has no usage and no holds.

**The dashboard cache is separate.** Nothing else is stored under `mm:quota:*`.

## Endpoints
| Method and path | Who | Returns |
|---|---|---|
| `PUT /api/quotas` `{"customerId","metricId","limit"}` | TENANT_ADMIN, BILLING_MANAGER | status |
| `GET /api/quotas?customerId=&metricId=` | any role | `limit`, `remaining` (null when not known), `available`, `recoveryPending`, `recoveryReason` |
| `POST /api/quotas/reservations` `{"reservationId","customerId","metricId","quantity","ttlSeconds"}` | billing roles or `usage:write` key | reservation, `state`, `expiresAt`, `remaining`, `reason` |
| `POST /api/quotas/reservations/{id}/commit` `{"occurredAt"}` (optional) | same | same |
| `POST /api/quotas/reservations/{id}/release` | same | same |
| `POST /api/quotas/rebuild` `{"customerId","metricId"}` | TENANT_ADMIN, BILLING_MANAGER | status |

Errors: 429 `QUOTA_EXCEEDED` (no room), 503 `QUOTA_UNAVAILABLE` (cannot prove there is room), 409 `RESERVATION_CONFLICT`,
409 `RESERVATION_NOT_HELD`, 409 `PERIOD_MISMATCH`, 404 `NOT_FOUND`.

Metrics: `metermind_quota_decisions_total{result=...}` with result `allowed`, `denied`, `replay`, `conflict`, `expired`,
`recovery_required`, `redis_failure`, `rebuilt`, `rebuild_failed`. No tenant or customer labels.

## Demo commands
```sh
# Limit 5 for one customer and metric
curl -X PUT localhost:8080/api/quotas -H "Authorization: Bearer $T" -H 'Content-Type: application/json' \
  -d '{"customerId":"<c>","metricId":"<m>","limit":5}'
# Reserve 2  -> 200 {"reservationId":"job-1","state":"HELD","remaining":3,"reason":"RESERVED",...}
curl -X POST localhost:8080/api/quotas/reservations -H "Authorization: Bearer $T" -H 'Content-Type: application/json' \
  -d '{"reservationId":"job-1","customerId":"<c>","metricId":"<m>","quantity":2,"ttlSeconds":600}'
# Commit     -> 200 {"state":"COMMITTED","usageEventId":"...","reason":"COMMITTED",...}
curl -X POST localhost:8080/api/quotas/reservations/job-1/commit -H "Authorization: Bearer $T"
# Or release -> 200 {"state":"RELEASED","reason":"RELEASED",...}
curl -X POST localhost:8080/api/quotas/reservations/job-1/release -H "Authorization: Bearer $T"
# Status
curl "localhost:8080/api/quotas?customerId=<c>&metricId=<m>" -H "Authorization: Bearer $T"
```

**Safe Redis outage drill** (`scripts/redis-outage-drill.py`, also a step in the CI `verify` job). It really stops
Redis, checks the answers, starts Redis again empty, and checks the rebuild. Local run on 20 Dec 2026:
```
$ METERMIND_DEMO_PASSWORD=... REDIS_STOP="redis-cli shutdown nosave" \
  REDIS_START="redis-server --daemonize yes --save '' --appendonly no" python3 scripts/redis-outage-drill.py
PASS  Redis up: reserve 2 of 5  HTTP 200, remaining 3
PASS  Redis down: reserve is refused with 503, not approved  HTTP 503 QUOTA_UNAVAILABLE
PASS  Redis down: usage is still stored in the ledger  HTTP 202
PASS  Redis down: status says the quota is not available  {... "available": false, "recoveryPending": true,
      "recoveryReason": "DIRECT_USAGE_NOT_COUNTED"}
PASS  Redis back: counter rebuilt from PostgreSQL, reserve 1 allowed  HTTP 200
PASS  Redis back: remaining is 1 (2 held + 1 used + 1 held)
PASS  Redis back: reserve 2 with 1 left is refused with 429  HTTP 429 QUOTA_EXCEEDED
Drill result: PASS
```

## Words explained
- **Redis:** an in-memory data store, very fast, used here only for the live counter.
- **Lua script:** a small program Redis runs as one step, so nothing else can happen in the middle.
- **Atomic operation:** one that others see as a single step, never half-done.
- **Race condition:** a bug where the result depends on which of two requests runs first.
- **Reservation:** a hold on budget before the work runs.
- **Expiry:** a hold ends by itself after its time is up, so a client that disappears cannot keep budget forever.
- **Recovery:** rebuilding the counter from PostgreSQL, the durable record, when Redis may be wrong.
- **Cache:** a fast copy that may be stale. The quota counter is not treated as a harmless cache: when it is in doubt, we refuse.
- **Fail closed:** when we cannot prove an action is allowed, we refuse it.

## Commands run (20 Dec 2026, local)
```sh
TEST_DB_URL=jdbc:postgresql://localhost:5432/metermind_test mvn -B verify
# Day4QuotaTest: Tests run: 12, Failures: 0, Errors: 0, Skipped: 0
# Commit racing expiry: 2 rounds committed, 8 rounds expired
```
All against a real Redis 7 and PostgreSQL 16. No Redis method is mocked.

## Acceptance checks
| Check | Test | Result |
|---|---|---|
| 50 parallel one-unit reservations with 2 units left: exactly 2 held, 48 get 429, remaining 0 | `fiftyRequestsForTwoUnitsAllocateExactlyTwo` | PASS |
| 10 parallel retries of one reservation take its units once; replay says `REPLAYED`; changed data gives 409 | `retriesDoNotReserveTwiceAndChangedRetryConflicts` | PASS |
| Commit racing release, 8 rounds: one 200 and one 409 each time, usage recorded only when commit won | `commitAndReleaseHaveOneWinnerAndUsageIsRecordedOnce` | PASS |
| Commit racing expiry, 10 rounds around the deadline with the sweeper every 50 ms: each round ends COMMITTED with one usage event or EXPIRED with none (2 and 8 this run); counter equals a fresh rebuild | `commitRacingExpiryHasOneDeterministicWinner` | PASS |
| Expired hold frees capacity and cannot be committed | `expiredReservationFreesCapacityAndCannotBeCommitted` | PASS |
| Direct usage uses up budget, is not counted twice on retry, and the rebuild agrees | `directUsageUsesUpBudgetSoItCannotSkipTheQuota` | PASS |
| Redis unresponsive while direct usage arrives: usage stored, scope queued, reservations get 503, background rebuild fixes it | `directUsageThatRedisMissesBlocksReservationsUntilRebuilt` | PASS |
| Redis unresponsive during reserve: 503 | `unresponsiveRedisGives503` | PASS |
| Counter lost: 503 until rebuilt; never started at zero when there is usage | `lostCounterFailsClosedUntilRebuilt` | PASS |
| A new month with nothing used starts its own counter | `aMonthWithNoReservationsStartsItsOwnCounter` | PASS |
| A leftover hold from a timed-out request cannot under-count a larger retry | `leftoverHoldCannotUndercountALargerRetry` | PASS |
| Tenant B cannot reserve on or release tenant A's quota | `otherTenantCannotTouchOurQuota` | PASS |
| Redis really stopped: 503, usage still stored; Redis started empty: rebuilt, correct remaining, 429 when full | `scripts/redis-outage-drill.py` | PASS |

## The exact model these tests cover
One Redis and one application process, with many concurrent requests. Not covered, and not claimed:
- A Redis that restores an **old** snapshot, or fails over to a replica that is behind, could count too little until
  the next rebuild. Local Redis runs with persistence off for this reason. A production version would need a
  counter generation number checked against PostgreSQL.
- Direct usage that arrives while another request reserves the last units can push consumption above the limit,
  because usage that already happened is recorded, not refused. Reservations themselves never go over.
- Several application processes sharing one Redis: NOT TESTED.

## Read first
1. `src/main/java/ai/metermind/quota/QuotaCounter.java` (the Lua scripts)
2. `src/main/java/ai/metermind/quota/QuotaService.java`
3. `src/test/java/ai/metermind/Day4QuotaTest.java`
