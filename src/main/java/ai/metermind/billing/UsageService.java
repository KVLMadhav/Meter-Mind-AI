package ai.metermind.billing;

import ai.metermind.security.Tokens;
import ai.metermind.web.ApiException;
import ai.metermind.web.CorrelationIdFilter;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class UsageService {
    public record Command(String eventId, UUID customerId, UUID metricId, long quantity, Instant occurredAt,
            Map<String, String> metadata) {}
    public record Accepted(UUID id, String eventId, String status, boolean duplicate, boolean late, Instant receivedAt) {}
    /** Versioned message published to Kafka. */
    public record Envelope(int schemaVersion, UUID envelopeId, String externalEventId, UUID usageEventId, UUID tenantId,
            UUID customerId, UUID metricId, LocalDate periodStart, long quantity, boolean late, Instant occurredAt,
            Instant receivedAt, String correlationId) {}

    private record Existing(UUID id, String hash, boolean late, Instant receivedAt) {}

    private final JdbcClient db;
    private final ObjectMapper json;

    UsageService(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    /** The usage row and its outbox row are saved together or not at all. */
    @Transactional
    public Accepted accept(UUID tenantId, Command cmd) {
        Instant occurred = cmd.occurredAt().truncatedTo(ChronoUnit.MICROS);
        var metadata = new TreeMap<>(cmd.metadata() == null ? Map.of() : cmd.metadata());
        String metadataJson = json.writeValueAsString(metadata);
        if (metadataJson.length() > 2048) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "METADATA_TOO_LARGE", "Metadata may be at most 2048 characters");
        }
        var business = new LinkedHashMap<String, Object>();
        business.put("customerId", cmd.customerId().toString());
        business.put("metricId", cmd.metricId().toString());
        business.put("quantity", cmd.quantity());
        business.put("occurredAt", occurred.toString());
        business.put("metadata", metadata);
        String hash = Tokens.hash(json.writeValueAsString(business));

        // A retry is answered before any time-based rule, so it keeps working after the window has passed.
        var earlier = find(tenantId, cmd.eventId());
        if (earlier != null) return replay(cmd.eventId(), earlier, hash);

        Instant now = Instant.now();
        if (occurred.isAfter(now.plus(Duration.ofMinutes(5))) || occurred.isBefore(now.minus(Duration.ofDays(120)))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "TIMESTAMP_OUT_OF_RANGE",
                    "occurredAt must be within the last 120 days and not in the future");
        }
        // A metric that was switched off accepts no new usage. A metric we cannot see (missing, or another
        // tenant's) falls through to the subscription check below and gets the same answer as "no subscription".
        Boolean active = db.sql("SELECT active FROM metric_definitions WHERE tenant_id = ? AND id = ?")
                .params(tenantId, cmd.metricId()).query(Boolean.class).optional().orElse(null);
        if (Boolean.FALSE.equals(active)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "METRIC_INACTIVE",
                    "This metric is no longer active");
        }
        UUID subscription = db.sql("""
                SELECT s.id FROM subscriptions s JOIN metric_definitions m ON m.tenant_id = s.tenant_id AND m.id = s.metric_id
                WHERE s.tenant_id = ? AND s.customer_id = ? AND s.metric_id = ? AND m.active
                  AND s.starts_at <= ? AND (s.ends_at IS NULL OR s.ends_at > ?)""")
                .params(tenantId, cmd.customerId(), cmd.metricId(), Periods.ts(occurred), Periods.ts(occurred))
                .query(UUID.class).optional()
                .orElseThrow(() -> new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "NO_ACTIVE_SUBSCRIPTION",
                        "No active subscription covers this customer, metric and time"));

        LocalDate period = Periods.of(occurred);
        db.sql("""
                INSERT INTO billing_periods (tenant_id, customer_id, metric_id, period_start) VALUES (?, ?, ?, ?)
                ON CONFLICT DO NOTHING""").params(tenantId, cmd.customerId(), cmd.metricId(), period).update();
        boolean late = db.sql("""
                SELECT status = 'CLOSED' FROM billing_periods
                WHERE tenant_id = ? AND customer_id = ? AND metric_id = ? AND period_start = ? FOR SHARE""")
                .params(tenantId, cmd.customerId(), cmd.metricId(), period).query(Boolean.class).single();

        UUID id = UUID.randomUUID();
        Instant received = now.truncatedTo(ChronoUnit.MICROS);
        int inserted = db.sql("""
                INSERT INTO usage_events (id, tenant_id, event_id, customer_id, metric_id, subscription_id, period_start,
                    quantity, occurred_at, received_at, late, payload_hash, metadata)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (tenant_id, event_id) DO NOTHING""")
                .params(id, tenantId, cmd.eventId(), cmd.customerId(), cmd.metricId(), subscription, period,
                        cmd.quantity(), Periods.ts(occurred), Periods.ts(received), late, hash, metadataJson)
                .update();
        if (inserted == 0) return replay(cmd.eventId(), find(tenantId, cmd.eventId()), hash);

        var envelope = new Envelope(1, UUID.randomUUID(), cmd.eventId(), id, tenantId, cmd.customerId(), cmd.metricId(),
                period, cmd.quantity(), late, occurred, received, MDC.get(CorrelationIdFilter.KEY));
        db.sql("INSERT INTO outbox_events (id, tenant_id, usage_event_id, message_key, payload) VALUES (?, ?, ?, ?, ?)")
                .params(envelope.envelopeId(), tenantId, id,
                        tenantId + ":" + cmd.customerId() + ":" + cmd.metricId() + ":" + period,
                        json.writeValueAsString(envelope))
                .update();
        return new Accepted(id, cmd.eventId(), "PENDING_PROCESSING", false, late, received);
    }

    private Existing find(UUID tenantId, String eventId) {
        return db.sql("SELECT id, payload_hash, late, received_at FROM usage_events WHERE tenant_id = ? AND event_id = ?")
                .params(tenantId, eventId)
                .query((rs, n) -> new Existing(rs.getObject(1, UUID.class), rs.getString(2), rs.getBoolean(3),
                        rs.getTimestamp(4).toInstant()))
                .optional().orElse(null);
    }

    private static Accepted replay(String eventId, Existing e, String hash) {
        if (!e.hash().equals(hash)) {
            throw new ApiException(HttpStatus.CONFLICT, "EVENT_ID_CONFLICT",
                    "This eventId was already used with different data");
        }
        return new Accepted(e.id(), eventId, "PENDING_PROCESSING", true, e.late(), e.receivedAt());
    }
}
