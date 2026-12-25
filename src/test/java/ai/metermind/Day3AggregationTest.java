package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.metermind.billing.UsageService.Envelope;
import ai.metermind.events.Aggregator;
import ai.metermind.events.OutboxRelay;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;

class Day3AggregationTest extends ApiTest {
    @Autowired Aggregator aggregator;
    @Autowired KafkaTemplate<Object, Object> kafka;

    long total(Fixture f) {
        return count("SELECT coalesce(sum(quantity), 0) FROM usage_aggregates WHERE customer_id = ?::uuid", f.customerId());
    }

    String payload(String eventId) {
        return db.sql("SELECT o.payload FROM outbox_events o JOIN usage_events u ON u.id = o.usage_event_id WHERE u.event_id = ?")
                .param(eventId).query(String.class).single();
    }

    @Test
    void sumsQuantitiesThroughKafkaAndIgnoresRedelivery() throws Exception {
        var f = fixture();
        String a = "a-" + UUID.randomUUID();
        submit(f, a, 7);
        submit(f, "b-" + UUID.randomUUID(), 5);
        await("aggregate 12", () -> total(f) == 12);

        kafka.send("metermind.usage.test", "k", payload(a)).get();
        String after = "c-" + UUID.randomUUID();
        submit(f, after, 1);
        await("aggregate 13", () -> total(f) >= 13);
        Thread.sleep(1000);
        assertThat(total(f)).isEqualTo(13);
        assertThat(aggregator.apply(json.readValue(payload(a), Envelope.class))).isFalse();
    }

    @Test
    void failedUpdateRollsBackTheProcessedMarker() throws Exception {
        var f = fixture();
        db.sql("""
                CREATE OR REPLACE FUNCTION test_fail_agg() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN IF NEW.quantity = 999983 THEN RAISE EXCEPTION 'forced'; END IF; RETURN NEW; END $$""").update();
        db.sql("CREATE TRIGGER test_fail BEFORE INSERT OR UPDATE ON usage_aggregates FOR EACH ROW EXECUTE FUNCTION test_fail_agg()").update();
        String event = "r-" + UUID.randomUUID();
        try {
            submit(f, event, 999983);
            var envelope = json.readValue(payload(event), Envelope.class);
            assertThatThrownBy(() -> aggregator.apply(envelope)).isInstanceOf(RuntimeException.class);
            assertThat(count("SELECT count(*) FROM processed_events WHERE usage_event_id = ?", envelope.usageEventId())).isZero();
        } finally {
            db.sql("DROP TRIGGER test_fail ON usage_aggregates").update();
        }
        // Wait out the consumer's retries, then replay.
        Thread.sleep(4000);
        call("POST", "/api/processing/replay", f.token(), null);
        await("replayed", () -> total(f) == 999983);
    }

