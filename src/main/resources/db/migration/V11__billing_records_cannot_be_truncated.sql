-- Row triggers already refuse UPDATE and DELETE on the ledger, finalized invoices and price lists.
-- TRUNCATE does not fire row triggers, so it needs its own statement triggers.
CREATE TRIGGER usage_no_truncate BEFORE TRUNCATE ON usage_events FOR EACH STATEMENT EXECUTE FUNCTION reject_change();
CREATE TRIGGER invoices_no_truncate BEFORE TRUNCATE ON invoices FOR EACH STATEMENT EXECUTE FUNCTION reject_change();
CREATE TRIGGER lines_no_truncate BEFORE TRUNCATE ON invoice_lines FOR EACH STATEMENT EXECUTE FUNCTION reject_change();
CREATE TRIGGER plans_no_truncate BEFORE TRUNCATE ON plan_versions FOR EACH STATEMENT EXECUTE FUNCTION reject_change();
CREATE TRIGGER tiers_no_truncate BEFORE TRUNCATE ON pricing_tiers FOR EACH STATEMENT EXECUTE FUNCTION reject_change();
