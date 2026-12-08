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
}
