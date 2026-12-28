# Finance console

A small server-rendered web application (Servlets, JSP, JSTL) on an Oracle double-entry ledger written in PL/SQL.

MeterMind finalizes an invoice and sends its signed webhook here. A servlet checks the signature and calls a PL/SQL procedure, which posts the invoice to the ledger once. Finance staff look up entries, reverse a wrong one and check the trial balance in the browser.

```mermaid
flowchart LR
  MM[MeterMind] -- signed webhook --> WS[WebhookServlet]
  Browser --> F[SecurityFilter] --> S[Servlets] --> JSP[JSP pages]
  WS --> L[OracleLedger, JDBC CallableStatement]
  S --> L
  L --> P[ledger_pkg, PL/SQL] --> DB[(Oracle)]
```

## Run it

From the repository root, with `.env` set up as in the main README. The Oracle image is a large download.

```sh
docker compose --profile finance up -d --build
python3 scripts/finance-demo.py
```

Then open http://127.0.0.1:8081 and sign in as `finance` with `local-dev-only` (or your own `FINANCE_PASSWORD`).

## Where to look

| File | What it does |
|---|---|
| [`V1__ledger_tables.sql`](src/main/resources/db/migration/V1__ledger_tables.sql) | Tables, checks and the unique index that allows one posting per invoice |
| [`V2__ledger_package.sql`](src/main/resources/db/migration/V2__ledger_package.sql) | `ledger_pkg`: `post_invoice`, `reverse_entry`, `trial_balance`, and the triggers that lock posted rows |
| [`OracleLedger.java`](src/main/java/ai/metermind/finance/OracleLedger.java) | Calls the procedures, reads OUT parameters and a `SYS_REFCURSOR`, commits or rolls back |
| [`WebhookServlet.java`](src/main/java/ai/metermind/finance/WebhookServlet.java) | Checks the HMAC signature on the raw body, then posts |
| [`SecurityFilter.java`](src/main/java/ai/metermind/finance/SecurityFilter.java) | Login check, CSRF token and response headers for every page |
| [`WEB-INF/jsp`](src/main/webapp/WEB-INF/jsp) | The pages. Users cannot open them directly, only through a servlet |

## Decisions

- **A unique index stops double posting, not a `SELECT` before the `INSERT`.** Two deliveries at the same moment would both pass a `SELECT`. With the index the second one gets `DUP_VAL_ON_INDEX` and is answered as a duplicate.
- **Entries are never edited.** A mistake is fixed with a reversing entry, so the history stays complete. Triggers refuse `UPDATE` and `DELETE`.
- **The package never commits.** The Java caller owns the transaction, so an entry and its lines are saved together or not at all.
- **The same invoice with a different amount is an error (409)**, not a duplicate. Someone has to look at it.

## Tests

`mvn verify` runs the servlets, filter and JSP pages in a real Tomcat with an in-memory ledger. With `LEDGER_DB_URL`, `LEDGER_DB_USER` and `LEDGER_DB_PASSWORD` set it also runs the PL/SQL tests on a real Oracle database, including 20 deliveries of one invoice at the same moment. CI always runs both, then the full path from a finalized invoice to the JSP pages.

## Limits

- One user from environment variables and no login rate limit. Local use only.
- One database user owns the tables and runs the application. In production these would be separate.
- Two accounts and no tax.
