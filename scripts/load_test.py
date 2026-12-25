#!/usr/bin/env python3
"""Load test against the Compose stack, followed by an exact ledger check.

Two levels, 10 and 50 virtual users for 30 s each, after a warm-up that is not reported.
Run: python3 scripts/load_test.py      Result: docs/performance/raw/<LABEL>-load.json
Other levels: LEVELS=10:10s,20:1m WARMUP=5s python3 scripts/load_test.py
"""
import json, os, subprocess, time
from common import Setup, finish, healthy

LEVELS = [(int(v), d) for v, d in (l.split(":") for l in os.environ.get("LEVELS", "10:30s,50:30s").split(","))]
WARMUP = os.environ.get("WARMUP", "15s")


def k6(setup, vus, duration):
    command = ["docker", "compose", "run", "--rm", "-T"]
    for k, v in {"API": "http://app:8080", "API_KEY": setup.api_key, "CUSTOMER": setup.customer, "METRIC": setup.metric,
                 "RUN": setup.run, "VUS": vus, "DURATION": duration}.items():
        command += ["-e", f"{k}={v}"]
    command += ["k6", "run", "--quiet", "--summary-trend-stats", "min,avg,p(50),p(95),p(99),max", "/load/usage.k6.js"]
    out = subprocess.run(command, capture_output=True, text=True)
    line = next((l for l in out.stdout.splitlines() if l.startswith("K6_SUMMARY ")), None)
    assert line, out.stdout[-2000:] + out.stderr[-2000:]
    return json.loads(line.split(" ", 1)[1])


def count(summary, metric):
    return int(summary.get(metric, {}).get("values", {}).get("count", 0))


def main():
    healthy()
    warm = Setup("warmup", 10**9)
    k6(warm, 10, WARMUP)
    warm.drain()
    levels, checks = [], {}
    for vus, duration in LEVELS:
        setup = Setup(f"load{vus}", 10**9)
        summary = k6(setup, vus, duration)
        stopped = time.time()
        backlog = setup.counts()["unprocessed"]
        drained = setup.drain()
        after = setup.counts()
        accepted, latency = count(summary, "events_accepted"), summary["http_req_duration"]["values"]
        level = {
            "virtual_users": vus, "duration": duration,
            "latency_ms": {k: round(latency[k], 2) for k in ("min", "avg", "p(50)", "p(95)", "p(99)", "max")},
            "requests": count(summary, "http_reqs"),
            "requests_per_second": round(summary["http_reqs"]["values"]["rate"], 1),
            "accepted_events": accepted, "retries_absorbed": count(summary, "retries_absorbed"),
            "refused": count(summary, "requests_refused"),
            "error_rate": count(summary, "requests_refused") / max(1, count(summary, "http_reqs")),
            "waiting_when_load_stopped": backlog, "seconds_until_all_aggregated": drained,
            "aggregated_after_load_per_second": round(backlog / drained, 1) if drained else None,
            "after": after, "quota_counter_units": setup.quota_used(), "k6": summary,
        }
        print(json.dumps({k: v for k, v in level.items() if k != "k6"}, indent=1))
        levels.append(level)
        name = f"{vus} users: "
        checks[name + "ledger events = accepted events"] = after["ledger_events"] == accepted
        checks[name + "no event ID stored twice"] = after["ledger_distinct_event_ids"] == after["ledger_events"]
        checks[name + "aggregate units = ledger units"] = after["aggregate_units"] == after["ledger_units"]
        checks[name + "every event processed"] = drained is not None
        checks[name + "Redis quota counter = ledger units"] = level["quota_counter_units"] == after["ledger_units"]
    finish("load", {"levels": levels}, checks)


if __name__ == "__main__":
    main()
