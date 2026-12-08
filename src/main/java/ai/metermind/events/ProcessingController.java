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
                       count(*) FILTER (WHERE o.status = 'PUBLISHED') AS "publishedNotApplied"
                FROM outbox_events o WHERE o.tenant_id = ? AND NOT EXISTS
                    (SELECT 1 FROM processed_events p WHERE p.usage_event_id = o.usage_event_id)""")
                .param(c.tenantId()).query().singleRow();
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
