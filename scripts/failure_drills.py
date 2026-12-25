#!/usr/bin/env python3
"""Failure drills against the Compose stack.

  python3 scripts/failure_drills.py crash       kill -9 the app five times while 32 clients send usage
  python3 scripts/failure_drills.py instances   two app instances share one database, Redis and Kafka

Results go to docs/performance/raw/<LABEL>-<drill>.json. Exit code 1 means a check failed.
"""
import collections, random, sys, threading, time, uuid
from common import APP, Setup, admin, call, compose, finish, healthy, must, now_iso, sql

SECOND = "http://127.0.0.1:8081"


def in_threads(n, work):
    errors = []

    def guarded(i):
        try:
            work(i)
        except Exception as e:  # a broken client thread must fail the drill, not vanish
            errors.append(repr(e))
    threads = [threading.Thread(target=guarded, args=(i,)) for i in range(n)]
    for t in threads:
        t.start()
    return threads, errors


def join(threads, errors):
    for t in threads:
        t.join()
    assert not errors, errors[:3]


def crash(kills=5, clients=32):
    """Each client keeps retrying an event with the same ID until it gets a 202, as a real client should."""
    healthy()
    setup, stop, lock = Setup("crash", 10**9), threading.Event(), threading.Lock()
    occurred, stats, acked = now_iso(), collections.Counter(), {}

    def client(i):
        rng, n = random.Random(i), 0
        while not stop.is_set():
            event, quantity, tries = f"crash-{setup.run}-{i}-{n}", rng.randint(1, 9), 0
            body = {"eventId": event, "customerId": setup.customer, "metricId": setup.metric,
                    "quantity": quantity, "occurredAt": occurred}
            while True:
                tries += 1
                try:
                    status, answer = call("POST", "/api/usage-events", setup.key, body, timeout=10)
                except (OSError, ValueError):   # refused, reset or cut off half way
                    status = None
                if status == 202:
                    break
                assert status is None or status >= 500, (status, answer)
                with lock:
                    stats["failed_attempts"] += 1
                time.sleep(0.1)
            with lock:
                acked[event] = quantity
                if tries > 1:
                    stats["events_that_needed_a_retry"] += 1
                    if answer["duplicate"]:
                        stats["stored_before_the_crash_but_never_acknowledged"] += 1
            n += 1

    threads, errors = in_threads(clients, client)
    at_kill = []
    for _ in range(kills):
        time.sleep(random.uniform(3, 5))
        compose("kill", "-s", "KILL", "app")
        at_kill.append(setup.counts()["unprocessed"])
        compose("start", "app")
        healthy()
    time.sleep(3)
    stop.set()
    join(threads, errors)
    drained = setup.drain(300)
    after, used = setup.counts(), setup.quota_used()
    units = sum(acked.values())
    must("POST", "/api/quotas/rebuild", admin(), {"customerId": setup.customer, "metricId": setup.metric})
    rebuilt = setup.quota_used()
    result = {"kills": kills, "clients": clients, "acknowledged_events": len(acked), "acknowledged_units": units,
              **{k: stats[k] for k in ("failed_attempts", "events_that_needed_a_retry",
                                       "stored_before_the_crash_but_never_acknowledged")},
              "events_not_yet_aggregated_at_each_kill": at_kill, "seconds_until_all_aggregated": drained, "after": after,
              "quota_counter_units": used, "quota_counter_minus_ledger": None if used is None else used - after["ledger_units"],
              "quota_counter_after_rebuild": rebuilt}
    finish("crash", result, {
        "no acknowledged event lost (ledger events = acknowledged events)": after["ledger_events"] == len(acked),
        "no event doubled (distinct IDs = rows)": after["ledger_distinct_event_ids"] == after["ledger_events"],
        "ledger units = acknowledged units": after["ledger_units"] == units,
        "aggregate units = ledger units": after["aggregate_units"] == after["ledger_units"],
        "quota counter never below the ledger (would allow over-reservation)": used is not None and used >= after["ledger_units"],
        "quota counter exact after a rebuild": rebuilt == after["ledger_units"],
    })


