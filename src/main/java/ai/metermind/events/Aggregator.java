package ai.metermind.events;

import ai.metermind.billing.UsageService.Envelope;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.backoff.FixedBackOff;
import tools.jackson.databind.ObjectMapper;

/** At-least-once delivery plus idempotent processing. Not exactly-once across Kafka and PostgreSQL. */
@Service
public class Aggregator {
    /** Configurable so that tests never read the running application's messages. */
    public static final String TOPIC_PROPERTY = "${metermind.topic:metermind.usage.v1}";
    public static final String CONSUMER = "usage-aggregator";

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final MeterRegistry metrics;

    Aggregator(JdbcClient db, TransactionTemplate tx, ObjectMapper json, MeterRegistry metrics) {
        this.db = db;
        this.tx = tx;
        this.json = json;
        this.metrics = metrics;
    }

    @KafkaListener(topics = TOPIC_PROPERTY)
    void onMessage(String payload) {
        try {
            var envelope = json.readValue(payload, Envelope.class);
            if (envelope.correlationId() != null) org.slf4j.MDC.put("correlationId", envelope.correlationId());
            apply(envelope);
        } catch (RuntimeException e) {
            metrics.counter("metermind.consumer.failures").increment();
            throw e;
        } finally {
            org.slf4j.MDC.remove("correlationId");
        }
    }

    /** The processed marker and the total change in one transaction. Returns false for a duplicate. */
    public boolean apply(Envelope e) {
        boolean applied = tx.execute(status -> {
            // The ledger, not the message, is the source of the tenant, quantity and period.
            int first = db.sql("""
                    INSERT INTO processed_events (consumer, usage_event_id) VALUES (?, ?)
                    ON CONFLICT DO NOTHING""").params(CONSUMER, e.usageEventId()).update();
            if (first == 0) return false;
            db.sql("""
                    INSERT INTO usage_aggregates AS a (tenant_id, customer_id, metric_id, period_start, quantity)
                    SELECT tenant_id, customer_id, metric_id, period_start, quantity FROM usage_events
                    WHERE id = ? AND NOT late
                    ON CONFLICT (tenant_id, customer_id, metric_id, period_start)
                    DO UPDATE SET quantity = a.quantity + excluded.quantity, revision = a.revision + 1, updated_at = now()""")
                    .param(e.usageEventId()).update();
            return true;
        });
        if (!applied) metrics.counter("metermind.consumer.duplicates").increment();
        return applied;
    }

    @Configuration
    static class KafkaSetup {
        @Bean
        NewTopic usageTopic(@Value(TOPIC_PROPERTY) String topic) { return TopicBuilder.name(topic).partitions(3).replicas(1).build(); }

        @Bean
        NewTopic deadLetterTopic(@Value(TOPIC_PROPERTY) String topic) { return TopicBuilder.name(topic + "-dlt").partitions(3).replicas(1).build(); }

        /** Three attempts, then the message goes to the dead-letter topic. */
        @Bean
        DefaultErrorHandler kafkaErrors(KafkaTemplate<Object, Object> template, @Value(TOPIC_PROPERTY) String topic) {
            return new DefaultErrorHandler(new DeadLetterPublishingRecoverer(template,
                    (record, e) -> new org.apache.kafka.common.TopicPartition(topic + "-dlt", record.partition())),
                    new FixedBackOff(1000, 2));
        }
    }
}
