package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
            assertThat(submit(f, event, 1).status()).isEqualTo(500);
            assertThat(count("SELECT count(*) FROM usage_events WHERE event_id = ?", event)).isZero();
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
}
