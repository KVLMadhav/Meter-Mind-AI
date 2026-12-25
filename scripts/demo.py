"""End-to-end billing demo against the Docker Compose stack. Run: python scripts/demo.py"""
import json, os, subprocess, time, urllib.error, urllib.request, uuid
from datetime import datetime, timedelta, timezone
from decimal import Decimal

API = "http://127.0.0.1:8080/api"
RECEIVER = "http://127.0.0.1:9000"

def password():
    if os.environ.get("METERMIND_DEMO_PASSWORD"):
        return os.environ["METERMIND_DEMO_PASSWORD"]
    with open(".env") as f:
        return dict(l.strip().split("=", 1) for l in f if "=" in l and not l.startswith("#"))["METERMIND_DEMO_PASSWORD"]

TOKEN = None

def call(method, url, body=None, raw=None, expect=(200, 201, 202, 204)):
    data = raw if raw is not None else None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method=method, headers={"Content-Type": "application/json"})
    if TOKEN and url.startswith(API):
        req.add_header("Authorization", "Bearer " + TOKEN)
    try:
        with urllib.request.urlopen(req, timeout=15) as res:
            status, text = res.status, res.read()
    except urllib.error.HTTPError as e:
        status, text = e.code, e.read()
    assert status in expect, f"{method} {url} -> {status} {text[:300]}"
    return json.loads(text, parse_float=Decimal) if text else None

def wait(what, check):
    for _ in range(120):
        try:
            if check():
                return
        except Exception:
            pass
        time.sleep(1)
    raise SystemExit("timed out waiting for " + what)

def psql(sql):
    subprocess.run(["docker", "compose", "exec", "-T", "postgres", "psql", "-U", "metermind", "-d", "metermind",
                    "-v", "ON_ERROR_STOP=1", "-c", sql], check=True)

def blocked_invoice(period):
    """Customer with 12,000 requests whose aggregate is deliberately corrupted to 11,950."""
    tag = uuid.uuid4().hex[:6]
    customer = call("POST", API + "/customers", {"externalRef": "demo-" + tag, "name": "Demo " + tag})["id"]
    metric = call("POST", API + "/metrics", {"code": "ai_requests_" + tag, "unit": "request"})["id"]
    plan = call("POST", API + "/plans", {"planCode": "demo-" + tag, "version": 1, "metricId": metric, "currency": "INR",
        "tiers": [{"upTo": 1000, "unitPrice": 0}, {"upTo": 10000, "unitPrice": 0.10}, {"unitPrice": 0.07}]})["id"]
    call("POST", API + "/subscriptions", {"customerId": customer, "planVersionId": plan, "startsAt": period.strftime("%Y-%m-%dT00:00:00Z")})
    call("POST", API + "/usage-events", {"eventId": "demo-" + tag, "customerId": customer, "metricId": metric,
        "quantity": 12000, "occurredAt": (period + timedelta(days=2)).strftime("%Y-%m-%dT00:00:00Z")})
    wait("aggregation", lambda: any(a["customerId"] == customer and a["quantity"] == 12000 for a in call("GET", API + "/aggregates")))
    invoice = call("POST", API + "/invoices", {"customerId": customer, "metricId": metric, "periodStart": period.strftime("%Y-%m-%d")})
    assert invoice["total"] == Decimal("1040.00"), invoice
    print("Draft INR", invoice["total"], "invoice", invoice["id"])
    psql(f"UPDATE usage_aggregates SET quantity = 11950, revision = revision + 1 WHERE customer_id = '{customer}'")
    assert call("POST", f"{API}/invoices/{invoice['id']}/reconcile")["outcome"] == "BLOCKED"
    call("POST", f"{API}/invoices/{invoice['id']}/finalize", expect=(409,))
    print("BLOCKED by 11,950 vs 12,000")
    return invoice["id"]

def main():
    global TOKEN
    wait("the API", lambda: call("GET", "http://127.0.0.1:8080/actuator/health")["status"] == "UP")
    TOKEN = call("POST", API + "/auth/login", {"tenant": "acme", "email": "admin@acme.test", "password": password()})["accessToken"]
    period = (datetime.now(timezone.utc).replace(day=1) - timedelta(days=1)).replace(day=1)
    hook = call("POST", API + "/webhooks", {"url": "http://receiver:9000/hook"})
    call("POST", RECEIVER + "/secret", raw=hook["signingSecret"].encode())
    invoice = blocked_invoice(period)
    print("Repair preview:", call("GET", f"{API}/invoices/{invoice}/repair-preview"))
    call("POST", f"{API}/invoices/{invoice}/repair", {"reason": "demo mismatch"})
    assert call("POST", f"{API}/invoices/{invoice}/reconcile")["outcome"] == "PASS"
    assert call("POST", f"{API}/invoices/{invoice}/finalize")["state"] == "FINALIZED"
    print("FINALIZED", invoice)
    wait("signed webhook", lambda: any(e["invoiceId"] == invoice for e in call("GET", RECEIVER + "/")["events"]))
    print("Webhook received and signature verified")
    call("DELETE", f"{API}/webhooks/{hook['id']}")
    blocked = blocked_invoice(period)
    print("Left BLOCKED for the dashboard:", blocked)
    if os.environ.get("AI_ENABLED") == "true":
        answer = call("POST", API + "/ai/explain", {"topic": "FINDING", "invoiceId": blocked})
        assert answer["provider"] == "fake" and answer["observed_facts"], answer
        print("AI explanation (FAKE provider):", answer["observed_facts"][0]["text"])

if __name__ == "__main__":
    main()
