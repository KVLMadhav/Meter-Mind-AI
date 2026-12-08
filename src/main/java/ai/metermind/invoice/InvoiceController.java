package ai.metermind.invoice;

import ai.metermind.security.Caller;
import ai.metermind.security.Roles;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/invoices")
class InvoiceController {
    record Draft(@NotNull UUID customerId, @NotNull UUID metricId, @NotNull LocalDate periodStart) {}
    record Repair(@NotBlank @Size(max = 500) String reason) {}

    private final InvoiceService invoices;
    private final JdbcClient db;

    InvoiceController(InvoiceService invoices, JdbcClient db) {
        this.invoices = invoices;
        this.db = db;
    }

    @PostMapping
    @PreAuthorize(Roles.BILL)
    InvoiceService.Invoice draft(@AuthenticationPrincipal Caller c, @Valid @RequestBody Draft r) {
        return invoices.draft(c.tenantId(), r.customerId(), r.metricId(), r.periodStart());
    }

    @GetMapping
    @PreAuthorize(Roles.READ)
    List<Map<String, Object>> list(@AuthenticationPrincipal Caller c) {
        return db.sql("""
                SELECT i.id, c.name AS "customer", i.period_start AS "periodStart", i.kind, i.state, i.currency,
                       i.quantity, i.total FROM invoices i JOIN customer_accounts c ON c.tenant_id = i.tenant_id AND c.id = i.customer_id
                WHERE i.tenant_id = ? ORDER BY i.created_at DESC LIMIT 200""").param(c.tenantId()).query().listOfRows();
    }

    @GetMapping("/{id}")
    @PreAuthorize(Roles.READ)
    Map<String, Object> detail(@AuthenticationPrincipal Caller c, @PathVariable UUID id) {
        return invoices.detail(c.tenantId(), id);
    }

    @PostMapping("/{id}/reconcile")
    @PreAuthorize(Roles.BILL)
    InvoiceService.Run reconcile(@AuthenticationPrincipal Caller c, @PathVariable UUID id) {
        return invoices.reconcile(c.tenantId(), c.userId(), id);
    }

    @GetMapping("/{id}/repair-preview")
    @PreAuthorize(Roles.BILL)
    Map<String, Object> preview(@AuthenticationPrincipal Caller c, @PathVariable UUID id) {
        return invoices.repairPreview(c.tenantId(), id);
    }

    @PostMapping("/{id}/repair")
    @PreAuthorize(Roles.BILL)
    Map<String, Object> repair(@AuthenticationPrincipal Caller c, @PathVariable UUID id, @Valid @RequestBody Repair r) {
        return invoices.repair(c.tenantId(), c.userId(), id, r.reason());
    }

    @PostMapping("/{id}/finalize")
    @PreAuthorize(Roles.BILL)
    InvoiceService.Invoice finalizeInvoice(@AuthenticationPrincipal Caller c, @PathVariable UUID id) {
        return invoices.finalizeInvoice(c.tenantId(), id);
    }

    @PostMapping("/{id}/adjustments")
    @PreAuthorize(Roles.BILL)
    InvoiceService.Invoice adjust(@AuthenticationPrincipal Caller c, @PathVariable UUID id) {
        return invoices.adjust(c.tenantId(), id);
    }
}
