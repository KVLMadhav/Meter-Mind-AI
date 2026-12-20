# Day 1: foundation and tenant security

## Goal
Users can sign in, roles limit what they can do, and one tenant can never see another tenant's customers.

## Important files
| File | What it does |
|---|---|
| `src/main/resources/db/migration/V1__tenants_auth_customers.sql` | Tables and the constraints that enforce ownership |
| `src/main/java/ai/metermind/auth/AuthService.java` | Login, refresh-token rotation, logout |
| `src/main/java/ai/metermind/security/TokenAuthFilter.java` | Turns a bearer token or API key into the caller (tenant, user, role) |
| `src/main/java/ai/metermind/security/SecurityConfig.java` | Which paths are public, BCrypt, method security |
| `src/main/java/ai/metermind/customer/CustomerController.java` | The protected customer API |
| `src/main/java/ai/metermind/apikey/ApiKeyController.java` | Scoped ingestion API keys |
| `src/main/java/ai/metermind/web/ErrorHandler.java`, `CorrelationIdFilter.java` | One error shape, and a correlation ID on every request |
| `src/test/java/ai/metermind/Day1AcceptanceTest.java` | The acceptance checks below |

## Database tables
| Table | Purpose | Key constraint |
|---|---|---|
| `tenants` | One SaaS organization | `slug` unique and lowercase |
| `users` | A person who can log in | `email` unique; only a BCrypt hash is stored |
| `tenant_memberships` | A user's role inside one tenant | role must be one of the four roles |
| `refresh_tokens` | One login session (access + refresh pair) | only SHA-256 hashes; foreign key to the membership, so a session cannot exist for a non-member |
| `api_keys` | Machine key for usage submission | only the hash; scope must be `usage:write` |
| `customer_accounts` | A billable customer of one tenant | `UNIQUE (tenant_id, external_ref)` and `UNIQUE (tenant_id, id)` so later tables can use tenant-safe foreign keys |

## Endpoints
| Method and path | Who may call it |
|---|---|
| `POST /api/auth/login`, `POST /api/auth/refresh` | anyone holding valid credentials |
| `GET /api/auth/me`, `POST /api/auth/logout` | any signed-in user |
| `POST /api/customers`, `PUT /api/customers/{id}` | TENANT_ADMIN, BILLING_MANAGER |
| `GET /api/customers/{id}` | any role |
| `POST /api/api-keys`, `DELETE /api/api-keys/{id}` | TENANT_ADMIN, DEVELOPER |
| `GET /api/ingestion/whoami` | an API key with scope `usage:write` |
| `GET /actuator/health` | public |

Every error has the same body: `{"code":"...","message":"...","correlationId":"..."}`.

## Example requests and the responses we observed
Run on 20 Dec 2026 against a local app started with demo data (`METERMIND_SEED_DEMO=true`).
Correlation IDs are shortened.

```sh
# Log in. The response holds accessToken, refreshToken and expiresInSeconds (900).
curl -s localhost:8080/api/auth/login -H 'Content-Type: application/json' \
  -d '{"tenant":"acme","email":"admin@acme.test","password":"<demo password>"}'

# Wrong password
-> 401 {"code":"INVALID_CREDENTIALS","message":"Invalid credentials","correlationId":"265846e9-..."}

# Admin creates a customer
curl -s localhost:8080/api/customers -H 'Content-Type: application/json' -H "Authorization: Bearer $ADMIN" \
  -d '{"externalRef":"initech","name":"Initech"}'
-> 201 {"id":"921ca3d1-...","externalRef":"initech","name":"Initech"}

# Viewer reads it
-> 200 {"id":"921ca3d1-...","externalRef":"initech","name":"Initech"}

# Viewer tries to create one
-> 403 {"code":"FORBIDDEN","message":"You may not perform this action","correlationId":"4b848933-..."}

# Admin of another tenant (globex) guesses the ID
-> 404 {"code":"NOT_FOUND","message":"Customer not found","correlationId":"958e681e-..."}

# No token at all
-> 401 {"code":"UNAUTHENTICATED","message":"Authentication is required","correlationId":"eada0100-..."}
```

