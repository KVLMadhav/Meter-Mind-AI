-- Day 5 follow-up: an invoice keeps a full snapshot of how it was calculated, and each reconciliation run
-- records exactly which evidence it checked, so a later change to that evidence makes the result stale.

-- How the money was calculated (null on invoices created before this migration).
ALTER TABLE invoices
    ADD COLUMN unit                      text,
    ADD COLUMN rate_scale                int,
    ADD COLUMN money_scale               int,
    ADD COLUMN rounding_mode             text,
    ADD COLUMN rounding_point            text,
    ADD COLUMN tax_total                 numeric(19,2) NOT NULL DEFAULT 0,
    -- The source evidence at the cutoff: the aggregate revision, and a checkpoint of the append-only ledger.
    ADD COLUMN source_aggregate_revision bigint,
    ADD COLUMN ledger_event_count        bigint,
    ADD COLUMN ledger_checkpoint         timestamptz;

-- What one reconciliation run looked at.
ALTER TABLE reconciliation_runs
    ADD COLUMN ledger_event_count bigint,
    ADD COLUMN ledger_checkpoint  timestamptz,
    ADD COLUMN plan_version_id    uuid;

-- Who ran the repair and what came of it is already stored; add the outcome in words.
ALTER TABLE aggregate_repairs
    ADD COLUMN result text NOT NULL DEFAULT 'APPLIED';
