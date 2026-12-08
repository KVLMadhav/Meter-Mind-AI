CREATE TABLE invoices (
    id uuid PRIMARY KEY, tenant_id uuid NOT NULL, customer_id uuid NOT NULL, metric_id uuid NOT NULL,
    subscription_id uuid NOT NULL, plan_version_id uuid NOT NULL, period_start date NOT NULL, cutoff timestamptz NOT NULL,
    kind text NOT NULL CHECK (kind IN ('ORIGINAL','ADJUSTMENT')), adjusts_invoice_id uuid REFERENCES invoices,
    state text NOT NULL CHECK (state IN ('DRAFT','RECONCILING','BLOCKED','READY_TO_FINALIZE','FINALIZED')),
    revision int NOT NULL DEFAULT 1, currency text NOT NULL, quantity bigint NOT NULL, total numeric(19,2) NOT NULL,
    reconciled_aggregate_revision bigint, finalized_at timestamptz, created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id),
    CHECK ((kind = 'ADJUSTMENT') = (adjusts_invoice_id IS NOT NULL)),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer_accounts (tenant_id, id),
    FOREIGN KEY (tenant_id, subscription_id) REFERENCES subscriptions (tenant_id, id),
    FOREIGN KEY (tenant_id, plan_version_id, metric_id) REFERENCES plan_versions (tenant_id, id, metric_id)
);
CREATE UNIQUE INDEX one_original_invoice ON invoices (tenant_id, customer_id, metric_id, period_start) WHERE kind = 'ORIGINAL';
CREATE TABLE invoice_lines (
    invoice_id uuid NOT NULL REFERENCES invoices, ordinal int NOT NULL, from_unit bigint NOT NULL, to_unit bigint,
    quantity bigint NOT NULL, unit_price numeric(19,6), subtotal numeric(25,6) NOT NULL,
    PRIMARY KEY (invoice_id, ordinal)
);
CREATE TABLE reconciliation_runs (
    id uuid PRIMARY KEY, invoice_id uuid NOT NULL REFERENCES invoices, invoice_revision int NOT NULL,
    aggregate_revision bigint NOT NULL, outcome text NOT NULL, run_by uuid NOT NULL REFERENCES users,
    at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE reconciliation_findings (
    run_id uuid NOT NULL REFERENCES reconciliation_runs, check_name text NOT NULL, severity text NOT NULL,
    outcome text NOT NULL CHECK (outcome IN ('PASS','FAIL','NOT_COMPARABLE')),
    expected text, actual text, difference text, evidence text NOT NULL,
    PRIMARY KEY (run_id, check_name)
);
CREATE TABLE aggregate_repairs (
    id uuid PRIMARY KEY, invoice_id uuid NOT NULL REFERENCES invoices, requested_by uuid NOT NULL REFERENCES users,
    reason text NOT NULL, before_quantity bigint NOT NULL, after_quantity bigint NOT NULL,
    before_revision bigint NOT NULL, after_revision bigint NOT NULL, at timestamptz NOT NULL DEFAULT now()
);

CREATE FUNCTION protect_finalized_invoice() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.state = 'FINALIZED' THEN
        RAISE EXCEPTION 'finalized invoices are immutable' USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END $$;
CREATE TRIGGER invoice_immutable BEFORE UPDATE OR DELETE ON invoices FOR EACH ROW EXECUTE FUNCTION protect_finalized_invoice();
CREATE FUNCTION protect_finalized_lines() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE target uuid := CASE WHEN TG_OP = 'DELETE' THEN OLD.invoice_id ELSE NEW.invoice_id END;
BEGIN
    IF EXISTS (SELECT 1 FROM invoices WHERE id = target AND state = 'FINALIZED')
       OR (TG_OP = 'UPDATE' AND EXISTS (SELECT 1 FROM invoices WHERE id = OLD.invoice_id AND state = 'FINALIZED')) THEN
        RAISE EXCEPTION 'finalized invoice lines are immutable' USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END $$;
CREATE TRIGGER lines_immutable BEFORE INSERT OR UPDATE OR DELETE ON invoice_lines FOR EACH ROW EXECUTE FUNCTION protect_finalized_lines();
