"""Finalizes an invoice in MeterMind and follows it into the Oracle ledger and the JSP pages.
Run after: docker compose --profile finance up -d --build
           python scripts/finance-demo.py"""
import hashlib, hmac, http.cookiejar, json, os, re, subprocess, time, urllib.error, urllib.parse, urllib.request, uuid
from datetime import datetime, timedelta, timezone

import demo

CONSOLE = "http://127.0.0.1:8081"
browser = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))

def page(path, form=None):
    data = None if form is None else urllib.parse.urlencode(form).encode()
    with browser.open(CONSOLE + path, data, timeout=15) as response:
        return response.read().decode()

def csrf(html):
    return re.search(r'name="csrf" value="([^"]+)"', html).group(1)

def send_webhook(secret, event):
    body, now = json.dumps(event).encode(), str(int(time.time()))
    signature = "v1=" + hmac.new(secret.encode(), now.encode() + b"." + body, hashlib.sha256).hexdigest()
    request = urllib.request.Request(CONSOLE + "/webhooks/metermind", body, {
        "Content-Type": "application/json", "X-MeterMind-Timestamp": now, "X-MeterMind-Signature": signature})
    try:
        return urllib.request.urlopen(request, timeout=15).status
    except urllib.error.HTTPError as e:
        return e.code

def main():
    demo.wait("the API", lambda: demo.call("GET", "http://127.0.0.1:8080/actuator/health")["status"] == "UP")
    demo.wait("the finance console", lambda: page("/health") == "UP")
    demo.TOKEN = demo.call("POST", demo.API + "/auth/login",
        {"tenant": "acme", "email": "admin@acme.test", "password": demo.password()})["accessToken"]

    # MeterMind shows the signing secret once, when the webhook is created. The console is then restarted with it.
    hook = demo.call("POST", demo.API + "/webhooks", {"url": "http://finance-console:8080/webhooks/metermind"})
    secret = hook["signingSecret"]
    subprocess.run(["docker", "compose", "--profile", "finance", "up", "-d", "--wait", "finance-console"],
                   check=True, env={**os.environ, "METERMIND_WEBHOOK_SECRET": secret})

    month = (datetime.now(timezone.utc).replace(day=1) - timedelta(days=1)).replace(day=1)
    invoice = demo.blocked_invoice(month)
    url = f"{demo.API}/invoices/{invoice}"
    demo.call("POST", url + "/repair", {"reason": "demo mismatch"})
    assert demo.call("POST", url + "/reconcile")["outcome"] == "PASS"
    assert demo.call("POST", url + "/finalize")["state"] == "FINALIZED"

    page("/login", {"csrf": csrf(page("/login")), "user": "finance",
                    "password": os.environ.get("FINANCE_PASSWORD", "local-dev-only")})
    demo.wait("the ledger entry", lambda: invoice in page("/entries"))
    journal = page("/entries")
    assert "INR&nbsp;1,040.00" in journal, journal
    print("Oracle ledger shows INR 1,040.00 for invoice", invoice)

    event = {"deliveryId": str(uuid.uuid4()), "type": "invoice.finalized", "invoiceId": invoice,
             "currency": "INR", "total": "1040.00"}
    assert send_webhook(secret, event) == 204
    assert page("/entries").count(invoice) == 1
    print("The same invoice delivered again: still one entry")
    assert send_webhook("wrong-secret", event) == 401
    assert send_webhook(secret, {**event, "total": "9999.00"}) == 409
    print("Wrong signature: 401. Same invoice with another amount: 409")

    entry = re.search(r'id=(\d+)">#\d+</a></td>\s*<td>INVOICE</td>\s*<td class="mono">' + invoice, journal).group(1)
    reversal = page("/entries", {"csrf": csrf(page("/entries?id=" + entry)), "id": entry, "reason": "Demo reversal"})
    assert "REVERSAL" in reversal and "Demo reversal" in reversal, reversal
    balance = page("/trial-balance")
    assert "debits equal credits" in balance and "OUT OF BALANCE" not in balance, balance
    print("Reversed from the JSP page. Trial balance: debits equal credits")
    demo.call("DELETE", f"{demo.API}/webhooks/{hook['id']}")

if __name__ == "__main__":
    main()
