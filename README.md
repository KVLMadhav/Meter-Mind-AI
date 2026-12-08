# MeterMind AI

Usage metering and billing backend. Java 21, Spring Boot 4.2, PostgreSQL 16.
**Status: Day 1 of 7** (foundation and tenant security). See `docs/implementation-plan.md`.

## Run locally (Windows PowerShell)
Needs Java 21, Maven and Docker Desktop.

```powershell
docker compose up -d postgres
$env:METERMIND_SEED_DEMO="true"
$env:METERMIND_DEMO_PASSWORD="choose-a-long-local-password"
mvn spring-boot:run
```
Open http://127.0.0.1:8080/actuator/health

In a second window:
```powershell
$body = @{tenant="acme"; email="admin@acme.test"; password="choose-a-long-local-password"} | ConvertTo-Json
$t = Invoke-RestMethod -Method Post http://127.0.0.1:8080/api/auth/login -ContentType application/json -Body $body
$h = @{Authorization="Bearer $($t.accessToken)"}
$c = Invoke-RestMethod -Method Post http://127.0.0.1:8080/api/customers -Headers $h -ContentType application/json -Body '{"externalRef":"cust-1","name":"Initech"}'
Invoke-RestMethod http://127.0.0.1:8080/api/customers/$($c.id) -Headers $h
```

## Test
Tests use a separate scratch database. Create it once:
```powershell
docker compose exec postgres createdb -U metermind metermind_test
mvn verify
```
