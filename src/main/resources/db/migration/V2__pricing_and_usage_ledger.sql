CREATE EXTENSION IF NOT EXISTS btree_gist;

CREATE TABLE metric_definitions (
    id uuid PRIMARY KEY, tenant_id uuid NOT NULL REFERENCES tenants,
    code text NOT NULL CHECK (code ~ '^[a-z0-9_]{1,60}$'), unit text NOT NULL, active boolean NOT NULL DEFAULT true,
    UNIQUE (tenant_id, code), UNIQUE (tenant_id, id)
);
CREATE TABLE plan_versions (
    id uuid PRIMARY KEY, tenant_id uuid NOT NULL, metric_id uuid NOT NULL,
    plan_code text NOT NULL, version int NOT NULL, currency text NOT NULL CHECK (currency IN ('INR','USD','EUR')),
    UNIQUE (tenant_id, plan_code, version), UNIQUE (tenant_id, id), UNIQUE (tenant_id, id, metric_id),
    FOREIGN KEY (tenant_id, metric_id) REFERENCES metric_definitions (tenant_id, id)
);
CREATE TABLE pricing_tiers (
    tenant_id uuid NOT NULL, plan_version_id uuid NOT NULL, ordinal int NOT NULL,
    up_to bigint CHECK (up_to > 0), unit_price numeric(19,6) NOT NULL CHECK (unit_price >= 0),
    PRIMARY KEY (plan_version_id, ordinal),
    FOREIGN KEY (tenant_id, plan_version_id) REFERENCES plan_versions (tenant_id, id)
);
-- Billing periods are UTC calendar months, so subscriptions start and end on month boundaries.
CREATE TABLE subscriptions (
    id uuid PRIMARY KEY, tenant_id uuid NOT NULL, customer_id uuid NOT NULL,
    plan_version_id uuid NOT NULL, metric_id uuid NOT NULL,
    starts_at timestamptz NOT NULL, ends_at timestamptz CHECK (ends_at > starts_at),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer_accounts (tenant_id, id),
    FOREIGN KEY (tenant_id, plan_version_id, metric_id) REFERENCES plan_versions (tenant_id, id, metric_id),
    EXCLUDE USING gist (tenant_id WITH =, customer_id WITH =, metric_id WITH =, tstzrange(starts_at, ends_at) WITH &&)
);
-- Locked while usage is accepted (shared) and while a period is closed (exclusive).
CREATE TABLE billing_periods (
    tenant_id uuid NOT NULL, customer_id uuid NOT NULL, metric_id uuid NOT NULL, period_start date NOT NULL,
    status text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','CLOSED')), cutoff timestamptz,
    PRIMARY KEY (tenant_id, customer_id, metric_id, period_start),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer_accounts (tenant_id, id),
    FOREIGN KEY (tenant_id, metric_id) REFERENCES metric_definitions (tenant_id, id)
);
CREATE TABLE usage_events (
    id uuid PRIMARY KEY, tenant_id uuid NOT NULL, event_id text NOT NULL,
    customer_id uuid NOT NULL, metric_id uuid NOT NULL, subscription_id uuid NOT NULL, period_start date NOT NULL,
    quantity bigint NOT NULL CHECK (quantity BETWEEN 1 AND 1000000000),
    occurred_at timestamptz NOT NULL, received_at timestamptz NOT NULL DEFAULT now(),
    late boolean NOT NULL, payload_hash text NOT NULL, metadata text NOT NULL,
    UNIQUE (tenant_id, event_id), UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer_accounts (tenant_id, id),
    FOREIGN KEY (tenant_id, metric_id) REFERENCES metric_definitions (tenant_id, id),
    FOREIGN KEY (tenant_id, subscription_id) REFERENCES subscriptions (tenant_id, id)
);
CREATE INDEX usage_events_period ON usage_events (tenant_id, customer_id, metric_id, period_start);

CREATE TABLE outbox_events (
    id uuid PRIMARY KEY, tenant_id uuid NOT NULL, usage_event_id uuid NOT NULL UNIQUE,
    message_key text NOT NULL, payload text NOT NULL,
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','PUBLISHED','DEAD')),
    attempts int NOT NULL DEFAULT 0, last_error text, next_attempt_at timestamptz NOT NULL DEFAULT now(),
    claim_owner text, claim_expires_at timestamptz, published_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (tenant_id, usage_event_id) REFERENCES usage_events (tenant_id, id)
);
CREATE INDEX outbox_pending ON outbox_events (next_attempt_at) WHERE status = 'PENDING';

CREATE FUNCTION reject_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION '% rows are immutable', TG_TABLE_NAME USING ERRCODE = 'integrity_constraint_violation'; END $$;
CREATE TRIGGER usage_immutable BEFORE UPDATE OR DELETE ON usage_events FOR EACH ROW EXECUTE FUNCTION reject_change();
CREATE TRIGGER plan_immutable BEFORE UPDATE OR DELETE ON plan_versions FOR EACH ROW EXECUTE FUNCTION reject_change();
CREATE TRIGGER tier_immutable BEFORE UPDATE OR DELETE ON pricing_tiers FOR EACH ROW EXECUTE FUNCTION reject_change();
