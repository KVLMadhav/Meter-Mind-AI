# MeterMind AI

Usage metering and billing backend with a small dashboard. A portfolio project, **not production software**.
Java 21, Spring Boot 4.2, PostgreSQL, Redis, Kafka, React, FastAPI.

## First run (Windows PowerShell, Docker Desktop)
```powershell
Copy-Item .env.example .env      # then edit the password (12+ characters)
docker compose up -d --build
python scripts/demo.py           # full billing demo
```
| What | URL |
|---|---|
| Dashboard | http://127.0.0.1:3000 |
| API health | http://127.0.0.1:8080/actuator/health |
| Grafana | http://127.0.0.1:3001 |
| Prometheus | http://127.0.0.1:9090 |
| Webhook test receiver | http://127.0.0.1:9000 |

Sign in with tenant `acme`, `admin@acme.test` or `viewer@acme.test`, password from `.env`.
(`globex` is the second tenant.) In the dashboard open an invoice marked BLOCKED to see the findings.

Stop without deleting data: `docker compose stop`.

## AI explanations (optional, off by default)
Set `AI_ENABLED=true` in `.env`. The default provider is a deterministic **fake**. For a live model also set
`AI_PROVIDER=anthropic`, `AI_MODEL` and `ANTHROPIC_API_KEY` (never tested live; it costs money).
`POST /api/ai/explain` with `{"topic":"FINDING","invoiceId":"..."}`.

## Tests
Needs Maven and Java 21. Tests use a separate database.
```powershell
docker compose up -d postgres redis kafka
docker compose stop app
docker compose exec postgres createdb -U metermind metermind_test   # once
mvn verify
cd web; npm ci; npm test; npm run build; cd ..
cd ai-service; pip install -r requirements.txt pytest; python -m pytest; cd ..
```

## Troubleshooting
- Port in use: stop whatever holds 3000, 5432, 6379, 8080 or 9092.
- `docker compose logs app --tail 100` shows startup errors.
- 503 `QUOTA_UNAVAILABLE` after restarting Redis is intended: `POST /api/quotas/rebuild`.

## Read next
`docs/architecture.md`, `docs/final-verification-report.md`, `docs/daily-reports/`.
