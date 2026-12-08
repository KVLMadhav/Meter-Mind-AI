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
}
