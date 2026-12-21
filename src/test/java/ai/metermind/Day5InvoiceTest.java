package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

class Day5InvoiceTest extends ApiTest {
    Fixture usage12000() throws Exception {
        var f = fixture();
        for (long quantity : new long[] {5000, 5000, 2000}) {
            assertThat(submit(f, UUID.randomUUID().toString(), quantity).status()).isEqualTo(202);
        }
        await("aggregation", () -> count("SELECT coalesce(sum(quantity), 0) FROM usage_aggregates WHERE customer_id = ?::uuid",
                f.customerId()) == 12000);
        return f;
    }

    String draftBody(Fixture f) {
        return "{\"customerId\":\"" + f.customerId() + "\",\"metricId\":\"" + f.metricId() + "\",\"periodStart\":\""
                + f.period().toLocalDate() + "\"}";
    }

    String draft(Fixture f) throws Exception {
        var reply = call("POST", "/api/invoices", f.token(), draftBody(f));
        assertThat(reply.status()).as("" + reply.body()).isEqualTo(200);
        assertThat(reply.body().path("total").decimalValue()).isEqualByComparingTo("1040.00");
        return reply.body().path("id").asString();
    }

    Reply act(Fixture f, String invoice, String action) throws Exception {
        return call("POST", "/api/invoices/" + invoice + "/" + action, f.token(), null);
    }

