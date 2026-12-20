#!/usr/bin/env python3
"""Day 4 drill: really stop Redis while the app runs, then start it again.

It proves that quotas fail closed (503, never a false approval) while Redis is down, that usage
is still recorded, and that the counter is rebuilt from PostgreSQL after Redis comes back empty.

Needs a running app with demo data (METERMIND_SEED_DEMO=true) and two shell commands:
  REDIS_STOP   for example "redis-cli shutdown nosave"   or "docker stop <container>"
  REDIS_START  for example "redis-server --daemonize yes" or "docker start <container>"

Usage: METERMIND_DEMO_PASSWORD=... REDIS_STOP=... REDIS_START=... python3 scripts/redis-outage-drill.py
"""
import datetime
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

BASE = os.environ.get("API", "http://127.0.0.1:8080")
PASSWORD = os.environ["METERMIND_DEMO_PASSWORD"]
failures = []


def call(method, path, token=None, body=None):
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(BASE + path, data=data, method=method)
    request.add_header("Content-Type", "application/json")
    if token:
        request.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(request, timeout=15) as response:
            text = response.read().decode()
            return response.status, json.loads(text) if text else None
    except urllib.error.HTTPError as error:
        text = error.read().decode()
        return error.code, json.loads(text) if text else None


def check(name, ok, detail=""):
    print(("PASS  " if ok else "FAIL  ") + name + ("  " + detail if detail else ""))
    if not ok:
        failures.append(name)


def run(command):
    print("$ " + command)
    subprocess.run(command, shell=True, check=True)


status, tokens = call("POST", "/api/auth/login",
                      body={"tenant": "acme", "email": "admin@acme.test", "password": PASSWORD})
assert status == 200, "login failed"
token = tokens["accessToken"]
unique = uuid.uuid4().hex[:8]

# A customer on a plan that covers the current month, with a quota of 5 units.
month = datetime.datetime.now(datetime.timezone.utc).replace(day=1, hour=0, minute=0, second=0, microsecond=0)
customer = call("POST", "/api/customers", token, {"externalRef": "drill-" + unique, "name": "Drill " + unique})[1]["id"]
metric = call("POST", "/api/metrics", token, {"code": "drill_" + unique, "unit": "request"})[1]["id"]
plan = call("POST", "/api/plans", token, {"planCode": "drill-" + unique, "version": 1, "metricId": metric,
                                          "currency": "INR", "tiers": [{"unitPrice": 0.10}]})[1]["id"]
call("POST", "/api/subscriptions", token, {"customerId": customer, "planVersionId": plan,
                                           "startsAt": month.isoformat().replace("+00:00", "Z")})
call("PUT", "/api/quotas", token, {"customerId": customer, "metricId": metric, "limit": 5})


def reserve(quantity):
    return call("POST", "/api/quotas/reservations", token, {"reservationId": "drill-" + uuid.uuid4().hex,
                "customerId": customer, "metricId": metric, "quantity": quantity, "ttlSeconds": 600})


def quota_status():
    return call("GET", f"/api/quotas?customerId={customer}&metricId={metric}", token)[1]


status, body = reserve(2)
check("Redis up: reserve 2 of 5", status == 200 and body["remaining"] == 3, f"HTTP {status}, remaining {body.get('remaining')}")

run(os.environ["REDIS_STOP"])
time.sleep(1)

status, body = reserve(1)
check("Redis down: reserve is refused with 503, not approved", status == 503 and body["code"] == "QUOTA_UNAVAILABLE",
      f"HTTP {status} {body.get('code')}")
now = datetime.datetime.now(datetime.timezone.utc).isoformat().replace("+00:00", "Z")
status, body = call("POST", "/api/usage-events", token, {"eventId": "drill-direct-" + unique, "customerId": customer,
                                                        "metricId": metric, "quantity": 1, "occurredAt": now})
check("Redis down: usage is still stored in the ledger", status == 202, f"HTTP {status}")
info = quota_status()
check("Redis down: status says the quota is not available", info["available"] is False, json.dumps(info))

run(os.environ["REDIS_START"])
# Redis comes back empty (no persistence). The app must rebuild from PostgreSQL before approving anything.
deadline = time.time() + 30
status = None
while time.time() < deadline:
    status, body = reserve(1)
    if status != 503:
        break
    time.sleep(1)
check("Redis back: counter rebuilt from PostgreSQL, reserve 1 allowed", status == 200, f"HTTP {status}")
info = quota_status()
# 5 limit - 2 held - 1 direct usage - 1 new hold = 1
check("Redis back: remaining is 1 (2 held + 1 used + 1 held)", info["remaining"] == 1, json.dumps(info))
status, body = reserve(2)
check("Redis back: reserve 2 with 1 left is refused with 429", status == 429 and body["code"] == "QUOTA_EXCEEDED",
      f"HTTP {status} {body.get('code')}")

print()
print("Drill result: " + ("PASS" if not failures else "FAIL (" + ", ".join(failures) + ")"))
sys.exit(1 if failures else 0)
