# Day 7: audit, AI investigator, handover

## Defects found by self-review and fixed
- Quota counters did not start for a new month, so reservations would be refused.
- A failed limit change could leave the old limit live in Redis.
- No way to end a subscription, so plans could not be changed.
- Two invoice queries did not filter by tenant explicitly (IDs were already tenant-checked).
- Tests shared the application's Kafka topic.
- Pending deliveries for a disabled webhook are no longer sent.
Found earlier (Day 4): a leftover Redis hold could under-count a larger retry.

## AI investigator
Java checks access, runs allowlisted read-only queries and sends only that evidence. Python has no database
and the model has no tools. Claims without a valid citation are dropped. A citation shows which evidence was
named, **not** that the sentence is correct. Only the fake provider has been run. No policy documents or RAG.
