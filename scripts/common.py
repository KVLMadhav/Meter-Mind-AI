"""Helpers shared by the load test and the failure drills. Standard library only; runs against Docker Compose."""
import datetime, json, os, platform, subprocess, sys, time, urllib.error, urllib.request, uuid

APP = "http://127.0.0.1:8080"
RAW = os.path.join("docs", "performance", "raw")


def password():
    if os.environ.get("METERMIND_DEMO_PASSWORD"):
        return os.environ["METERMIND_DEMO_PASSWORD"]
    with open(".env") as f:
        return dict(l.strip().split("=", 1) for l in f if "=" in l and not l.startswith("#"))["METERMIND_DEMO_PASSWORD"]


def call(method, path, headers=None, body=None, base=APP, timeout=15):
    """Returns (HTTP status, parsed body). Connection problems raise OSError."""
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(base + path, data=data, method=method,
                                     headers={"Content-Type": "application/json", **(headers or {})})
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            status, text = response.status, response.read()
    except urllib.error.HTTPError as e:
        status, text = e.code, e.read()
    return status, json.loads(text) if text else None


def must(method, path, headers=None, body=None, base=APP):
    status, answer = call(method, path, headers, body, base)
    assert 200 <= status < 300, f"{method} {path} -> {status} {answer}"
    return answer


def healthy(base=APP, seconds=120):
    deadline = time.time() + seconds
    while time.time() < deadline:
        try:
            if call("GET", "/actuator/health", base=base, timeout=2)[0] == 200:
                return
        except OSError:
            pass
        time.sleep(0.5)
    raise SystemExit(f"{base} did not become healthy in {seconds} s")


def compose(*args, check=True):
    return subprocess.run(["docker", "compose", *args], check=check, capture_output=True, text=True).stdout


def sql(query):
    """First row of a query, as a list of strings."""
    out = compose("exec", "-T", "postgres", "psql", "-U", "metermind", "-d", "metermind", "-v", "ON_ERROR_STOP=1",
                  "-At", "-F", "|", "-c", query).strip()
    return out.splitlines()[0].split("|") if out else []


def now_iso():
    return datetime.datetime.now(datetime.timezone.utc).isoformat().replace("+00:00", "Z")


def admin():
    tokens = must("POST", "/api/auth/login", body={"tenant": "acme", "email": "admin@acme.test", "password": password()})
    return {"Authorization": "Bearer " + tokens["accessToken"]}


class Setup:
    """A new customer on a one-tier plan that covers this month, with a quota and an ingestion key."""
    def __init__(self, name, quota):
        self.admin, tag = admin(), uuid.uuid4().hex[:8]
        self.run, self.quota = tag, quota
        month = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-01T00:00:00Z")
        self.customer = must("POST", "/api/customers", self.admin, {"externalRef": f"{name}-{tag}", "name": f"{name} {tag}"})["id"]
        self.metric = must("POST", "/api/metrics", self.admin, {"code": f"{name}_{tag}", "unit": "request"})["id"]
        plan = must("POST", "/api/plans", self.admin, {"planCode": f"{name}-{tag}", "version": 1, "metricId": self.metric,
                    "currency": "INR", "tiers": [{"unitPrice": 0.10}]})["id"]
        must("POST", "/api/subscriptions", self.admin, {"customerId": self.customer, "planVersionId": plan, "startsAt": month})
        must("PUT", "/api/quotas", self.admin, {"customerId": self.customer, "metricId": self.metric, "limit": quota})
        self.api_key = must("POST", "/api/api-keys", self.admin, {"name": f"{name}-{tag}"})["key"]
        self.key = {"X-API-Key": self.api_key}

    def counts(self):
        """What PostgreSQL holds for this customer: the ledger, the aggregate and what is still on its way."""
        row = sql(f"""
            SELECT (SELECT count(*) FROM usage_events WHERE customer_id = '{self.customer}'),
                   (SELECT count(DISTINCT event_id) FROM usage_events WHERE customer_id = '{self.customer}'),
                   (SELECT coalesce(sum(quantity), 0) FROM usage_events WHERE customer_id = '{self.customer}'),
                   (SELECT coalesce(sum(quantity), 0) FROM usage_aggregates WHERE customer_id = '{self.customer}'),
                   (SELECT count(*) FROM usage_events u WHERE customer_id = '{self.customer}'
                      AND NOT EXISTS (SELECT 1 FROM processed_events p WHERE p.usage_event_id = u.id))""")
        return dict(zip(("ledger_events", "ledger_distinct_event_ids", "ledger_units", "aggregate_units", "unprocessed"),
                        map(int, row)))

    def drain(self, seconds=1200):
        """Waits until every stored event reached the aggregate. Returns the seconds it took, or None."""
        start = time.time()
        while time.time() - start < seconds:
            if self.counts()["unprocessed"] == 0:
                return round(time.time() - start, 1)
            time.sleep(1)
        return None

    def quota_used(self):
        """Units the live Redis counter believes are used."""
        status = must("GET", f"/api/quotas?customerId={self.customer}&metricId={self.metric}", admin())  # signs in again: a long drain outlives the token
        return None if status["remaining"] is None else self.quota - status["remaining"]


def machine():
    info = {"os": platform.platform(), "logical_cpus": os.cpu_count(), "python": platform.python_version()}
    try:
        with open("/proc/cpuinfo") as f:
            info["cpu"] = next(l.split(":", 1)[1].strip() for l in f if l.startswith("model name"))
    except (OSError, StopIteration):
        info["cpu"] = platform.processor()
    info["docker"] = subprocess.run(["docker", "info", "--format", "{{.ServerVersion}}, {{.NCPU}} CPUs, {{.MemTotal}} bytes memory"],
                                    capture_output=True, text=True).stdout.strip()
    if os.environ.get("GITHUB_RUN_ID"):
        info["where"] = f"GitHub Actions hosted runner, run {os.environ['GITHUB_RUN_ID']}"
    return info


def save(name, result):
    commit = subprocess.run(["git", "rev-parse", "--short", "HEAD"], capture_output=True, text=True).stdout.strip()
    result = {"what": name, "at": now_iso(), "commit": commit, "machine": machine(), **result}
    os.makedirs(RAW, exist_ok=True)
    path = os.path.join(RAW, f"{os.environ.get('LABEL', 'local')}-{name}.json")
    with open(path, "w") as f:
        json.dump(result, f, indent=2)
        f.write("\n")
    print("saved", path)


def finish(name, result, checks):
    result["checks"] = {k: "PASS" if ok else "FAIL" for k, ok in checks.items()}
    result["result"] = "PASS" if all(checks.values()) else "FAIL"
    save(name, result)
    for k, v in result["checks"].items():
        print(f"{v}  {k}")
    print(f"{name}: {result['result']}")
    sys.exit(0 if all(checks.values()) else 1)
