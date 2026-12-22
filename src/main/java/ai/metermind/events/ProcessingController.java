package ai.metermind.events;

import ai.metermind.security.Caller;
import ai.metermind.security.Roles;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class ProcessingController {
    private final JdbcClient db;

    ProcessingController(JdbcClient db) { this.db = db; }

    @GetMapping("/aggregates")
    @PreAuthorize(Roles.READ)
    List<Map<String, Object>> aggregates(@AuthenticationPrincipal Caller c) {
        return db.sql("""
                SELECT customer_id AS "customerId", metric_id AS "metricId", period_start AS "periodStart",
                       quantity, revision, updated_at AS "updatedAt"
                FROM usage_aggregates WHERE tenant_id = ? ORDER BY period_start DESC, customer_id LIMIT 200""")
                .param(c.tenantId()).query().listOfRows();
    }

    /** Anything not yet aggregated, whether pending, retrying, dead or dead-lettered by the consumer. */
    @GetMapping("/processing")
    @PreAuthorize(Roles.READ)
    Map<String, Object> status(@AuthenticationPrincipal Caller c) {
        return db.sql("""
                SELECT count(*) AS "unprocessed",
                       count(*) FILTER (WHERE o.status = 'PENDING' AND o.attempts = 0) AS "pending",
                       count(*) FILTER (WHERE o.status = 'PENDING' AND o.attempts > 0) AS "retrying",
                       count(*) FILTER (WHERE o.status = 'DEAD') AS "dead",
                       count(*) FILTER (WHERE o.status = 'PUBLISHED') AS "publishedNotApplied",
                       coalesce(round(extract(epoch FROM now() - min(o.created_at))), 0) AS "oldestWaitingSeconds"
                FROM outbox_events o WHERE o.tenant_id = ? AND NOT EXISTS
                    (SELECT 1 FROM processed_events p WHERE p.usage_event_id = o.usage_event_id)""")
                .param(c.tenantId()).query().singleRow();
    }

    /**
     * Is one billing period fully processed? It is ready only when every usage event of that customer, metric and
     * month has reached the aggregate. Anything pending, leased, retrying or dead keeps it not ready.
     */
    @GetMapping("/processing/period")
    @PreAuthorize(Roles.READ)
    Map<String, Object> period(@AuthenticationPrincipal Caller c, @RequestParam java.util.UUID customerId,
            @RequestParam java.util.UUID metricId, @RequestParam java.time.LocalDate periodStart) {
        var counts = db.sql("""
                SELECT count(*) FILTER (WHERE NOT EXISTS
                           (SELECT 1 FROM processed_events p WHERE p.usage_event_id = u.id)) AS waiting,
                       count(*) FILTER (WHERE o.status = 'PENDING' AND o.claim_expires_at > now()) AS leased,
                       count(*) FILTER (WHERE o.status = 'PENDING' AND o.attempts > 0) AS retrying,
                       count(*) FILTER (WHERE o.status = 'DEAD') AS dead,
                       count(*) AS events,
                       coalesce(sum(u.quantity), 0) AS "ledgerQuantity"
                FROM usage_events u JOIN outbox_events o ON o.usage_event_id = u.id
                WHERE u.tenant_id = ? AND u.customer_id = ? AND u.metric_id = ? AND u.period_start = ? AND NOT u.late""")
                .params(c.tenantId(), customerId, metricId, periodStart).query().singleRow();
        long aggregate = db.sql("""
                SELECT coalesce(sum(quantity), 0) FROM usage_aggregates
                WHERE tenant_id = ? AND customer_id = ? AND metric_id = ? AND period_start = ?""")
                .params(c.tenantId(), customerId, metricId, periodStart).query(Long.class).single();
        var out = new java.util.LinkedHashMap<String, Object>(counts);
        out.put("aggregateQuantity", aggregate);
        out.put("ready", ((Number) counts.get("waiting")).longValue() == 0);
        return out;
    }

    /** Republish everything of this tenant that has not been applied. Safe to repeat. */
    @PostMapping("/processing/replay")
    @PreAuthorize(Roles.ADMIN)
    Map<String, Integer> replay(@AuthenticationPrincipal Caller c) {
        int requeued = db.sql("""
                UPDATE outbox_events o SET status = 'PENDING', attempts = 0, next_attempt_at = now()
                WHERE o.tenant_id = ? AND o.status IN ('DEAD', 'PUBLISHED') AND NOT EXISTS
                    (SELECT 1 FROM processed_events p WHERE p.usage_event_id = o.usage_event_id)""")
                .param(c.tenantId()).update();
        return Map.of("requeued", requeued);
    }
}
