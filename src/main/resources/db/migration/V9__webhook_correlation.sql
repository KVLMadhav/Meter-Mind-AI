-- Day 6 follow-up: a webhook delivery remembers the correlation ID of the request that finalized the invoice,
-- so one request can be traced from HTTP through billing to the webhook. Manual retries are counted.
ALTER TABLE webhook_deliveries
    ADD COLUMN correlation_id text,
    ADD COLUMN manual_retries int NOT NULL DEFAULT 0;
