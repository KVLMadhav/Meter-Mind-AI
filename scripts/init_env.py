#!/usr/bin/env python3
"""Creates .env with new random secrets for local use. Never overwrites an existing .env."""
import base64, os, pathlib, secrets

path = pathlib.Path(__file__).resolve().parent.parent / ".env"
try:
    handle = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
except FileExistsError:
    raise SystemExit(".env already exists, nothing changed")
password = "demo-" + secrets.token_urlsafe(12)
with os.fdopen(handle, "w") as f:
    f.write(f"""# Local development only. Not committed.
METERMIND_DEMO_PASSWORD={password}
WEBHOOK_SECRET_KEY={base64.b64encode(secrets.token_bytes(32)).decode()}
AI_SERVICE_TOKEN={secrets.token_urlsafe(24)}
""")
print("Created .env. Dashboard login: tenant acme, admin@acme.test, password", password)