    @Test
    void mismatchBlocksThenRepairAllowsExactlyOneImmutableInvoice() throws Exception {
        var f = usage12000();
        String id = draft(f);
        assertThat(draft(f)).isEqualTo(id);

        // Deliberate test corruption.
        db.sql("UPDATE usage_aggregates SET quantity = 11950, revision = revision + 1 WHERE customer_id = ?::uuid")
                .param(f.customerId()).update();
        assertThat(act(f, id, "reconcile").body().path("outcome").asString()).isEqualTo("BLOCKED");
        assertThat(act(f, id, "finalize").body().path("code").asString()).isEqualTo("INVOICE_BLOCKED");

        var preview = call("GET", "/api/invoices/" + id + "/repair-preview", f.token(), null);
        assertThat(preview.body().path("difference").asLong()).isEqualTo(50);
        assertThat(call("POST", "/api/invoices/" + id + "/repair", f.token(), "{\"reason\":\"test mismatch\"}").status())
                .isEqualTo(200);
        assertThat(act(f, id, "finalize").body().path("code").asString()).isEqualTo("NOT_RECONCILED");
        assertThat(act(f, id, "reconcile").body().path("outcome").asString()).isEqualTo("PASS");

        var results = Day4QuotaTest.parallel(8, i -> () -> act(f, id, "finalize").status());
        assertThat(results).containsOnly(200);
        assertThat(count("SELECT count(*) FROM invoices WHERE customer_id = ?::uuid", f.customerId())).isOne();

        assertThatThrownBy(() -> db.sql("UPDATE invoices SET total = 1 WHERE id = ?::uuid").param(id).update())
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> db.sql("UPDATE invoice_lines SET subtotal = 1 WHERE invoice_id = ?::uuid").param(id).update())
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> db.sql("DELETE FROM invoices WHERE id = ?::uuid").param(id).update())
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void passBecomesStaleWhenEvidenceChanges() throws Exception {
        var f = usage12000();
        String id = draft(f);
        act(f, id, "reconcile");
        db.sql("UPDATE usage_aggregates SET revision = revision + 1 WHERE customer_id = ?::uuid").param(f.customerId()).update();
        assertThat(act(f, id, "finalize").body().path("code").asString()).isEqualTo("STALE_RECONCILIATION");
        assertThat(act(f, id, "finalize").body().path("code").asString()).isEqualTo("NOT_RECONCILED");
    }

    @Test
    void lateUsageBecomesALinkedAdjustment() throws Exception {
        var f = usage12000();
        String id = draft(f);
        var late = submit(f, UUID.randomUUID().toString(), 100);
        assertThat(late.body().path("late").asBoolean()).isTrue();
        act(f, id, "reconcile");
        assertThat(act(f, id, "finalize").status()).isEqualTo(200);

        var adjustment = act(f, id, "adjustments");
        assertThat(adjustment.body().path("total").decimalValue()).isEqualByComparingTo("7.00");
        assertThat(adjustment.body().path("adjustsInvoiceId").asString()).isEqualTo(id);
        assertThat(adjustment.body().path("quantity").asLong()).isEqualTo(100);
        assertThat(adjustment.body().path("roundingMode").asString()).isEqualTo("HALF_UP");
        assertThat(adjustment.body().path("ledgerEventCount").asLong()).isEqualTo(4);
        assertThat(act(f, id, "adjustments").body().path("code").asString()).isEqualTo("NOTHING_TO_ADJUST");
        assertThat(call("GET", "/api/invoices/" + id, f.token(), null).body().path("invoice").path("total").decimalValue())
                .isEqualByComparingTo("1040.00");
    }

    @Test
    void viewerAndOtherTenantCannotAct() throws Exception {
        var f = usage12000();
        String id = draft(f);
        act(f, id, "reconcile");
        assertThat(call("POST", "/api/invoices/" + id + "/finalize", token("acme", "viewer@acme.test"), null).status())
                .isEqualTo(403);
        String globex = token("globex", "admin@globex.test");
        for (String action : new String[] {"finalize", "reconcile", "adjustments"}) {
            assertThat(call("POST", "/api/invoices/" + id + "/" + action, globex, null).status()).isEqualTo(404);
        }
        assertThat(call("GET", "/api/invoices/" + id, globex, null).status()).isEqualTo(404);
        assertThat(call("POST", "/api/invoices", globex, draftBody(f)).status()).isEqualTo(404);
    }

    @Test
    void draftKeepsTheWholeCalculationAndRebuildsTheSame() throws Exception {
        var f = usage12000();
        String id = draft(f);
        var detail = call("GET", "/api/invoices/" + id, f.token(), null).body();
        var invoice = detail.path("invoice");
        assertThat(invoice.path("currency").asString()).isEqualTo("INR");
        assertThat(invoice.path("unit").asString()).isEqualTo("request");
        assertThat(invoice.path("moneyScale").asInt()).isEqualTo(2);
        assertThat(invoice.path("rateScale").asInt()).isEqualTo(6);
        assertThat(invoice.path("roundingMode").asString()).isEqualTo("HALF_UP");
        assertThat(invoice.path("roundingPoint").asString()).isEqualTo("INVOICE_TOTAL");
        assertThat(invoice.path("taxTotal").decimalValue()).isEqualByComparingTo("0");
        assertThat(invoice.path("ledgerEventCount").asLong()).isEqualTo(3);
        assertThat(invoice.path("sourceAggregateRevision").asLong()).isEqualTo(3);
        assertThat(invoice.path("planVersionId").asString()).isEqualTo(f.planId());

        // 1,000 free + 9,000 x 0.10 + 2,000 x 0.07 = 1,040.00
        var lines = detail.path("lines");
        assertThat(lines.size()).isEqualTo(3);
        assertThat(lines.get(0).path("quantity").asLong()).isEqualTo(1000);
        assertThat(lines.get(0).path("subtotal").decimalValue()).isEqualByComparingTo("0");
        assertThat(lines.get(1).path("fromUnit").asLong()).isEqualTo(1001);
        assertThat(lines.get(1).path("toUnit").asLong()).isEqualTo(10000);
        assertThat(lines.get(1).path("quantity").asLong()).isEqualTo(9000);
        assertThat(lines.get(1).path("unitPrice").decimalValue()).isEqualByComparingTo("0.10");
        assertThat(lines.get(1).path("subtotal").decimalValue()).isEqualByComparingTo("900");
        assertThat(lines.get(2).path("quantity").asLong()).isEqualTo(2000);
        assertThat(lines.get(2).path("unitPrice").decimalValue()).isEqualByComparingTo("0.07");
        assertThat(lines.get(2).path("subtotal").decimalValue()).isEqualByComparingTo("140");

        // Rebuilding from the same evidence gives the same total and the same lines.
        var run = act(f, id, "reconcile").body();
        assertThat(run.path("outcome").asString()).isEqualTo("PASS");
        assertThat(finding(run, "PRICE_RECALCULATION").path("outcome").asString()).isEqualTo("PASS");
        assertThat(finding(run, "LINE_RECALCULATION").path("outcome").asString()).isEqualTo("PASS");
        assertThat(finding(run, "QUOTA_SETTLEMENT").path("outcome").asString()).isEqualTo("NOT_COMPARABLE");
        assertThat(finding(run, "LIVE_REDIS_COUNTER").path("outcome").asString()).isEqualTo("NOT_COMPARABLE");
        assertThat(count("SELECT ledger_event_count FROM reconciliation_runs WHERE invoice_id = ?::uuid", id)).isEqualTo(3);
    }

    tools.jackson.databind.JsonNode finding(tools.jackson.databind.JsonNode run, String check) {
        for (var f : run.path("findings")) {
            if (f.path("check").asString().equals(check)) return f;
        }
        throw new AssertionError("no finding " + check + " in " + run);
    }

    @Test
    void periodCannotCloseWhileUsageIsStillBeingProcessed() throws Exception {
        var f = fixture();
        db.sql("CREATE OR REPLACE FUNCTION test_park_inv() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "IF NEW.payload LIKE '%\"externalEventId\":\"inv-%' THEN NEW.next_attempt_at := now() + interval '1 hour'; END IF; "
                + "RETURN NEW; END $$").update();
        db.sql("CREATE TRIGGER test_park_inv BEFORE INSERT ON outbox_events FOR EACH ROW EXECUTE FUNCTION test_park_inv()").update();
        String event = "inv-" + UUID.randomUUID();
        try {
            submit(f, event, 12000);
        } finally {
            db.sql("DROP TRIGGER test_park_inv ON outbox_events").update();
        }
        var refused = call("POST", "/api/invoices", f.token(), draftBody(f));
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.body().path("code").asString()).isEqualTo("PROCESSING_INCOMPLETE");
        assertThat(count("SELECT count(*) FROM invoices WHERE customer_id = ?::uuid", f.customerId())).isZero();

        db.sql("UPDATE outbox_events SET next_attempt_at = now() "
                + "WHERE usage_event_id = (SELECT id FROM usage_events WHERE event_id = ?)").param(event).update();
        await("aggregation", () -> count("SELECT coalesce(sum(quantity), 0) FROM usage_aggregates WHERE customer_id = ?::uuid",
                f.customerId()) == 12000);
        draft(f);
    }

    @Test
    void concurrentDraftsCreateOneOriginalInvoice() throws Exception {
        var f = usage12000();
        var ids = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        var results = Day4QuotaTest.parallel(8, i -> () -> {
            var reply = call("POST", "/api/invoices", f.token(), draftBody(f));
            ids.add(reply.body().path("id").asString());
            return reply.status();
        });
        assertThat(results).containsOnly(200);
        assertThat(ids.stream().distinct().count()).isOne();
        assertThat(count("SELECT count(*) FROM invoices WHERE customer_id = ?::uuid AND kind = 'ORIGINAL'", f.customerId()))
                .isOne();
    }

    @Test
    void usageArrivingDuringClosureIsEitherBilledOrLateNeverLost() throws Exception {
        var f = fixture();
        // 30 events of 1 to 30 units arrive spread over about 3 seconds while we keep trying to close the period.
        var delays = new java.util.Random(7).ints(30, 0, 3000).toArray();
        var submissions = java.util.concurrent.CompletableFuture.supplyAsync(() -> Day4QuotaTest.parallel(30, i -> () -> {
            Thread.sleep(delays[i]);
            return submit(f, "close-" + UUID.randomUUID(), i + 1).status();
        }));
        Thread.sleep(1500);   // start closing while about half of the events have arrived
        Reply drafted = null;
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            drafted = call("POST", "/api/invoices", f.token(), draftBody(f));
            if (drafted.status() == 200) break;
            assertThat(drafted.body().path("code").asString()).isEqualTo("PROCESSING_INCOMPLETE");
            Thread.sleep(200);
        }
        assertThat(drafted.status()).isEqualTo(200);
        assertThat(submissions.join()).containsOnly(202);

        long billed = drafted.body().path("quantity").asLong();
        long onTime = count("SELECT coalesce(sum(quantity), 0) FROM usage_events WHERE customer_id = ?::uuid AND NOT late",
                f.customerId());
        long late = count("SELECT coalesce(sum(quantity), 0) FROM usage_events WHERE customer_id = ?::uuid AND late",
                f.customerId());
        // Every unit of 1 + 2 + ... + 30 = 465 is either on this invoice or kept as late usage for an adjustment.
        assertThat(billed).isEqualTo(onTime);
        assertThat(onTime + late).isEqualTo(465);
        assertThat(count("SELECT count(*) FROM usage_events WHERE customer_id = ?::uuid AND NOT late AND received_at > "
                + "(SELECT cutoff FROM invoices WHERE customer_id = ?::uuid)", f.customerId(), f.customerId())).isZero();
        System.out.println("Closure race: " + onTime + " units billed, " + late + " units late");
    }

    @Test
    void reservationUsageWithoutACommittedReservationBlocks() throws Exception {
        var f = usage12000();
        // Deliberate test corruption: 10 units of reservation usage that no committed reservation explains.
        UUID orphan = UUID.randomUUID();
        db.sql("""
                INSERT INTO usage_events (id, tenant_id, event_id, customer_id, metric_id, subscription_id, period_start,
                    quantity, occurred_at, late, payload_hash, metadata)
                SELECT ?, s.tenant_id, ?, s.customer_id, s.metric_id, s.id, ?, 10, ?, false, 'test', '{}'
                FROM subscriptions s WHERE s.customer_id = ?::uuid""")
                .params(orphan, "rsv:orphan-" + orphan, f.period().toLocalDate(), f.period().plusDays(3).toOffsetDateTime(),
                        f.customerId()).update();
        db.sql("INSERT INTO processed_events (consumer, usage_event_id) VALUES ('usage-aggregator', ?)").param(orphan).update();
        db.sql("UPDATE usage_aggregates SET quantity = quantity + 10, revision = revision + 1 WHERE customer_id = ?::uuid")
                .param(f.customerId()).update();

        var invoice = call("POST", "/api/invoices", f.token(), draftBody(f)).body();
        var run = act(f, invoice.path("id").asString(), "reconcile").body();
        assertThat(run.path("outcome").asString()).isEqualTo("BLOCKED");
        var quota = finding(run, "QUOTA_SETTLEMENT");
        assertThat(quota.path("outcome").asString()).isEqualTo("FAIL");
        assertThat(quota.path("expected").asString()).isEqualTo("0");
        assertThat(quota.path("actual").asString()).isEqualTo("10");
        assertThat(act(f, invoice.path("id").asString(), "finalize").body().path("code").asString()).isEqualTo("INVOICE_BLOCKED");
    }

    @Test
    void passBecomesStaleWhenTheInvoiceOrLedgerChanges() throws Exception {
        var f = usage12000();
        String id = draft(f);
        assertThat(act(f, id, "reconcile").body().path("outcome").asString()).isEqualTo("PASS");
        // Someone edits the draft behind the guard's back (test only): the PASS no longer describes this invoice.
        db.sql("UPDATE invoices SET revision = revision + 1 WHERE id = ?::uuid").param(id).update();
        assertThat(act(f, id, "finalize").body().path("code").asString()).isEqualTo("STALE_RECONCILIATION");

        assertThat(act(f, id, "reconcile").body().path("outcome").asString()).isEqualTo("PASS");
        // An eligible ledger row appears after the check (test only; real late usage is marked late).
        UUID extra = UUID.randomUUID();
        db.sql("""
                INSERT INTO usage_events (id, tenant_id, event_id, customer_id, metric_id, subscription_id, period_start,
                    quantity, occurred_at, late, payload_hash, metadata)
                SELECT ?, s.tenant_id, ?, s.customer_id, s.metric_id, s.id, ?, 1, ?, false, 'test', '{}'
                FROM subscriptions s WHERE s.customer_id = ?::uuid""")
                .params(extra, "sneaky-" + extra, f.period().toLocalDate(), f.period().plusDays(3).toOffsetDateTime(),
                        f.customerId()).update();
        assertThat(act(f, id, "finalize").body().path("code").asString()).isEqualTo("STALE_RECONCILIATION");
        assertThat(count("SELECT count(*) FROM invoices WHERE id = ?::uuid AND state = 'FINALIZED'", id)).isZero();
    }

    @Test
    void repairIsRecordedWithWhoWhyAndRevisions() throws Exception {
        var f = usage12000();
        String id = draft(f);
        db.sql("UPDATE usage_aggregates SET quantity = 11950, revision = revision + 1 WHERE customer_id = ?::uuid")
                .param(f.customerId()).update();
        assertThat(call("GET", "/api/invoices/" + id + "/repair-preview", token("acme", "viewer@acme.test"), null).status())
                .isEqualTo(403);
        assertThat(call("POST", "/api/invoices/" + id + "/repair", token("globex", "admin@globex.test"),
                "{\"reason\":\"x\"}").status()).isEqualTo(404);
        call("POST", "/api/invoices/" + id + "/repair", f.token(), "{\"reason\":\"aggregate lost 50 units\"}");

        var repair = call("GET", "/api/invoices/" + id, f.token(), null).body().path("repairs").get(0);
        assertThat(repair.path("requestedBy").asString()).isEqualTo("admin@acme.test");
        assertThat(repair.path("reason").asString()).isEqualTo("aggregate lost 50 units");
        assertThat(repair.path("before").asLong()).isEqualTo(11950);
        assertThat(repair.path("after").asLong()).isEqualTo(12000);
        assertThat(repair.path("afterRevision").asLong()).isEqualTo(repair.path("beforeRevision").asLong() + 1);
        assertThat(repair.path("result").asString()).isEqualTo("APPLIED");
        // The raw usage was not touched.
        assertThat(count("SELECT coalesce(sum(quantity), 0) FROM usage_events WHERE customer_id = ?::uuid", f.customerId()))
                .isEqualTo(12000);
    }
}