## The ideas, explained simply
- **Tenant isolation.** The tenant always comes from your login, never from the request body. Every customer query has `WHERE tenant_id = ?` filled from the login. If you guess another tenant's customer ID you get the same 404 as for an ID that does not exist, so you cannot even learn that it exists.
- **Authentication** answers "who are you?" (password or API key). **Authorization** answers "what may you do?" (your role). Both are checked in Java on the server. Hiding a button in the web app is not security.
- **Password hashing.** Passwords are stored as BCrypt hashes. BCrypt is slow on purpose, so a stolen database is hard to crack. Login always runs one BCrypt check, even for an unknown email, so the response time does not reveal which emails exist.
- **Token hashing.** Access tokens, refresh tokens and API keys are 256-bit random values. The database stores only their SHA-256 hash. A fast hash is fine here because, unlike a password, a random token cannot be guessed. A new secret is shown once and never logged.
- **Refresh-token rotation.** A refresh token works once and returns a new pair. Using an old one again means it may have been stolen, so the whole login is revoked.
- **Flyway.** Database changes are numbered SQL files (`V1__...`, `V2__...`). Flyway applies them in order and records a checksum. An applied file is never edited; a change gets the next number.
- **Validation.** Bad input (empty name, broken JSON) is rejected with 400 before it reaches the database.
- **Correlation ID.** Every response has an `X-Correlation-ID` header and the same value appears in each log line (`[cid=...]`) and in error bodies, so one request can be traced. A caller may send its own ID if it uses safe characters only.

## Design choices
- Plain SQL (`JdbcClient`) instead of JPA, so the tenant filter is visible in every query.
- Random opaque access tokens checked in the database instead of JWT, so logout and role changes apply at once. The cost is one small query per request.
- The web login screen was deferred to Day 6 because the repository had no React app yet, and building one would not have helped the security checks.

## Commands run (20 Dec 2026, local)
Java 21, Maven, PostgreSQL 16, Redis 7 and Kafka 4.1.0 running locally.

```sh
createdb -U metermind metermind_test
TEST_DB_URL=jdbc:postgresql://localhost:5432/metermind_test mvn -B verify
# Day1AcceptanceTest: Tests run: 9, Failures: 0, Errors: 0, Skipped: 0
```

Restart check on a clean database: start the jar, read `flyway_schema_history`, stop, start again, read it again.
Both reads were identical (6 migrations, same checksums and install times). The same check is a step in the CI `verify` job.

## Acceptance checks
| Check | Test | Result |
|---|---|---|
| A user logs in and reads a customer in their own tenant | `userReadsOwnTenantCustomer` | PASS |
| A VIEWER cannot create or rename a customer | `viewerCannotCreateOrRename` | PASS |
| Tenant B cannot read or change tenant A's customer by ID, and cannot tell it exists | `anotherTenantCannotReadOrChangeAndCannotTellItExists` | PASS |
| Invalid credentials give a stable 401 `INVALID_CREDENTIALS`; other stable errors (401, 400, 404) | `stableErrors` | PASS |
| Refresh token works once; reuse ends the login; 8 parallel refreshes have one winner | `refreshTokenWorksOnceAndReuseEndsTheLogin`, `concurrentRefreshHasOneWinner` | PASS |
| Logout ends access | `logoutEndsAccess` | PASS |
| API keys are hashed, revocable, tenant-scoped, and no secret appears in logs | `secretsAreHashedAndNotLogged` | PASS |
| The database refuses a session for a user who is not a member | `databaseRejectsSessionForNonMember` | PASS |
| Migrations apply to a clean database; restart leaves them unchanged | manual restart check above | PASS |
| Windows commands in the README, `docker compose` start-up | | NOT TESTED |

## Limitations
- No login rate limiting. Do not expose this to the internet.
- No HTTPS (local only).
- No APIs to manage tenants, users or roles; demo data comes from the seeder.
- Expired token rows are never purged.

## First command, URL and files to read
- First command: `mvn -B verify` (with PostgreSQL, Redis and Kafka running), or `docker compose up -d --build`.
- URL: http://127.0.0.1:8080/actuator/health
- Read first:
  1. `src/main/resources/db/migration/V1__tenants_auth_customers.sql`
  2. `src/main/java/ai/metermind/security/TokenAuthFilter.java`
  3. `src/test/java/ai/metermind/Day1AcceptanceTest.java`
