package ai.metermind.invoice;

import ai.metermind.billing.Catalog;
import ai.metermind.billing.Periods;
import ai.metermind.billing.Pricing;
import ai.metermind.events.Aggregator;
import ai.metermind.web.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class InvoiceService {
    public record Invoice(UUID id, UUID customerId, UUID metricId, UUID subscriptionId, UUID planVersionId,
            LocalDate periodStart, Instant cutoff, String kind, UUID adjustsInvoiceId, String state, int revision,
            String currency, long quantity, BigDecimal total, Long reconciledAggregateRevision, Instant finalizedAt) {}
    public record Finding(String check, String severity, String outcome, String expected, String actual,
            String difference, String evidence) {}
    public record Run(UUID id, String outcome, long aggregateRevision, List<Finding> findings) {}
    private record Aggregate(long quantity, long revision) {}

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final Catalog catalog;
    private final ApplicationEventPublisher events;
    private final MeterRegistry metrics;

    InvoiceService(JdbcClient db, TransactionTemplate tx, Catalog catalog, ApplicationEventPublisher events,
            MeterRegistry metrics) {
        this.db = db;
        this.tx = tx;
        this.catalog = catalog;
        this.events = events;
        this.metrics = metrics;
    }

    /** Closes the period and builds the draft from the ledger. Calling again returns the same invoice. */
    @Transactional
    public Invoice draft(UUID tenantId, UUID customerId, UUID metricId, LocalDate period) {
        if (period.getDayOfMonth() != 1 || Periods.end(period).isAfter(Instant.now())) {
            throw error(HttpStatus.BAD_REQUEST, "PERIOD_NOT_ENDED", "periodStart must be the first day of a finished month");
        }
        var subscription = db.sql("""
                SELECT s.id, s.plan_version_id, p.currency FROM subscriptions s
                JOIN plan_versions p ON p.tenant_id = s.tenant_id AND p.id = s.plan_version_id
                WHERE s.tenant_id = ? AND s.customer_id = ? AND s.metric_id = ? AND s.starts_at <= ?
                  AND (s.ends_at IS NULL OR s.ends_at > ?)""")
                .params(tenantId, customerId, metricId, Periods.ts(Periods.start(period)), Periods.ts(Periods.start(period)))
                .query().listOfRows().stream().findFirst()
                .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "NOT_FOUND", "No subscription for that period"));
        Object[] scope = {tenantId, customerId, metricId, period};
        db.sql("""
                INSERT INTO billing_periods (tenant_id, customer_id, metric_id, period_start) VALUES (?, ?, ?, ?)
                ON CONFLICT DO NOTHING""").params(scope).update();
        // Waits for usage being accepted right now; later arrivals see CLOSED and are marked late.
        db.sql("""
                SELECT status FROM billing_periods WHERE tenant_id = ? AND customer_id = ? AND metric_id = ?
                AND period_start = ? FOR UPDATE""").params(scope).query(String.class).single();
        var existing = db.sql("""
                SELECT id FROM invoices WHERE tenant_id = ? AND customer_id = ? AND metric_id = ? AND period_start = ?
                AND kind = 'ORIGINAL'""").params(scope).query(UUID.class).optional();
        if (existing.isPresent()) return get(tenantId, existing.get());
        long unprocessed = db.sql("""
                SELECT count(*) FROM usage_events u WHERE tenant_id = ? AND customer_id = ? AND metric_id = ?
                AND period_start = ? AND NOT late
                AND NOT EXISTS (SELECT 1 FROM processed_events p WHERE p.consumer = '%s' AND p.usage_event_id = u.id)"""
                .formatted(Aggregator.CONSUMER)).params(scope).query(Long.class).single();
        if (unprocessed > 0) {
            throw error(HttpStatus.CONFLICT, "PROCESSING_INCOMPLETE", unprocessed + " usage events are not processed yet");
        }
        db.sql("""
                UPDATE billing_periods SET status = 'CLOSED', cutoff = now() WHERE tenant_id = ? AND customer_id = ?
                AND metric_id = ? AND period_start = ?""").params(scope).update();

        UUID planVersion = (UUID) subscription.get("plan_version_id");
        var quote = Pricing.price(catalog.tiers(tenantId, planVersion), ledger(tenantId, customerId, metricId, period, false));
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO invoices (id, tenant_id, customer_id, metric_id, subscription_id, plan_version_id,
                    period_start, cutoff, kind, state, currency, quantity, total)
                VALUES (?, ?, ?, ?, ?, ?, ?, now(), 'ORIGINAL', 'DRAFT', ?, ?, ?)""")
                .params(id, tenantId, customerId, metricId, subscription.get("id"), planVersion, period,
                        subscription.get("currency"), quote.quantity(), quote.total())
                .update();
        for (int i = 0; i < quote.lines().size(); i++) {
            var l = quote.lines().get(i);
            line(id, i, l.fromUnit(), l.toUnit(), l.quantity(), l.unitPrice(), l.subtotal());
        }
        return get(tenantId, id);
    }

    @Transactional
    public Run reconcile(UUID tenantId, UUID userId, UUID invoiceId) {
        var invoice = locked(tenantId, invoiceId);
        if (invoice.state().equals("FINALIZED")) {
            throw error(HttpStatus.CONFLICT, "ALREADY_FINALIZED", "The invoice is finalized");
        }
        db.sql("UPDATE invoices SET state = 'RECONCILING' WHERE id = ?").param(invoiceId).update();
        var aggregate = aggregate(invoice);
        var findings = check(tenantId, invoice, aggregate);
        boolean blocked = blocked(findings);
        UUID run = UUID.randomUUID();
        db.sql("""
                INSERT INTO reconciliation_runs (id, invoice_id, invoice_revision, aggregate_revision, outcome, run_by)
                VALUES (?, ?, ?, ?, ?, ?)""")
                .params(run, invoiceId, invoice.revision(), aggregate.revision(), blocked ? "BLOCKED" : "PASS", userId)
                .update();
        for (var f : findings) {
            db.sql("""
                    INSERT INTO reconciliation_findings (run_id, check_name, severity, outcome, expected, actual,
                        difference, evidence) VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")
                    .params(run, f.check(), f.severity(), f.outcome(), f.expected(), f.actual(), f.difference(), f.evidence())
                    .update();
        }
        db.sql("UPDATE invoices SET state = ?, reconciled_aggregate_revision = ? WHERE id = ?")
                .params(blocked ? "BLOCKED" : "READY_TO_FINALIZE", aggregate.revision(), invoiceId).update();
        metrics.counter("metermind.reconciliation.runs", "outcome", blocked ? "blocked" : "pass").increment();
        return new Run(run, blocked ? "BLOCKED" : "PASS", aggregate.revision(), findings);
    }

    /** Re-checks the evidence inside the same transaction that issues the invoice. */
    public Invoice finalizeInvoice(UUID tenantId, UUID invoiceId) {
        Invoice result = tx.execute(s -> {
            var invoice = locked(tenantId, invoiceId);
            if (invoice.state().equals("FINALIZED")) return invoice;
            if (!invoice.state().equals("READY_TO_FINALIZE")) {
                metrics.counter("metermind.invoice.blocked", "reason", invoice.state().equals("BLOCKED") ? "findings" : "not_reconciled").increment();
                throw error(HttpStatus.CONFLICT, invoice.state().equals("BLOCKED") ? "INVOICE_BLOCKED" : "NOT_RECONCILED",
                        "A passing reconciliation is required");
            }
            var aggregate = aggregate(invoice);
            if (aggregate.revision() != invoice.reconciledAggregateRevision() || blocked(check(tenantId, invoice, aggregate))) {
                db.sql("UPDATE invoices SET state = 'DRAFT' WHERE id = ?").param(invoiceId).update();
                return null; // commit the downgrade, then report it
            }
            db.sql("UPDATE invoices SET state = 'FINALIZED', finalized_at = now() WHERE id = ?").param(invoiceId).update();
            events.publishEvent(new InvoiceFinalized(tenantId, invoiceId, invoice.kind(), invoice.currency(), invoice.total()));
            return get(tenantId, invoiceId);
        });
        if (result == null) {
            metrics.counter("metermind.invoice.blocked", "reason", "stale").increment();
            throw error(HttpStatus.CONFLICT, "STALE_RECONCILIATION", "Evidence changed after reconciliation. Run it again.");
        }
        return result;
    }

    public Map<String, Object> repairPreview(UUID tenantId, UUID invoiceId) {
        var invoice = get(tenantId, invoiceId);
        var aggregate = aggregate(invoice);
        long ledger = ledger(tenantId, invoice.customerId(), invoice.metricId(), invoice.periodStart(), false);
        return Map.of("aggregateNow", aggregate.quantity(), "aggregateAfterRepair", ledger,
                "difference", ledger - aggregate.quantity(), "revision", aggregate.revision());
    }

    /** Rebuilds only the derived total. Usage rows and issued invoices are never edited. */
    @Transactional
    public Map<String, Object> repair(UUID tenantId, UUID userId, UUID invoiceId, String reason) {
        var invoice = locked(tenantId, invoiceId);
        if (invoice.state().equals("FINALIZED")) {
            throw error(HttpStatus.CONFLICT, "ALREADY_FINALIZED", "Correct a finalized invoice with an adjustment");
        }
        var before = aggregate(invoice);
        long ledger = ledger(tenantId, invoice.customerId(), invoice.metricId(), invoice.periodStart(), false);
        db.sql("""
                INSERT INTO usage_aggregates AS a (tenant_id, customer_id, metric_id, period_start, quantity)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT (tenant_id, customer_id, metric_id, period_start)
                DO UPDATE SET quantity = excluded.quantity, revision = a.revision + 1, updated_at = now()""")
                .params(tenantId, invoice.customerId(), invoice.metricId(), invoice.periodStart(), ledger).update();
        var after = aggregate(invoice);
        db.sql("UPDATE invoices SET state = 'DRAFT', revision = revision + 1, reconciled_aggregate_revision = NULL WHERE id = ?")
                .param(invoiceId).update();
        db.sql("""
                INSERT INTO aggregate_repairs (id, invoice_id, requested_by, reason, before_quantity, after_quantity,
                    before_revision, after_revision) VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(UUID.randomUUID(), invoiceId, userId, reason, before.quantity(), after.quantity(),
                        before.revision(), after.revision()).update();
        return Map.of("before", before.quantity(), "after", after.quantity(), "revision", after.revision());
    }

    /** Bills usage that arrived after closure as a new, linked document. */
    @Transactional
    public Invoice adjust(UUID tenantId, UUID invoiceId) {
        var original = locked(tenantId, invoiceId);
        if (!original.kind().equals("ORIGINAL") || !original.state().equals("FINALIZED")) {
            throw error(HttpStatus.CONFLICT, "NOT_ADJUSTABLE", "Only a finalized original invoice can be adjusted");
        }
        var billed = db.sql("SELECT sum(quantity) AS q, sum(total) AS t FROM invoices WHERE id = ? OR adjusts_invoice_id = ?")
                .params(invoiceId, invoiceId).query().singleRow();
        long billedQuantity = ((Number) billed.get("q")).longValue();
        long all = ledger(tenantId, original.customerId(), original.metricId(), original.periodStart(), true);
        if (all == billedQuantity) throw error(HttpStatus.CONFLICT, "NOTHING_TO_ADJUST", "No unbilled late usage");
        var amount = Pricing.price(catalog.tiers(tenantId, original.planVersionId()), all).total()
                .subtract((BigDecimal) billed.get("t"));
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO invoices (id, tenant_id, customer_id, metric_id, subscription_id, plan_version_id,
                    period_start, cutoff, kind, adjusts_invoice_id, state, currency, quantity, total)
                VALUES (?, ?, ?, ?, ?, ?, ?, now(), 'ADJUSTMENT', ?, 'DRAFT', ?, ?, ?)""")
                .params(id, tenantId, original.customerId(), original.metricId(), original.subscriptionId(),
                        original.planVersionId(), original.periodStart(), invoiceId, original.currency(),
                        all - billedQuantity, amount).update();
        line(id, 0, billedQuantity + 1, all, all - billedQuantity, null, amount);
        db.sql("UPDATE invoices SET state = 'FINALIZED', finalized_at = now() WHERE id = ?").param(id).update();
        events.publishEvent(new InvoiceFinalized(tenantId, id, "ADJUSTMENT", original.currency(), amount));
        return get(tenantId, id);
    }

    public Invoice get(UUID tenantId, UUID id) {
        return db.sql("SELECT * FROM invoices WHERE tenant_id = ? AND id = ?").params(tenantId, id)
                .query((rs, n) -> new Invoice(rs.getObject("id", UUID.class), rs.getObject("customer_id", UUID.class),
                        rs.getObject("metric_id", UUID.class), rs.getObject("subscription_id", UUID.class),
                        rs.getObject("plan_version_id", UUID.class), rs.getDate("period_start").toLocalDate(),
                        rs.getTimestamp("cutoff").toInstant(), rs.getString("kind"),
                        rs.getObject("adjusts_invoice_id", UUID.class), rs.getString("state"), rs.getInt("revision"),
                        rs.getString("currency"), rs.getLong("quantity"), rs.getBigDecimal("total"),
                        rs.getObject("reconciled_aggregate_revision", Long.class),
                        rs.getTimestamp("finalized_at") == null ? null : rs.getTimestamp("finalized_at").toInstant()))
                .optional().orElseThrow(() -> error(HttpStatus.NOT_FOUND, "NOT_FOUND", "Invoice not found"));
    }

    /** The invoice with lines, latest findings, repairs and the three-way comparison. */
    public Map<String, Object> detail(UUID tenantId, UUID id) {
        var invoice = get(tenantId, id);
        var out = new LinkedHashMap<String, Object>();
        out.put("invoice", invoice);
        out.put("lines", db.sql("""
                SELECT from_unit AS "fromUnit", to_unit AS "toUnit", quantity, unit_price AS "unitPrice", subtotal
                FROM invoice_lines WHERE invoice_id = ? ORDER BY ordinal""").param(id).query().listOfRows());
        var aggregate = aggregate(invoice);
        out.put("comparison", Map.of(
                "ledger", ledger(tenantId, invoice.customerId(), invoice.metricId(), invoice.periodStart(), false),
                "aggregate", aggregate.quantity(), "invoice", invoice.quantity(), "sourceRevision", aggregate.revision()));
        out.put("findings", db.sql("""
                SELECT f.check_name AS "check", f.severity, f.outcome, f.expected, f.actual, f.difference, f.evidence
                FROM reconciliation_findings f WHERE f.run_id =
                    (SELECT id FROM reconciliation_runs WHERE invoice_id = ? ORDER BY at DESC LIMIT 1)
                ORDER BY f.check_name""").param(id).query().listOfRows());
        out.put("repairs", db.sql("""
                SELECT reason, before_quantity AS "before", after_quantity AS "after", at FROM aggregate_repairs
                WHERE invoice_id = ? ORDER BY at""").param(id).query().listOfRows());
        return out;
    }

    private List<Finding> check(UUID tenantId, Invoice invoice, Aggregate aggregate) {
        long ledger = ledger(tenantId, invoice.customerId(), invoice.metricId(), invoice.periodStart(), false);
        var findings = new ArrayList<Finding>();
        findings.add(compare("LEDGER_VS_AGGREGATE", ledger, aggregate.quantity(), "aggregate revision " + aggregate.revision()));
        findings.add(compare("LEDGER_VS_INVOICE_QUANTITY", ledger, invoice.quantity(), "invoice revision " + invoice.revision()));
        var expected = Pricing.price(catalog.tiers(tenantId, invoice.planVersionId()), ledger).total();
        findings.add(new Finding("PRICE_RECALCULATION", "BLOCK", expected.compareTo(invoice.total()) == 0 ? "PASS" : "FAIL",
                expected.toPlainString(), invoice.total().toPlainString(), invoice.total().subtract(expected).toPlainString(),
                "plan version " + invoice.planVersionId()));
        var quota = db.sql("""
                SELECT count(*) AS n, coalesce(sum(r.quantity), 0) AS held, coalesce(sum(u.quantity), 0) AS used
                FROM reservations r JOIN usage_events u ON u.tenant_id = r.tenant_id AND u.id = r.usage_event_id
                WHERE r.tenant_id = ? AND r.customer_id = ? AND r.metric_id = ? AND u.period_start = ? AND NOT u.late""")
                .params(tenantId, invoice.customerId(), invoice.metricId(), invoice.periodStart()).query().singleRow();
        if (((Number) quota.get("n")).longValue() == 0) {
            findings.add(new Finding("QUOTA_SETTLEMENT", "BLOCK", "NOT_COMPARABLE", null, null, null, "no committed reservations"));
        } else {
            findings.add(compare("QUOTA_SETTLEMENT", ((Number) quota.get("held")).longValue(),
                    ((Number) quota.get("used")).longValue(), "committed reservations"));
        }
        findings.add(new Finding("LIVE_REDIS_COUNTER", "INFO", "NOT_COMPARABLE", null, null, null,
                "the counter covers reservations only and has no cutoff"));
        return findings;
    }

    private static Finding compare(String name, long expected, long actual, String evidence) {
        return new Finding(name, "BLOCK", expected == actual ? "PASS" : "FAIL", Long.toString(expected),
                Long.toString(actual), Long.toString(actual - expected), evidence);
    }

    private static boolean blocked(List<Finding> findings) {
        return findings.stream().anyMatch(f -> f.severity().equals("BLOCK") && f.outcome().equals("FAIL"));
    }

    private Aggregate aggregate(Invoice i) {
        return db.sql("""
                SELECT a.quantity, a.revision FROM usage_aggregates a JOIN invoices i
                    ON i.tenant_id = a.tenant_id AND i.customer_id = a.customer_id AND i.metric_id = a.metric_id
                   AND i.period_start = a.period_start WHERE i.id = ?""")
                .param(i.id())
                .query((rs, n) -> new Aggregate(rs.getLong(1), rs.getLong(2))).optional().orElse(new Aggregate(0, 0));
    }

    private long ledger(UUID tenantId, UUID customerId, UUID metricId, LocalDate period, boolean includeLate) {
        return db.sql("""
                SELECT coalesce(sum(quantity), 0) FROM usage_events WHERE tenant_id = ? AND customer_id = ?
                AND metric_id = ? AND period_start = ? AND (NOT late OR ?)""")
                .params(tenantId, customerId, metricId, period, includeLate).query(Long.class).single();
    }

    private Invoice locked(UUID tenantId, UUID id) {
        db.sql("SELECT id FROM invoices WHERE tenant_id = ? AND id = ? FOR UPDATE").params(tenantId, id)
                .query(UUID.class).optional();
        return get(tenantId, id);
    }

    private void line(UUID invoice, int ordinal, long from, Long to, long quantity, BigDecimal price, BigDecimal subtotal) {
        db.sql("""
                INSERT INTO invoice_lines (invoice_id, ordinal, from_unit, to_unit, quantity, unit_price, subtotal)
                VALUES (?, ?, ?, ?, ?, ?, ?)""").params(invoice, ordinal, from, to, quantity, price, subtotal).update();
    }

    private static ApiException error(HttpStatus status, String code, String message) {
        return new ApiException(status, code, message);
    }
}
