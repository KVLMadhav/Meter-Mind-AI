-- Day 4 follow-up: quota counters that may be wrong wait here until they are rebuilt from PostgreSQL.
-- While a scope has a row here, new reservations for it are refused with 503 (fail closed).
CREATE TABLE quota_recovery_queue (
    tenant_id    uuid NOT NULL,
    customer_id  uuid NOT NULL,
    metric_id    uuid NOT NULL,
    period_start date NOT NULL,
    reason       text NOT NULL CHECK (reason IN ('COUNTER_MISSING', 'REDIS_ERROR', 'RELEASE_NOT_APPLIED',
                                                 'DIRECT_USAGE_NOT_COUNTED')),
    queued_at    timestamptz NOT NULL DEFAULT now(),
    attempts     int NOT NULL DEFAULT 0,
    last_error   text,
    PRIMARY KEY (tenant_id, customer_id, metric_id, period_start),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer_accounts (tenant_id, id),
    FOREIGN KEY (tenant_id, metric_id) REFERENCES metric_definitions (tenant_id, id)
);
