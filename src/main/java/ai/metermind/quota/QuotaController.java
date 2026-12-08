package ai.metermind.quota;

import ai.metermind.billing.Periods;
import ai.metermind.security.Caller;
import ai.metermind.security.Roles;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/quotas")
class QuotaController {
    record Limit(@NotNull UUID customerId, @NotNull UUID metricId, @Min(0) long limit) {}
    record Target(@NotNull UUID customerId, @NotNull UUID metricId) {}
    record Reserve(@NotBlank @Pattern(regexp = "[A-Za-z0-9._:-]{1,90}") String reservationId, @NotNull UUID customerId,
            @NotNull UUID metricId, @Min(1) @Max(1_000_000_000) long quantity, @Min(1) @Max(3600) Integer ttlSeconds) {}
    record Commit(Instant occurredAt) {}

    private final QuotaService quotas;

    QuotaController(QuotaService quotas) { this.quotas = quotas; }

    /** Quotas apply to the current UTC month. */
    private static QuotaCounter.Scope scope(Caller c, UUID customer, UUID metric) {
        return new QuotaCounter.Scope(c.tenantId(), customer, metric, Periods.of(Instant.now()));
    }

    @PutMapping
    @PreAuthorize(Roles.BILL)
    Map<String, Object> set(@AuthenticationPrincipal Caller c, @Valid @RequestBody Limit r) {
        var scope = scope(c, r.customerId(), r.metricId());
        quotas.setLimit(scope, r.limit());
        return quotas.status(scope);
    }

    @PostMapping("/rebuild")
    @PreAuthorize(Roles.BILL)
    Map<String, Object> rebuild(@AuthenticationPrincipal Caller c, @Valid @RequestBody Target r) {
        var scope = scope(c, r.customerId(), r.metricId());
        quotas.rebuild(scope);
        return quotas.status(scope);
    }

    @GetMapping
    @PreAuthorize(Roles.READ)
    Map<String, Object> status(@AuthenticationPrincipal Caller c, @RequestParam UUID customerId, @RequestParam UUID metricId) {
        return quotas.status(scope(c, customerId, metricId));
    }

    @PostMapping("/reservations")
    @PreAuthorize(Roles.INGEST)
    QuotaService.Reservation reserve(@AuthenticationPrincipal Caller c, @Valid @RequestBody Reserve r) {
        return quotas.reserve(scope(c, r.customerId(), r.metricId()), r.reservationId(), r.quantity(),
                r.ttlSeconds() == null ? 300 : r.ttlSeconds());
    }

    @PostMapping("/reservations/{reservationId}/commit")
    @PreAuthorize(Roles.INGEST)
    QuotaService.Reservation commit(@AuthenticationPrincipal Caller c, @PathVariable String reservationId,
            @RequestBody(required = false) Commit r) {
        return quotas.commit(c.tenantId(), reservationId, r == null ? null : r.occurredAt());
    }

    @PostMapping("/reservations/{reservationId}/release")
    @PreAuthorize(Roles.INGEST)
    QuotaService.Reservation release(@AuthenticationPrincipal Caller c, @PathVariable String reservationId) {
        return quotas.release(c.tenantId(), reservationId);
    }
}