def quota_round(limit, clients=40, seconds=10):
    """Both instances reserve and commit one unit at a time against one limit while it is being rebuilt.
    Nothing is released and nothing expires, so the final total is also the highest total there ever was."""
    setup, stop, lock, stats = Setup("two", limit), threading.Event(), threading.Lock(), collections.Counter()
    approved = set()

    def reserve(base, rid):
        return call("POST", "/api/quotas/reservations", setup.key, {"reservationId": rid, "customerId": setup.customer,
                    "metricId": setup.metric, "quantity": 1, "ttlSeconds": 3600}, base=base)[0]

    def client(i):
        rng, bases, waiting = random.Random(i), [APP, SECOND], []
        while not stop.is_set() or waiting:
            if not stop.is_set():
                rid, base = uuid.uuid4().hex, rng.choice(bases)
                status = reserve(base, rid)
                with lock:
                    stats[f"HTTP {status}"] += 1
                if status == 200:
                    other = bases[1 - bases.index(base)]
                    retry = reserve(other, rid)   # same ID on the other instance: must replay, not reserve again
                    with lock:
                        approved.add(rid)
                        stats["retries_on_the_other_instance"] += 1
                    assert retry == 200, retry
                    waiting.append((time.time() + rng.uniform(0, seconds), other, rid))
            due = [w for w in waiting if w[0] <= time.time() or stop.is_set()]
            for w in due:
                waiting.remove(w)
                status, answer = call("POST", f"/api/quotas/reservations/{w[2]}/commit", setup.key, base=w[1])
                assert status == 200, (status, answer)

    def rebuilder(i):
        while not stop.is_set():
            must("POST", "/api/quotas/rebuild", setup.admin, {"customerId": setup.customer, "metricId": setup.metric},
                 base=[APP, SECOND][i % 2])
            with lock:
                stats["rebuilds"] += 1

    threads, errors = in_threads(clients + 2, lambda i: rebuilder(i) if i >= clients else client(i))
    time.sleep(seconds)
    stop.set()
    join(threads, errors)
    held, committed = map(int, sql(f"""SELECT coalesce(sum(quantity) FILTER (WHERE state = 'HELD'), 0),
        coalesce(sum(quantity) FILTER (WHERE state = 'COMMITTED'), 0) FROM reservations WHERE customer_id = '{setup.customer}'"""))
    drained = setup.drain(120)
    return {"limit": limit, "approved": len(approved), "held": held, "committed": committed,
            "ledger_units": setup.counts()["ledger_units"], "aggregated": drained is not None,
            "aggregate_units": setup.counts()["aggregate_units"], "calls": dict(stats)}


def same_events_twice(events=1500, clients=32):
    """Every event goes to both instances at almost the same moment. Each must be stored once."""
    setup, occurred, stats, lock = Setup("both", 10**9), now_iso(), collections.Counter(), threading.Lock()

    def client(i):
        base = [APP, SECOND][i % 2]
        for n in range(i // 2, events, clients // 2):
            status, answer = call("POST", "/api/usage-events", setup.key, {"eventId": f"both-{setup.run}-{n}",
                "customerId": setup.customer, "metricId": setup.metric, "quantity": 3, "occurredAt": occurred}, base=base)
            assert status == 202, (status, answer)
            with lock:
                stats["answered_duplicate" if answer["duplicate"] else "answered_new"] += 1

    join(*in_threads(clients, client))
    drained = setup.drain(300)
    return {"distinct_events": events, "submissions": events * 2, **stats, "seconds_until_all_aggregated": drained,
            "after": setup.counts(), "quota_counter_units": setup.quota_used()}


def instances():
    healthy()
    compose("run", "-d", "--rm", "--name", "metermind-app2", "-p", "127.0.0.1:8081:8080", "app")
    try:
        healthy(SECOND)
        rounds = [quota_round(limit) for limit in (200, 300, 400)]
        both = same_events_twice()
        checks = {}
        for r in rounds:
            total = r["held"] + r["committed"]
            print(r)
            checks[f"limit {r['limit']}: reserved units never above the limit"] = total <= r["limit"]
            checks[f"limit {r['limit']}: the whole limit could be used"] = total >= r["limit"]
            checks[f"limit {r['limit']}: each approval is one reservation"] = total == r["approved"]
            checks[f"limit {r['limit']}: ledger and aggregate = committed"] = r["committed"] == r["ledger_units"] == r["aggregate_units"]
        print(both)
        checks["same event on both instances is stored once"] = both["after"]["ledger_events"] == both["distinct_events"] == both["answered_new"]
        checks["same event on both instances is aggregated once"] = both["after"]["aggregate_units"] == both["distinct_events"] * 3
        checks["same event on both instances uses quota once"] = both["quota_counter_units"] == both["distinct_events"] * 3
        finish("instances", {"instances": 2, "quota_rounds": rounds, "same_events_on_both": both}, checks)
    finally:
        import subprocess
        subprocess.run(["docker", "rm", "-f", "metermind-app2"], capture_output=True)


if __name__ == "__main__":
    drills = {"crash": crash, "instances": instances}
    if len(sys.argv) != 2 or sys.argv[1] not in drills:
        raise SystemExit(__doc__)
    drills[sys.argv[1]]()
