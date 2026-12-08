# Day 6: dashboard, webhooks, operations

## Dashboard
`web/` (React + Vite). Invoices with tier breakdown, comparison, findings and repair history; customers,
plans, subscriptions, usage, processing, quota. Buttons are hidden by role, but the Java backend decides.

## Webhooks
Events `invoice.finalized`, `invoice.adjusted`. Headers `X-MeterMind-Delivery`, `-Event`, `-Timestamp`,
`-Signature: v1=HMAC_SHA256(secret, timestamp + "." + body)`. Receivers should reject old timestamps and
ignore repeated delivery IDs (see `tools/webhook_receiver.py`). 3 s connect, 5 s response, 5 attempts,
exponential backoff, no redirects. URLs are checked at creation and before each attempt.

Limits: DNS can change between check and connect (rebinding is reduced, not eliminated). Signing secrets
are stored in clear text. A failed delivery has no manual replay.

## Operations
Prometheus http://127.0.0.1:9090, Grafana http://127.0.0.1:3001 (dashboard "MeterMind operations").
No tenant or object IDs in metric labels. Compose logs are structured and carry the correlation ID
through HTTP and Kafka (not yet through webhooks). `/actuator/prometheus` is unauthenticated: local only.