    @Test
    void unreachableBrokerRetriesThenMarksDeadAndExpiredLeaseIsRecovered() throws Exception {
        var f = fixture();
        String event = "d-" + UUID.randomUUID();
        // Park the row with another owner's expired lease and one attempt left.
        db.sql("CREATE OR REPLACE FUNCTION test_park() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "IF NEW.payload LIKE '%\"externalEventId\":\"d-%' THEN NEW.next_attempt_at := now() + interval '1 hour'; END IF; "
                + "RETURN NEW; END $$").update();
        db.sql("CREATE TRIGGER test_park BEFORE INSERT ON outbox_events FOR EACH ROW EXECUTE FUNCTION test_park()").update();
        try {
            submit(f, event, 2);
        } finally {
            db.sql("DROP TRIGGER test_park ON outbox_events").update();
        }
        var broken = new KafkaTemplate<Object, Object>(new DefaultKafkaProducerFactory<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "127.0.0.1:1", ProducerConfig.MAX_BLOCK_MS_CONFIG, 500,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class)));
        var relay = new OutboxRelay(db, broken, new SimpleMeterRegistry(), "metermind.usage.test");
        String where = " WHERE usage_event_id = (SELECT id FROM usage_events WHERE event_id = ?)";
        // Hold a row lock-free window: make it due only for the broken relay by running it in a transaction.
        db.sql("UPDATE outbox_events SET attempts = 4, claim_owner = 'dead-instance', claim_expires_at = now() - interval '1 second'"
                + where).param(event).update();
        tx.executeWithoutResult(s -> {
            db.sql("UPDATE outbox_events SET next_attempt_at = now() - interval '1 day'" + where).param(event).update();
            relay.runOnce();
        });
        assertThat(db.sql("SELECT status FROM outbox_events" + where).param(event).query(String.class).single())
                .isEqualTo("DEAD");
        assertThat(call("GET", "/api/processing", f.token(), null).body().path("dead").asInt()).isPositive();
        call("POST", "/api/processing/replay", f.token(), null);
        await("recovered", () -> total(f) == 2);
    }

    @Autowired org.springframework.transaction.support.TransactionTemplate tx;

    @Test
    void otherTenantSeesNoAggregate() throws Exception {
        var f = fixture();
        submit(f, "t-" + UUID.randomUUID(), 4);
        await("aggregate", () -> total(f) == 4);
        var seen = call("GET", "/api/aggregates", token("globex", "admin@globex.test"), null);
        assertThat(seen.body().toString()).doesNotContain(f.customerId());
    }

    @Test
    void periodIsNotReadyWhileAnEventIsStillWaiting() throws Exception {
        var f = fixture();
        String event = "p-" + UUID.randomUUID();
        String where = " WHERE usage_event_id = (SELECT id FROM usage_events WHERE event_id = ?)";
        // Park the outbox row an hour in the future so the relay leaves it alone for now.
        db.sql("CREATE OR REPLACE FUNCTION test_park_p() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "IF NEW.payload LIKE '%\"externalEventId\":\"p-%' THEN NEW.next_attempt_at := now() + interval '1 hour'; END IF; "
                + "RETURN NEW; END $$").update();
        db.sql("CREATE TRIGGER test_park_p BEFORE INSERT ON outbox_events FOR EACH ROW EXECUTE FUNCTION test_park_p()").update();
        try {
            submit(f, event, 9);
        } finally {
            db.sql("DROP TRIGGER test_park_p ON outbox_events").update();
        }
        String path = "/api/processing/period?customerId=" + f.customerId() + "&metricId=" + f.metricId()
                + "&periodStart=" + f.period().toLocalDate();
        var waiting = call("GET", path, f.token(), null).body();
        assertThat(waiting.path("ready").asBoolean()).isFalse();
        assertThat(waiting.path("waiting").asLong()).isEqualTo(1);
        assertThat(waiting.path("ledgerQuantity").asLong()).isEqualTo(9);
        assertThat(waiting.path("aggregateQuantity").asLong()).isZero();

        // Release the row; once the aggregate catches up, the period becomes ready.
        db.sql("UPDATE outbox_events SET next_attempt_at = now()" + where).param(event).update();
        await("period ready", () -> {
            try {
                return call("GET", path, f.token(), null).body().path("ready").asBoolean();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(call("GET", path, f.token(), null).body().path("aggregateQuantity").asLong()).isEqualTo(9);
        assertThat(call("GET", path, token("globex", "admin@globex.test"), null).body().path("events").asLong()).isZero();
    }

    @Test
    void twoRelaysRunningTogetherClaimEachRowOnce() throws Exception {
        var f = fixture();
        String prefix = "two-" + UUID.randomUUID().toString().substring(0, 8) + "-";
        db.sql("CREATE OR REPLACE FUNCTION test_park_two() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "IF NEW.payload LIKE '%\"externalEventId\":\"two-%' THEN NEW.next_attempt_at := now() + interval '1 hour'; END IF; "
                + "RETURN NEW; END $$").update();
        db.sql("CREATE TRIGGER test_park_two BEFORE INSERT ON outbox_events FOR EACH ROW EXECUTE FUNCTION test_park_two()").update();
        try {
            for (int i = 1; i <= 30; i++) submit(f, prefix + i, i);
        } finally {
            db.sql("DROP TRIGGER test_park_two ON outbox_events").update();
        }
        String mine = " FROM outbox_events o JOIN usage_events u ON u.id = o.usage_event_id WHERE u.event_id LIKE ?";
        db.sql("UPDATE outbox_events SET next_attempt_at = now() "
                + "WHERE usage_event_id IN (SELECT id FROM usage_events WHERE event_id LIKE ?)")
                .param(prefix + "%").update();

        // Two more relays next to the application's own one, like three instances of the service.
        var first = new OutboxRelay(db, kafka, new SimpleMeterRegistry(), "metermind.usage.test");
        var second = new OutboxRelay(db, kafka, new SimpleMeterRegistry(), "metermind.usage.test");
        var a = java.util.concurrent.CompletableFuture.runAsync(() -> { for (int i = 0; i < 3; i++) first.runOnce(); });
        var b = java.util.concurrent.CompletableFuture.runAsync(() -> { for (int i = 0; i < 3; i++) second.runOnce(); });
        a.join();
        b.join();

        await("all published", () -> count("SELECT count(*)" + mine + " AND o.status = 'PUBLISHED'", prefix + "%") == 30);
        // A row claimed twice would show 2 attempts.
        assertThat(count("SELECT max(o.attempts)" + mine, prefix + "%")).isEqualTo(1);
        await("aggregate 465", () -> total(f) == 465);   // 1 + 2 + ... + 30
    }

    /** Stores usage whose outbox rows are not due for an hour, so only the test decides who publishes them. */
    String parked(Fixture f, int events) throws Exception {
        String prefix = "batch-" + UUID.randomUUID().toString().substring(0, 8) + "-";
        db.sql("CREATE OR REPLACE FUNCTION test_park_batch() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "IF NEW.payload LIKE '%\"externalEventId\":\"batch-%' THEN NEW.next_attempt_at := now() + interval '1 hour'; END IF; "
                + "RETURN NEW; END $$").update();
        db.sql("CREATE TRIGGER test_park_batch BEFORE INSERT ON outbox_events FOR EACH ROW EXECUTE FUNCTION test_park_batch()").update();
        try {
            for (int i = 0; i < events; i++) assertThat(submit(f, prefix + i, 1).status()).isEqualTo(202);
        } finally {
            db.sql("DROP TRIGGER test_park_batch ON outbox_events").update();
        }
        return prefix;
    }

    static final String BATCH_ROWS = " WHERE usage_event_id IN (SELECT id FROM usage_events WHERE event_id LIKE ?)";

    @Test
    void oneRunPublishesABacklogOfSeveralBatches() throws Exception {
        var f = fixture();
        String prefix = parked(f, 450);
        var relay = new OutboxRelay(db, kafka, new SimpleMeterRegistry(), "metermind.usage.test");
        // In one transaction, so the application's own relay cannot see the rows and help.
        tx.executeWithoutResult(s -> {
            db.sql("UPDATE outbox_events SET next_attempt_at = now() - interval '1 day'" + BATCH_ROWS).param(prefix + "%").update();
            relay.runOnce();
            assertThat(count("SELECT count(*) FROM outbox_events" + BATCH_ROWS + " AND status = 'PUBLISHED'", prefix + "%"))
                    .isEqualTo(450);
        });
        await("aggregate 450", () -> total(f) == 450);
    }

    @Test
    void anUnreachableBrokerCostsOneRowAnAttemptNotTheWholeBatch() throws Exception {
        var f = fixture();
        String prefix = parked(f, 5);
        var broken = new KafkaTemplate<Object, Object>(new DefaultKafkaProducerFactory<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "127.0.0.1:1", ProducerConfig.MAX_BLOCK_MS_CONFIG, 500,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class)));
        var relay = new OutboxRelay(db, broken, new SimpleMeterRegistry(), "metermind.usage.test");
        tx.executeWithoutResult(s -> {
            db.sql("UPDATE outbox_events SET next_attempt_at = now() - interval '1 day'" + BATCH_ROWS).param(prefix + "%").update();
            relay.runOnce();
            assertThat(count("SELECT sum(attempts) FROM outbox_events" + BATCH_ROWS, prefix + "%")).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM outbox_events" + BATCH_ROWS + " AND claim_owner IS NULL AND status = 'PENDING'",
                    prefix + "%")).isEqualTo(5);
            db.sql("UPDATE outbox_events SET next_attempt_at = now()" + BATCH_ROWS).param(prefix + "%").update();
        });
        await("aggregate 5", () -> total(f) == 5);
    }

    @Test
    void operationalMetricsAreExposed() throws Exception {
        var response = http.send(java.net.http.HttpRequest.newBuilder(uri("/actuator/prometheus")).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("metermind_outbox_pending", "metermind_outbox_oldest_pending_seconds",
                "metermind_outbox_dead", "metermind_processing_lag_seconds", "metermind_processing_unprocessed");
        // No tenant or customer IDs as labels.
        assertThat(response.body()).doesNotContain("tenant_id=", "customer_id=");
    }
}
