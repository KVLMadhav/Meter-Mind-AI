package ai.metermind.billing;

import ai.metermind.security.Caller;
import ai.metermind.security.Roles;
import ai.metermind.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class Catalog {
    record NewMetric(@NotBlank @Pattern(regexp = "[a-z0-9_]{1,60}") String code, @NotBlank @Size(max = 40) String unit) {}
    record NewPlan(@NotBlank @Size(max = 60) String planCode, @Min(1) int version, @NotNull UUID metricId,
            @NotBlank @Pattern(regexp = "INR|USD|EUR") String currency, @NotEmpty @Size(max = 20) List<Pricing.Tier> tiers) {}
    record NewSubscription(@NotNull UUID customerId, @NotNull UUID planVersionId, @NotNull Instant startsAt, Instant endsAt) {}
    record Id(UUID id) {}

    private final JdbcClient db;

    Catalog(JdbcClient db) { this.db = db; }

    public List<Pricing.Tier> tiers(UUID tenantId, UUID planVersionId) {
        return db.sql("SELECT up_to, unit_price FROM pricing_tiers WHERE tenant_id = ? AND plan_version_id = ? ORDER BY ordinal")
                .params(tenantId, planVersionId)
                .query((rs, n) -> new Pricing.Tier(rs.getObject(1, Long.class), rs.getBigDecimal(2))).list();
    }

    @PostMapping("/metrics")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize(Roles.BILL)
    Id metric(@AuthenticationPrincipal Caller c, @Valid @RequestBody NewMetric r) {
        UUID id = UUID.randomUUID();
        write("INSERT INTO metric_definitions (id, tenant_id, code, unit) VALUES (?, ?, ?, ?)",
                id, c.tenantId(), r.code(), r.unit());
        return new Id(id);
    }

    /**
     * Turns a metric off. New usage for an inactive metric is rejected, but its old usage
     * stays in the ledger untouched. There is no "reactivate" on purpose: create a new metric instead.
     */
    @PostMapping("/metrics/{id}/deactivate")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize(Roles.BILL)
    void deactivateMetric(@AuthenticationPrincipal Caller c, @PathVariable UUID id) {
        int changed = db.sql("UPDATE metric_definitions SET active = false WHERE tenant_id = ? AND id = ?")
                .params(c.tenantId(), id).update();
        if (changed == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Metric not found");
        }
    }

    @GetMapping("/metrics")
    @PreAuthorize(Roles.READ)
    List<Map<String, Object>> metrics(@AuthenticationPrincipal Caller c) {
        return db.sql("SELECT id, code, unit, active FROM metric_definitions WHERE tenant_id = ? ORDER BY code LIMIT 200")
                .param(c.tenantId()).query().listOfRows();
    }

    @GetMapping("/customers")
    @PreAuthorize(Roles.READ)
    List<Map<String, Object>> customers(@AuthenticationPrincipal Caller c) {
        return db.sql("""
                SELECT id, external_ref AS "externalRef", name FROM customer_accounts
                WHERE tenant_id = ? ORDER BY name, id LIMIT 200""").param(c.tenantId()).query().listOfRows();
    }

    @PostMapping("/plans")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize(Roles.BILL)
    @Transactional
    Id plan(@AuthenticationPrincipal Caller c, @Valid @RequestBody NewPlan r) {
        try {
            Pricing.validate(r.tiers());
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_TIERS", e.getMessage());
        }
        UUID id = UUID.randomUUID();
        write("INSERT INTO plan_versions (id, tenant_id, metric_id, plan_code, version, currency) VALUES (?, ?, ?, ?, ?, ?)",
                id, c.tenantId(), r.metricId(), r.planCode(), r.version(), r.currency());
        for (int i = 0; i < r.tiers().size(); i++) {
            var t = r.tiers().get(i);
            write("INSERT INTO pricing_tiers (tenant_id, plan_version_id, ordinal, up_to, unit_price) VALUES (?, ?, ?, ?, ?)",
                    c.tenantId(), id, i, t.upTo(), t.unitPrice());
        }
        return new Id(id);
    }

    @GetMapping("/plans")
    @PreAuthorize(Roles.READ)
    List<Map<String, Object>> plans(@AuthenticationPrincipal Caller c) {
        return db.sql("""
                SELECT id, plan_code AS "planCode", version, currency, metric_id AS "metricId" FROM plan_versions
                WHERE tenant_id = ? ORDER BY plan_code, version LIMIT 200""").param(c.tenantId()).query().listOfRows();
    }

    /** One plan version, with its currency and its tiers in order. */
    record PlanDetail(UUID id, String planCode, int version, String currency, UUID metricId, List<Pricing.Tier> tiers) {}

    @GetMapping("/plans/{id}")
    @PreAuthorize(Roles.READ)
    PlanDetail planDetail(@AuthenticationPrincipal Caller c, @PathVariable UUID id) {
        PlanHeader header = planHeader(c.tenantId(), id);
        return new PlanDetail(id, header.planCode(), header.version(), header.currency(), header.metricId(),
                tiers(c.tenantId(), id));
    }

    /**
     * Everything needed to check a price by hand: which plan version was used, how the quantity
     * was split across the tiers, and how and where the money was rounded.
     */
    record QuoteEvidence(UUID planVersionId, String planCode, int version, String currency, long quantity,
            List<Pricing.Line> lines, BigDecimal total, int rateScale, int moneyScale, String roundingMode,
            String roundingRule) {}

    @GetMapping("/plans/{id}/quote")
    @PreAuthorize(Roles.READ)
    QuoteEvidence quote(@AuthenticationPrincipal Caller c, @PathVariable UUID id, @RequestParam long quantity) {
        PlanHeader header = planHeader(c.tenantId(), id);
        if (quantity < 0 || quantity > 1_000_000_000_000L) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Quantity out of range");
        }
        Pricing.Quote quote = Pricing.price(tiers(c.tenantId(), id), quantity);
        return new QuoteEvidence(id, header.planCode(), header.version(), header.currency(), quantity,
                quote.lines(), quote.total(), Pricing.RATE_SCALE, Pricing.MONEY_SCALE, Pricing.ROUNDING.name(),
                "Tier subtotals are exact. Only the final total is rounded, once.");
    }

    private record PlanHeader(String planCode, int version, String currency, UUID metricId) {}

    // Looks the plan up inside the caller's tenant only, so another tenant's plan looks like a missing one.
    private PlanHeader planHeader(UUID tenantId, UUID planVersionId) {
        return db.sql("SELECT plan_code, version, currency, metric_id FROM plan_versions WHERE tenant_id = ? AND id = ?")
                .params(tenantId, planVersionId)
                .query((rs, n) -> new PlanHeader(rs.getString(1), rs.getInt(2), rs.getString(3),
                        rs.getObject(4, UUID.class)))
                .optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Plan not found"));
    }

    @PostMapping("/subscriptions")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize(Roles.BILL)
    Id subscribe(@AuthenticationPrincipal Caller c, @Valid @RequestBody NewSubscription r) {
        if (!boundary(r.startsAt()) || (r.endsAt() != null && (!boundary(r.endsAt()) || !r.endsAt().isAfter(r.startsAt())))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "NOT_BILLING_BOUNDARY",
                    "Subscriptions start and end at 00:00 UTC on the first of a month");
        }
        // The customer must belong to the caller's tenant. Another tenant's customer looks exactly like a missing one.
        boolean ourCustomer = db.sql("SELECT count(*) FROM customer_accounts WHERE tenant_id = ? AND id = ?")
                .params(c.tenantId(), r.customerId()).query(Long.class).single() > 0;
        if (!ourCustomer) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Customer not found");
        }
        UUID metric = db.sql("SELECT metric_id FROM plan_versions WHERE tenant_id = ? AND id = ?")
                .params(c.tenantId(), r.planVersionId()).query(UUID.class).optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Plan not found"));
        UUID id = UUID.randomUUID();
        write("""
                INSERT INTO subscriptions (id, tenant_id, customer_id, plan_version_id, metric_id, starts_at, ends_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)""",
                id, c.tenantId(), r.customerId(), r.planVersionId(), metric, Periods.ts(r.startsAt()), Periods.ts(r.endsAt()));
        return new Id(id);
    }

    record End(@NotNull Instant endsAt) {}

    /** Ends an open subscription at a future month boundary, so a new plan can start there. */
    @PostMapping("/subscriptions/{id}/end")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize(Roles.BILL)
    void end(@AuthenticationPrincipal Caller c, @PathVariable UUID id, @Valid @RequestBody End r) {
        if (!boundary(r.endsAt()) || !r.endsAt().isAfter(Instant.now())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "NOT_BILLING_BOUNDARY", "endsAt must be a future month boundary");
        }
        int changed = db.sql("UPDATE subscriptions SET ends_at = ? WHERE tenant_id = ? AND id = ? AND ends_at IS NULL")
                .params(Periods.ts(r.endsAt()), c.tenantId(), id).update();
        if (changed == 0) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "No open subscription found");
    }

    @GetMapping("/subscriptions")
    @PreAuthorize(Roles.READ)
    List<Map<String, Object>> subscriptions(@AuthenticationPrincipal Caller c) {
        return db.sql("""
                SELECT id, customer_id AS "customerId", plan_version_id AS "planVersionId", metric_id AS "metricId",
                       starts_at AS "startsAt", ends_at AS "endsAt"
                FROM subscriptions WHERE tenant_id = ? ORDER BY starts_at DESC, id LIMIT 200""")
                .param(c.tenantId()).query().listOfRows();
    }

    private static boolean boundary(Instant i) {
        return Periods.start(Periods.of(i)).equals(i);
    }

    private void write(String sql, Object... params) {
        try {
            db.sql(sql).params(params).update();
        } catch (DataIntegrityViolationException e) {
            throw new ApiException(HttpStatus.CONFLICT, "CONFLICT", "Duplicate, overlapping or unknown reference");
        }
    }
}
