package ai.metermind.billing;

import ai.metermind.security.Caller;
import ai.metermind.security.Roles;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/usage-events")
class UsageController {
    record Submit(@NotBlank @Pattern(regexp = "[A-Za-z0-9._:-]{1,100}") String eventId, @NotNull UUID customerId,
            @NotNull UUID metricId, @Min(1) @Max(1_000_000_000) long quantity, @NotNull Instant occurredAt,
            Map<String, String> metadata) {}

    private final UsageService usage;
    private final ai.metermind.quota.QuotaService quotas;
    private final JdbcClient db;

    UsageController(UsageService usage, ai.metermind.quota.QuotaService quotas, JdbcClient db) {
        this.usage = usage;
        this.quotas = quotas;
        this.db = db;
    }

    /** 202 means stored durably, not yet aggregated. */
    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize(Roles.INGEST)
    UsageService.Accepted submit(@AuthenticationPrincipal Caller c, @Valid @RequestBody Submit r) {
        if (r.eventId().startsWith("rsv:")) {
            throw new ai.metermind.web.ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "The rsv: prefix is reserved");
        }
        var accepted = usage.accept(c.tenantId(), new UsageService.Command(r.eventId(), r.customerId(), r.metricId(),
                r.quantity(), r.occurredAt(), r.metadata()));
        // The usage is stored (the transaction has committed). Count it against the quota too, so sending
        // usage directly cannot be used to skip the quota. A retry of the same event is not counted again.
        if (!accepted.duplicate()) {
            quotas.recordDirectUsage(c.tenantId(), r.customerId(), r.metricId(), Periods.of(r.occurredAt()), r.quantity());
        }
        return accepted;
    }

    @GetMapping
    @PreAuthorize(Roles.READ)
    List<Map<String, Object>> list(@AuthenticationPrincipal Caller c) {
        return db.sql("""
                SELECT id, event_id AS "eventId", customer_id AS "customerId", metric_id AS "metricId", quantity,
                       occurred_at AS "occurredAt", received_at AS "receivedAt", late
                FROM usage_events WHERE tenant_id = ? ORDER BY received_at DESC, id LIMIT 200""")
                .param(c.tenantId()).query().listOfRows();
    }
}
