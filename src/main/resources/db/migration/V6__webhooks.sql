CREATE TABLE webhook_targets (
    id uuid PRIMARY KEY, tenant_id uuid NOT NULL REFERENCES tenants, url text NOT NULL,
    signing_secret text NOT NULL,  -- needed in clear to sign; see limitations
    active boolean NOT NULL DEFAULT true, UNIQUE (tenant_id, id)
);
CREATE TABLE webhook_deliveries (
    id uuid PRIMARY KEY, tenant_id uuid NOT NULL, target_id uuid NOT NULL, event_type text NOT NULL,
    invoice_id uuid NOT NULL, payload text NOT NULL, payload_hash text NOT NULL,
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','DELIVERED','FAILED')),
    attempts int NOT NULL DEFAULT 0, next_attempt_at timestamptz NOT NULL DEFAULT now(),
    claim_expires_at timestamptz, http_status int, last_error text,
    created_at timestamptz NOT NULL DEFAULT now(), delivered_at timestamptz,
    UNIQUE (target_id, event_type, invoice_id),
    FOREIGN KEY (tenant_id, target_id) REFERENCES webhook_targets (tenant_id, id),
    FOREIGN KEY (tenant_id, invoice_id) REFERENCES invoices (tenant_id, id)
);
CREATE TABLE webhook_attempts (
    delivery_id uuid NOT NULL REFERENCES webhook_deliveries, attempt int NOT NULL, http_status int, error text,
    at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (delivery_id, attempt)
);
