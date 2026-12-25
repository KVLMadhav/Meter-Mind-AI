# Interview defence
Ten likely questions about this repository. Each answer is three sentences and points to the code.

**1. A client times out and sends the same usage event again. What happens?**
The client reuses the event ID, and a unique key on (tenant, event ID) means only one row can exist. The same data gets the original answer back with `duplicate: true`; different data under the same ID gets `409 EVENT_ID_CONFLICT`, because a hash of the business fields is stored with the event. In the crash drill 17 events were stored just before a kill without the client ever hearing back, and every retry was recognised.
→ `src/main/java/ai/metermind/billing/UsageService.java`

**2. Why an outbox table instead of sending to Kafka directly?**
A database commit and a Kafka send cannot be one atomic step, so sending directly can lose an event or announce one that was rolled back. The usage row and the outbox row are committed together, and a relay publishes afterwards, at least once. The cost is a delay and possible repeats, which the consumer handles.
→ `src/main/java/ai/metermind/events/OutboxRelay.java`

**3. Is this exactly-once processing?**
No: delivery is at least once and the processing is idempotent. The aggregator inserts a "processed" marker and changes the total in one PostgreSQL transaction, so a repeated message finds the marker and does nothing. After five kills under load, the aggregate still equalled the ledger.
→ `src/main/java/ai/metermind/events/Aggregator.java`

**4. Why keep both a ledger and an aggregate?**
The ledger is append-only evidence of every event, and adding it up on every page view would get slower each month. The aggregate is a fast running total that can always be rebuilt from the ledger. The invoice is priced from the ledger and compared with the aggregate, so a wrong total is found before a customer sees it.
→ `src/main/java/ai/metermind/invoice/InvoiceService.java`

**5. How do you stop two requests from taking the last unit of a quota?**
A Lua script in Redis checks and takes the units in one atomic step, and PostgreSQL stores the reservation as the durable record. If Redis is down or its counter is missing, the answer is `503`, never a guess, and the counter is rebuilt from PostgreSQL. With two instances and 40 clients, limits of 200, 300 and 400 gave exactly 200, 300 and 400 approvals.
→ `src/main/java/ai/metermind/quota/QuotaCounter.java`

**6. Tell me about a real bug you found.**
My crash drill showed the quota counter 204 units too low after five kills, although no usage was lost: the app committed to PostgreSQL first and counted in Redis second, and a crash in between lost the count for good. I swapped the order inside the transaction, so a crash can only leave the counter too high, which is safe and fixed by a rebuild. The two-instance drill also found a race between a rebuild and a commit that approved 403 of 400 units, fixed by making both hold the same advisory lock.
→ `src/main/java/ai/metermind/quota/QuotaService.java`, `docs/performance/results.md`

**7. What was the bottleneck, and how did you find it?**
The load test showed usage arriving far faster than it was aggregated, because the relay waited for Kafka after every single row. Sending a batch of 200 and waiting once took it from 41.7 to 759.5 events per second on the same machine. I kept the safety rules: rows are still leased, still marked only after the acknowledgement, and an unreachable broker costs one row an attempt instead of the whole batch.
→ `src/main/java/ai/metermind/events/OutboxRelay.java`

**8. How are invoice amounts kept correct, and can an issued invoice change?**
Amounts are BigDecimal in Java and numeric in PostgreSQL, tier subtotals stay exact, and only the total is rounded, once, half up to 2 decimals. Before an invoice is finalized the Revenue Integrity Guard recalculates it from the ledger inside the same transaction, and a mismatch gives `409 INVOICE_BLOCKED`. After that, database triggers refuse UPDATE, DELETE and TRUNCATE, and late usage becomes a new linked adjustment.
→ `src/main/java/ai/metermind/billing/Pricing.java`, `src/test/java/ai/metermind/FinalizedInvoiceTest.java`

**9. Why encrypt webhook secrets instead of hashing them, and what did you learn?**
Access tokens are hashed because I only compare them, but a signing secret is needed again for every delivery, so it is encrypted with AES-256-GCM and a key that stays outside the database. The target's ID is authenticated too, so a secret copied to another row does not decrypt. While testing the migration I saw that DROP COLUMN leaves the old values readable in PostgreSQL's file, so the migration also rewrites the table, and secrets in older backups still have to be replaced.
→ `src/main/java/ai/metermind/webhook/SecretCipher.java`, `V10__Encrypt_webhook_secrets.java`

**10. What stops the AI from changing a bill or showing another tenant's data?**
Java looks up the invoice inside the caller's tenant and sends only a few read-only facts, with no tenant ID and no customer name, and the Python service has no database and gives the model no tools. Any claim that does not cite evidence from this request is dropped, and tests put attack text into names, notes and evidence. I have tested this with a fake model and a replaced network, not yet with a live one.
→ `src/main/java/ai/metermind/ai/AiController.java`, `ai-service/app.py`

## Do not claim
- "Exactly-once", "production-ready", "highly available" or any number that is not in `docs/performance/raw/`.
- Volume pricing: only graduated tiers are built (each unit is charged at the price of its own tier).
- A live AI model, tax, payments, or more than two instances.
