# Load test and failure drills

Every number here is in a file under [raw/](raw/). Nothing is estimated.

**Where it ran.** GitHub Actions hosted runners, 25 Dec 2026: 4 virtual CPUs, 16,758,362,112 bytes of memory for
Docker, Linux. The app, PostgreSQL, Redis, Kafka and k6 all shared that one machine, so these are numbers for the
whole system on a small box, not the limit of the API. GitHub gives each run a different processor (named in each raw
file), so compare numbers only inside one file, or between the two `relay-*` files, which ran on one machine.

## Load: sending usage
`scripts/load_test.py`, k6 2.1.0, after a 15 s warm-up. Each virtual user sends one event at a time without pausing.
One request in 20 is a deliberate retry of the event just sent. The customer has a quota, so Redis is used too.

| Virtual users, 30 s | p50 | p95 | p99 | Requests/s | Errors | New events accepted | Retries absorbed |
|---|---|---|---|---|---|---|---|
| 10 | 3.92 ms | 8.06 ms | 12.66 ms | 2,149.2 | 0 | 61,410 | 3,075 |
| 50 | 19.10 ms | 47.11 ms | 101.07 ms | 2,253.7 | 0 | 64,406 | 3,243 |

Five times the users gave about the same throughput and five times the latency: at 10 users the machine is already full.

| Check after the load | 10 users | 50 users |
|---|---|---|
| Ledger events = accepted events | 61,410 = 61,410 | 64,406 = 64,406 |
| Same event ID stored twice | 0 | 0 |
| Aggregate units = ledger units | yes | yes |
| Redis quota counter = ledger units | yes | yes |
| Events still waiting when the load stopped | 34,409 | 58,776 |
| Seconds until all of them were aggregated | 9.5 | 16.4 |

Usage is accepted faster than it is aggregated, so a burst builds a backlog that then drains.
Raw: [after-fix-load.json](raw/after-fix-load.json) (commit c7128a1).

## What the load test led to: the outbox relay
The relay sent one row to Kafka, waited for the acknowledgement, then sent the next. Now it sends a batch of up to
200 and waits once. Same machine, same code except `OutboxRelay.java`, 10 users for 10 s:

| | One at a time | Batched |
|---|---|---|
| Events waiting when the load stopped | 4,482 | 1,671 |
| Seconds until all were aggregated | 107.5 | 2.2 |
| Aggregated per second after the load | 41.7 | 759.5 |

The warm-up was only 2 s here, so the app was still slow (about 500 requests/s). Use this table for the comparison
and the first table for speed. Raw: [relay-one-at-a-time-load.json](raw/relay-one-at-a-time-load.json),
[relay-batched-load.json](raw/relay-batched-load.json).

## Crash drill
`scripts/failure_drills.py crash`: 32 clients send usage while the app is killed (SIGKILL) and restarted five times.
A client repeats an event with the same ID until it gets an answer.

| | Before the fix | After the fix |
|---|---|---|
| Events acknowledged to clients | 14,571 | 18,228 |
| Events in the ledger | 14,571 | 18,228 |
| Stored just before a crash, answer never sent, safely retried | 85 | 17 |
| Aggregate units = ledger units | yes | yes |
| **Quota counter minus ledger** | **-204 units (unsafe)** | **+30 units (safe)** |
| Quota counter after a rebuild | exact | exact |

No event was lost or doubled in either run. The quota counter was wrong: usage was committed to PostgreSQL first and
counted in Redis after, so a crash in between lost the count for good, because the retry is a duplicate. Now Redis is
counted first, so a crash can only leave the counter too high.
Raw: [before-fix-crash.json](raw/before-fix-crash.json), [after-fix-crash.json](raw/after-fix-crash.json).

## Two instances
`scripts/failure_drills.py instances`: two app instances share PostgreSQL, Redis and Kafka. 40 clients reserve and
commit one unit at a time on both, while two more clients keep rebuilding the counter.

| Limit | Approved before the fix | Approved after the fix |
|---|---|---|
| 200 | 201 | 200 |
| 300 | 301 | 300 |
| 400 | 403 | 400 |

Before the fix a rebuild could read the ledger, then a reservation was committed, then the rebuild read the held
reservations: that unit was in neither answer. Commits and direct usage now hold the lock that a rebuild needs.
Also checked: 1,500 events sent to both instances at once (3,000 requests) were stored and aggregated 1,500 times.
Raw: [before-fix-instances.json](raw/before-fix-instances.json), [after-fix-instances.json](raw/after-fix-instances.json).

## Not tested
A long run (hours), more than one customer at a time, k6 on a separate machine, killing PostgreSQL or Kafka, more than
two instances, and any network failure between services.

## Run it yourself
```sh
docker compose up -d --build
python3 scripts/load_test.py
python3 scripts/failure_drills.py crash
python3 scripts/failure_drills.py instances
```
