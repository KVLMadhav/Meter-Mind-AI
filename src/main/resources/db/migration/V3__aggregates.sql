CREATE TABLE processed_events (
    consumer text NOT NULL, usage_event_id uuid NOT NULL REFERENCES usage_events,
    processed_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer, usage_event_id)
);
CREATE TABLE usage_aggregates (
    tenant_id uuid NOT NULL, customer_id uuid NOT NULL, metric_id uuid NOT NULL, period_start date NOT NULL,
    quantity bigint NOT NULL CHECK (quantity >= 0), revision bigint NOT NULL DEFAULT 1,
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, customer_id, metric_id, period_start),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer_accounts (tenant_id, id),
    FOREIGN KEY (tenant_id, metric_id) REFERENCES metric_definitions (tenant_id, id)
);
