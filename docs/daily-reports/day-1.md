# Day 1: foundation and tenant security

## Goal
Users can sign in, roles limit actions, and one tenant cannot see another's data.

## Tables
`tenants`, `users`, `tenant_memberships` (role), `refresh_tokens`, `api_keys`, `customer_accounts`.

## Endpoints
| Method and path | Who |
|---|---|
| POST /api/auth/login, /api/auth/refresh | anyone with valid secrets |
| POST /api/auth/logout | any signed-in user |
| POST /api/customers, PUT /api/customers/{id} | TENANT_ADMIN, BILLING_MANAGER |
| GET /api/customers/{id} | any role |
| POST /api/api-keys, DELETE /api/api-keys/{id} | TENANT_ADMIN, DEVELOPER |
| GET /api/ingestion/whoami | API key with usage:write |
| GET /actuator/health | public |

Errors always look like `{"code":"...","message":"...","correlationId":"..."}`.
Run commands and example requests are in the README.

## Ideas in plain language
- **Tenant isolation:** the tenant comes from your token, never from the request. Every customer query filters on it.
- **Authentication / authorization:** who you are / what you may do. Both are enforced in Java.
- **Hashing:** passwords use BCrypt (deliberately slow). Tokens and keys are long random values, so SHA-256 is enough. Raw secrets are never stored.
- **Refresh rotation:** a refresh token works once. Using it again ends that login, because it may have been stolen.
- **Flyway:** numbered SQL files applied in order. Never edit an applied one; add the next number.
- **Validation:** bad input is rejected with 400 before it reaches the database.
- **Correlation ID:** `X-Correlation-ID` is returned and printed in logs to trace one request.

## Choices
- Plain SQL (`JdbcClient`) instead of JPA, so the tenant filter is visible in each query.
- Random opaque access tokens looked up in the database instead of JWT, so logout takes effect at once. Cost: one query per request.
- Web login screen deferred to Day 6 (there was no existing React app).

## Acceptance checks
Command: `mvn -B verify` in GitHub Actions against PostgreSQL 16. See the Actions tab for the run.

| Check | Result |
|---|---|
| User reads a customer in own tenant | PASS |
| VIEWER cannot create or rename | PASS |
| Other tenant cannot read or change by ID | PASS |
| Stable error for invalid credentials | PASS |
| Migration on clean database; restart leaves history unchanged | PASS |
| Refresh single-use, including 8 concurrent attempts; logout | PASS |
| API key hashed, revocable, not logged | PASS |
| Windows run commands in README | NOT TESTED |
| docker-compose.yml | NOT TESTED |

Test count: 9 run, 0 failed, 0 skipped.

## Limitations
- No login rate limiting. Do not expose this to the internet.
- No HTTPS (local only).
- No APIs to manage tenants, users or roles; demo data comes from the seeder.
- Expired token rows are never purged.

## Read first
1. `src/main/resources/db/migration/V1__tenants_auth_customers.sql`
2. `src/main/java/ai/metermind/security/TokenAuthFilter.java`
3. `src/test/java/ai/metermind/Day1AcceptanceTest.java`
