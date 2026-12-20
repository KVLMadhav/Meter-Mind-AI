package ai.metermind.events;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Publishes committed outbox rows. A crash after Kafka acknowledges but before the row is marked
 * published causes a second publish, which the consumer ignores.
 */
@Component
public class OutboxRelay {
    static final int MAX_ATTEMPTS = 5;

    private record Claimed(UUID id, String key, String payload, int attempts) {}

    private final JdbcClient db;
    private final KafkaTemplate<Object, Object> kafka;
    private final MeterRegistry metrics;
    private final String owner = UUID.randomUUID().toString();
    private final String topic;

    public OutboxRelay(JdbcClient db, KafkaTemplate<Object, Object> kafka, MeterRegistry metrics,
            @org.springframework.beans.factory.annotation.Value(Aggregator.TOPIC_PROPERTY) String topic) {
        this.topic = topic;
        this.db = db;
        this.kafka = kafka;
        this.metrics = metrics;
        Gauge.builder("metermind.outbox.pending", this, r -> r.number("SELECT count(*) FROM outbox_events WHERE status = 'PENDING'"))
                .register(metrics);
        Gauge.builder("metermind.outbox.dead", this, r -> r.number("SELECT count(*) FROM outbox_events WHERE status = 'DEAD'"))
                .register(metrics);
        Gauge.builder("metermind.outbox.oldest.pending.seconds", this, r -> r.number(
                "SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0) FROM outbox_events WHERE status = 'PENDING'"))
                .register(metrics);
        Gauge.builder("metermind.processing.unprocessed", this, r -> r.number(
                "SELECT count(*) FROM usage_events u WHERE NOT EXISTS (SELECT 1 FROM processed_events p WHERE p.usage_event_id = u.id)"))
                .register(metrics);
        // Processing lag: how long the oldest accepted usage event has been waiting to reach the aggregate.
        Gauge.builder("metermind.processing.lag.seconds", this, r -> r.number("""
                SELECT coalesce(extract(epoch FROM now() - min(u.received_at)), 0) FROM usage_events u
                WHERE NOT u.late AND NOT EXISTS (SELECT 1 FROM processed_events p WHERE p.usage_event_id = u.id)"""))
                .register(metrics);
    }

    private double number(String sql) {
        return db.sql(sql).query(Double.class).single();
    }

    @Scheduled(fixedDelayString = "${metermind.relay-delay-ms:300}")
    public void runOnce() {
        // The lease lets another instance take over if this one dies.
        List<Claimed> batch = db.sql("""
                UPDATE outbox_events SET claim_owner = ?, claim_expires_at = now() + interval '30 seconds',
                    attempts = attempts + 1
                WHERE id IN (SELECT id FROM outbox_events WHERE status = 'PENDING' AND next_attempt_at <= now()
                             AND (claim_expires_at IS NULL OR claim_expires_at < now())
                             ORDER BY next_attempt_at LIMIT 20 FOR UPDATE SKIP LOCKED)
                RETURNING id, message_key, payload, attempts""")
                .param(owner)
                .query((rs, n) -> new Claimed(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getInt(4)))
                .list();
        batch.forEach(this::publish);
    }

    private void publish(Claimed row) {
        try {
            kafka.send(topic, row.key(), row.payload()).get(12, TimeUnit.SECONDS);
            db.sql("""
                    UPDATE outbox_events SET status = 'PUBLISHED', published_at = now(), claim_owner = NULL,
                        claim_expires_at = NULL, last_error = NULL WHERE id = ? AND claim_owner = ?""")
                    .params(row.id(), owner).update();
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            metrics.counter("metermind.outbox.publish.failures").increment();
            LoggerFactory.getLogger(getClass()).warn("Publish failed for outbox {}: {}", row.id(), e.getClass().getSimpleName());
            db.sql("""
                    UPDATE outbox_events SET status = ?, last_error = ?, claim_owner = NULL, claim_expires_at = NULL,
                        next_attempt_at = now() + make_interval(secs => ?) WHERE id = ? AND claim_owner = ?""")
                    .params(row.attempts() >= MAX_ATTEMPTS ? "DEAD" : "PENDING", e.getClass().getSimpleName(),
                            Math.pow(2, row.attempts()), row.id(), owner)
                    .update();
        }
    }
}
