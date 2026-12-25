package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.PessimisticLockingFailureException;

/** A finalized invoice never changes. A correction is a new, linked ADJUSTMENT invoice. */
class FinalizedInvoiceTest extends ApiTest {
    String finalized(Fixture f) throws Exception {
        submit(f, UUID.randomUUID().toString(), 12000);
        await("aggregation", () -> count("SELECT count(*) FROM usage_aggregates WHERE customer_id = ?::uuid", f.customerId()) == 1);
        String id = call("POST", "/api/invoices", f.token(), "{\"customerId\":\"" + f.customerId() + "\",\"metricId\":\""
                + f.metricId() + "\",\"periodStart\":\"" + f.period().toLocalDate() + "\"}").body().path("id").asString();
        act(f, id, "reconcile", null);
        assertThat(act(f, id, "finalize", null).status()).isEqualTo(200);
        return id;
    }

    Reply act(Fixture f, String invoice, String action, String body) throws Exception {
        return call("POST", "/api/invoices/" + invoice + "/" + action, f.token(), body);
    }

    /** Every column of the invoice and of all its lines, as text. */
    String everything(String id) {
        return db.sql("""
                SELECT i::text || (SELECT string_agg(l::text, ';' ORDER BY ordinal) FROM invoice_lines l WHERE l.invoice_id = i.id)
                FROM invoices i WHERE i.id = ?::uuid""").param(id).query(String.class).single();
    }

    @Test
    void theApiCannotChangeItAndLateUsageBecomesANewInvoice() throws Exception {
        var f = fixture();
        String id = finalized(f);
        String before = everything(id);

        assertThat(act(f, id, "reconcile", null).body().path("code").asString()).isEqualTo("ALREADY_FINALIZED");
        assertThat(act(f, id, "repair", "{\"reason\":\"try to change it\"}").body().path("code").asString())
                .isEqualTo("ALREADY_FINALIZED");
        assertThat(act(f, id, "finalize", null).status()).isEqualTo(200);   // repeating it is harmless
        assertThat(everything(id)).isEqualTo(before);

        // Usage arrives after the bill was issued, twice, and each time becomes its own linked document.
        for (long[] late : new long[][] {{100, 7}, {50, 3}}) {
            assertThat(submit(f, UUID.randomUUID().toString(), late[0]).body().path("late").asBoolean()).isTrue();
            var adjustment = act(f, id, "adjustments", null).body();
            assertThat(adjustment.path("kind").asString()).isEqualTo("ADJUSTMENT");
            assertThat(adjustment.path("state").asString()).isEqualTo("FINALIZED");
            assertThat(adjustment.path("adjustsInvoiceId").asString()).isEqualTo(id);
            assertThat(adjustment.path("quantity").asLong()).isEqualTo(late[0]);
        }
        assertThat(everything(id)).isEqualTo(before);
        // 1,040.00 + 100 x 0.07 + 50 x 0.07 = 1,050.50, the price of 12,150 units billed in one go.
        assertThat(db.sql("SELECT sum(total) FROM invoices WHERE customer_id = ?::uuid").param(f.customerId())
                .query(java.math.BigDecimal.class).single()).isEqualByComparingTo("1050.50");
    }

    @Test
    void theDatabaseRefusesEveryDirectChange() throws Exception {
        var f = fixture();
        String id = finalized(f);
        String before = everything(id);
        var columns = db.sql("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'invoices'""").query(String.class).list();
        assertThat(columns).contains("total", "quantity", "state", "tax_total").hasSizeGreaterThan(20);
        for (String column : columns) {
            refused("UPDATE invoices SET " + column + " = " + column + " WHERE id = '" + id + "'");
        }
        for (String statement : List.of(
                "DELETE FROM invoices WHERE id = '" + id + "'",
                "UPDATE invoice_lines SET subtotal = 0 WHERE invoice_id = '" + id + "'",
                "DELETE FROM invoice_lines WHERE invoice_id = '" + id + "'",
                "INSERT INTO invoice_lines (invoice_id, ordinal, from_unit, quantity, subtotal) VALUES ('" + id + "', 99, 1, 1, 1)",
                "TRUNCATE invoices CASCADE", "TRUNCATE invoice_lines", "TRUNCATE usage_events CASCADE",
                "TRUNCATE pricing_tiers", "TRUNCATE plan_versions CASCADE")) {
            refused(statement);
        }
        assertThat(everything(id)).isEqualTo(before);
    }

    void refused(String statement) {
        assertThatThrownBy(() -> {
            try {
                db.sql(statement).update();
            } catch (PessimisticLockingFailureException e) {
                // TRUNCATE locks many tables at once and can deadlock with a background job. Ask again.
                db.sql(statement).update();
            }
        }).as(statement).isInstanceOf(DataAccessException.class).hasMessageContaining("immutable");
    }
}
