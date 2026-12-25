#!/usr/bin/env python3
"""Creates .env with new random secrets for local use. If .env exists, only adds what is missing."""
import base64, os, pathlib, secrets

path = pathlib.Path(__file__).resolve().parent.parent / ".env"
new = {"METERMIND_DEMO_PASSWORD": "demo-" + secrets.token_urlsafe(12),
       "WEBHOOK_SECRET_KEY": base64.b64encode(secrets.token_bytes(32)).decode(),
       "AI_SERVICE_TOKEN": secrets.token_urlsafe(24)}
old = path.read_text() if path.exists() else "# Local development only. Not committed.\n"
have = dict(l.split("=", 1) for l in old.splitlines() if "=" in l and not l.lstrip().startswith("#"))
missing = [k for k in new if not have.get(k, "").strip()]
# Drop empty "KEY=" lines that are about to be filled in, keep everything else as it is.
kept = [l for l in old.splitlines() if l.split("=", 1)[0] not in missing]
with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w") as f:
    f.write("\n".join(kept + [f"{k}={new[k]}" for k in missing]) + "\n")
print(".env:", "added " + ", ".join(missing) if missing else "nothing to add")
print("Dashboard login: tenant acme, admin@acme.test, password", {**have, **{k: new[k] for k in missing}}["METERMIND_DEMO_PASSWORD"])
