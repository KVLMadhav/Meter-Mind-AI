CREATE TABLE quota_limits (
    tenant_id uuid NOT NULL, customer_id uuid NOT NULL, metric_id uuid NOT NULL,
    limit_units bigint NOT NULL CHECK (limit_units >= 0),
    PRIMARY KEY (tenant_id, customer_id, metric_id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer_accounts (tenant_id, id),
    FOREIGN KEY (tenant_id, metric_id) REFERENCES metric_definitions (tenant_id, id)
);
CREATE TABLE reservations (
    id uuid PRIMARY KEY, tenant_id uuid NOT NULL, reservation_id text NOT NULL,
    customer_id uuid NOT NULL, metric_id uuid NOT NULL, period_start date NOT NULL,
    quantity bigint NOT NULL CHECK (quantity > 0), request_hash text NOT NULL,
    state text NOT NULL CHECK (state IN ('HELD','COMMITTED','RELEASED','EXPIRED','DENIED')),
    expires_at timestamptz NOT NULL, usage_event_id uuid UNIQUE,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, reservation_id), UNIQUE (tenant_id, id),
    CHECK ((state = 'COMMITTED') = (usage_event_id IS NOT NULL)),
    FOREIGN KEY (tenant_id, customer_id, metric_id) REFERENCES quota_limits (tenant_id, customer_id, metric_id),
    FOREIGN KEY (tenant_id, usage_event_id) REFERENCES usage_events (tenant_id, id)
);
CREATE INDEX reservations_scope ON reservations (tenant_id, customer_id, metric_id, period_start);
CREATE TABLE reservation_audit (
    reservation uuid NOT NULL REFERENCES reservations, state text NOT NULL, at timestamptz NOT NULL DEFAULT now()
);
