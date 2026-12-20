package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

class Day2LedgerTest extends ApiTest {
    @Test
    void twelveThousandUnitsCost1040() throws Exception {
        var f = fixture();
        var quote = call("GET", "/api/plans/" + f.planId() + "/quote?quantity=12000", f.token(), null);
        assertThat(quote.body().path("total").decimalValue()).isEqualByComparingTo("1040.00");
    }

    @Test
    void identicalRetryReturnsOriginalAndChangedDataConflicts() throws Exception {
        var f = fixture();
        String event = UUID.randomUUID().toString();
        var first = submit(f, event, 5);
        var retry = submit(f, event, 5);
        assertThat(first.status()).isEqualTo(202);
        assertThat(retry.body().path("id")).isEqualTo(first.body().path("id"));
        assertThat(retry.body().path("duplicate").asBoolean()).isTrue();
        var conflict = submit(f, event, 6);
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.body().path("code").asString()).isEqualTo("EVENT_ID_CONFLICT");
        assertThat(count("SELECT count(*) FROM usage_events WHERE event_id = ?", event)).isOne();
    }

    @Test
    void concurrentRetriesStoreOneEvent() throws Exception {
        var f = fixture();
        String event = UUID.randomUUID().toString();
        var calls = IntStream.range(0, 12).mapToObj(i -> CompletableFuture.supplyAsync(() -> {
            try {
                return submit(f, event, 3).status();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        })).toList();
        assertThat(calls.stream().map(CompletableFuture::join)).containsOnly(202);
        assertThat(count("SELECT count(*) FROM usage_events WHERE event_id = ?", event)).isOne();
    }

    @Test
    void forcedFailureLeavesNeitherUsageNorOutbox() throws Exception {
        var f = fixture();
        String event = "fail-" + UUID.randomUUID();
        db.sql("""
                CREATE OR REPLACE FUNCTION test_fail_outbox() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN IF NEW.payload LIKE '%"externalEventId":"fail-%' THEN RAISE EXCEPTION 'forced'; END IF; RETURN NEW; END $$""").update();
        db.sql("CREATE TRIGGER test_fail BEFORE INSERT ON outbox_events FOR EACH ROW EXECUTE FUNCTION test_fail_outbox()").update();
        try {
            // The usage row is inserted first, then the outbox insert fails, so the whole transaction must roll back.
            assertThat(submit(f, event, 1).status()).isEqualTo(500);
            assertThat(count("SELECT count(*) FROM usage_events WHERE event_id = ?", event)).isZero();
            assertThat(count("SELECT count(*) FROM outbox_events WHERE payload LIKE ?", "%\"" + event + "\"%")).isZero();
        } finally {
            db.sql("DROP TRIGGER test_fail ON outbox_events").update();
        }
    }

    @Test
    void validation() throws Exception {
        var f = fixture();
        assertThat(submit(f, "z" + UUID.randomUUID(), 0).status()).isEqualTo(400);
        assertThat(submit(f, "n" + UUID.randomUUID(), -4).status()).isEqualTo(400);
        String early = usageBody(f, "e" + UUID.randomUUID(), 1)
                .replace(f.period().plusDays(2).toInstant().toString(), f.period().minusSeconds(1).toInstant().toString());
        assertThat(call("POST", "/api/usage-events", f.token(), early).body().path("code").asString())
                .isEqualTo("NO_ACTIVE_SUBSCRIPTION");
        String big = usageBody(f, "m" + UUID.randomUUID(), 1).replace("}", ",\"metadata\":{\"k\":\"" + "x".repeat(2100) + "\"}}");
        assertThat(call("POST", "/api/usage-events", f.token(), big).body().path("code").asString())
                .isEqualTo("METADATA_TOO_LARGE");
    }

    @Test
    void anotherTenantCannotUseOurCustomerOrPlan() throws Exception {
        var f = fixture();
        String globex = token("globex", "admin@globex.test");
        assertThat(call("POST", "/api/usage-events", globex, usageBody(f, "x" + UUID.randomUUID(), 1)).status())
                .isEqualTo(422);
        assertThat(call("POST", "/api/subscriptions", globex, "{\"customerId\":\"" + f.customerId()
                + "\",\"planVersionId\":\"" + f.planId() + "\",\"startsAt\":\"" + f.period().toInstant() + "\"}").status())
                .isEqualTo(404);
        assertThat(call("GET", "/api/plans/" + f.planId() + "/quote?quantity=1", globex, null).status()).isEqualTo(404);
    }

    @Test
    void planChangeTakesEffectAtTheNextMonth() throws Exception {
        var f = fixture();
        String sub = db.sql("SELECT id::text FROM subscriptions WHERE customer_id = ?::uuid").param(f.customerId())
                .query(String.class).single();
        var next = f.period().plusMonths(2).toInstant();
        String body = "{\"endsAt\":\"" + next + "\"}";
        assertThat(call("POST", "/api/subscriptions/" + sub + "/end", token("globex", "admin@globex.test"), body).status())
                .isEqualTo(404);
        assertThat(call("POST", "/api/subscriptions/" + sub + "/end", f.token(), body).status()).isEqualTo(204);
        created(f.token(), "/api/subscriptions", "{\"customerId\":\"" + f.customerId() + "\",\"planVersionId\":\""
                + f.planId() + "\",\"startsAt\":\"" + next + "\"}");
    }

    @Test
    void ledgerRowsCannotBeEdited() throws Exception {
        var f = fixture();
        String event = UUID.randomUUID().toString();
        submit(f, event, 1);
        assertThatThrownBy(() -> db.sql("UPDATE usage_events SET quantity = 9 WHERE event_id = ?").param(event).update())
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void twelveThousandUnitsInTheLedgerPriceTo1040WithEvidence() throws Exception {
        var f = fixture();
        // Three separate events that add up to the 12,000-unit workbook example.
        for (long quantity : new long[] {2000, 4000, 6000}) {
            assertThat(submit(f, UUID.randomUUID().toString(), quantity).status()).isEqualTo(202);
        }
        long ledger = count("SELECT coalesce(sum(quantity), 0) FROM usage_events WHERE customer_id = ?::uuid",
                f.customerId());
        assertThat(ledger).isEqualTo(12000);

        var quote = call("GET", "/api/plans/" + f.planId() + "/quote?quantity=" + ledger, f.token(), null).body();
        assertThat(quote.path("planVersionId").asString()).isEqualTo(f.planId());
        assertThat(quote.path("currency").asString()).isEqualTo("INR");
        assertThat(quote.path("roundingMode").asString()).isEqualTo("HALF_UP");
        assertThat(quote.path("moneyScale").asInt()).isEqualTo(2);
        var lines = quote.path("lines");
        assertThat(lines.size()).isEqualTo(3);
        assertThat(lines.get(0).path("quantity").asLong()).isEqualTo(1000);
        assertThat(lines.get(0).path("subtotal").decimalValue()).isEqualByComparingTo("0");
        assertThat(lines.get(1).path("quantity").asLong()).isEqualTo(9000);
        assertThat(lines.get(1).path("subtotal").decimalValue()).isEqualByComparingTo("900.00");
        assertThat(lines.get(2).path("quantity").asLong()).isEqualTo(2000);
        assertThat(lines.get(2).path("subtotal").decimalValue()).isEqualByComparingTo("140.00");
        assertThat(quote.path("total").decimalValue()).isEqualByComparingTo("1040.00");
    }

    @Test
    void planCanBeReadWithItsTiersOnlyByItsOwnTenant() throws Exception {
        var f = fixture();
        var plan = call("GET", "/api/plans/" + f.planId(), f.token(), null);
        assertThat(plan.status()).isEqualTo(200);
        assertThat(plan.body().path("currency").asString()).isEqualTo("INR");
        assertThat(plan.body().path("tiers").size()).isEqualTo(3);
        assertThat(call("GET", "/api/plans/" + f.planId(), token("globex", "admin@globex.test"), null).status())
                .isEqualTo(404);
    }

    @Test
    void correlationIdIsNotPartOfTheBusinessHash() throws Exception {
        var f = fixture();
        String event = UUID.randomUUID().toString();
        var first = call("POST", "/api/usage-events", f.token(), usageBody(f, event, 7), "first-attempt");
        var retry = call("POST", "/api/usage-events", f.token(), usageBody(f, event, 7), "second-attempt");
        assertThat(first.status()).isEqualTo(202);
        assertThat(retry.status()).isEqualTo(202);
        assertThat(retry.body().path("duplicate").asBoolean()).isTrue();
        assertThat(retry.body().path("id")).isEqualTo(first.body().path("id"));
    }

    @Test
    void timestampsAndEventIdsAreChecked() throws Exception {
        var f = fixture();
        String original = f.period().plusDays(2).toInstant().toString();
        String future = usageBody(f, "f" + UUID.randomUUID(), 1)
                .replace(original, Instant.now().plus(1, ChronoUnit.HOURS).toString());
        assertThat(call("POST", "/api/usage-events", f.token(), future).body().path("code").asString())
                .isEqualTo("TIMESTAMP_OUT_OF_RANGE");
        String ancient = usageBody(f, "a" + UUID.randomUUID(), 1)
                .replace(original, Instant.now().minus(200, ChronoUnit.DAYS).toString());
        assertThat(call("POST", "/api/usage-events", f.token(), ancient).body().path("code").asString())
                .isEqualTo("TIMESTAMP_OUT_OF_RANGE");
        assertThat(submit(f, "has spaces in it", 1).status()).isEqualTo(400);
        assertThat(submit(f, "x".repeat(101), 1).status()).isEqualTo(400);
    }

    @Test
    void inactiveMetricAcceptsNoNewUsage() throws Exception {
        var f = fixture();
        String path = "/api/metrics/" + f.metricId() + "/deactivate";
        assertThat(call("POST", path, token("acme", "viewer@acme.test"), null).status()).isEqualTo(403);
        assertThat(call("POST", path, token("globex", "admin@globex.test"), null).status()).isEqualTo(404);
        assertThat(call("POST", path, f.token(), null).status()).isEqualTo(204);

        var rejected = submit(f, UUID.randomUUID().toString(), 1);
        assertThat(rejected.status()).isEqualTo(422);
        assertThat(rejected.body().path("code").asString()).isEqualTo("METRIC_INACTIVE");
    }

    @Test
    void subscriptionsNeedMonthBoundariesAndOurOwnCustomer() throws Exception {
        var f = fixture();
        String midMonth = f.period().plusDays(3).toInstant().toString();
        var notBoundary = call("POST", "/api/subscriptions", f.token(), "{\"customerId\":\"" + f.customerId()
                + "\",\"planVersionId\":\"" + f.planId() + "\",\"startsAt\":\"" + midMonth + "\"}");
        assertThat(notBoundary.status()).isEqualTo(400);
        assertThat(notBoundary.body().path("code").asString()).isEqualTo("NOT_BILLING_BOUNDARY");

        // Globex uses its own plan but points at Acme's customer. It must look like a missing customer.
        String globex = token("globex", "admin@globex.test");
        String unique = UUID.randomUUID().toString().substring(0, 8);
        String metric = created(globex, "/api/metrics", "{\"code\":\"g_" + unique + "\",\"unit\":\"request\"}");
        String plan = created(globex, "/api/plans", "{\"planCode\":\"g-" + unique + "\",\"version\":1,\"metricId\":\""
                + metric + "\",\"currency\":\"INR\",\"tiers\":[{\"unitPrice\":0.05}]}");
        var stolen = call("POST", "/api/subscriptions", globex, "{\"customerId\":\"" + f.customerId()
                + "\",\"planVersionId\":\"" + plan + "\",\"startsAt\":\"" + f.period().toInstant() + "\"}");
        assertThat(stolen.status()).isEqualTo(404);
        assertThat(stolen.body().path("message").asString()).isEqualTo("Customer not found");
    }
}
