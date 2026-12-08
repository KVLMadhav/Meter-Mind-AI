package ai.metermind.customer;

import ai.metermind.security.Caller;
import ai.metermind.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/customers")
class CustomerController {
    record NewCustomer(@NotBlank @Size(max = 100) String externalRef, @NotBlank @Size(max = 200) String name) {}
    record Rename(@NotBlank @Size(max = 200) String name) {}
    record Customer(UUID id, String externalRef, String name) {}

    private final JdbcClient db;

    CustomerController(JdbcClient db) { this.db = db; }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyRole('TENANT_ADMIN','BILLING_MANAGER')")
    Customer create(@AuthenticationPrincipal Caller caller, @Valid @RequestBody NewCustomer r) {
        var customer = new Customer(UUID.randomUUID(), r.externalRef(), r.name());
        try {
            db.sql("INSERT INTO customer_accounts (id, tenant_id, external_ref, name) VALUES (?, ?, ?, ?)")
                    .params(customer.id(), caller.tenantId(), customer.externalRef(), customer.name()).update();
        } catch (DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "CUSTOMER_EXISTS", "externalRef is already in use");
        }
        return customer;
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('TENANT_ADMIN','BILLING_MANAGER','DEVELOPER','VIEWER')")
    Customer read(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        return db.sql("SELECT id, external_ref, name FROM customer_accounts WHERE tenant_id = ? AND id = ?")
                .params(caller.tenantId(), id)
                .query((rs, n) -> new Customer(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)))
                .optional().orElseThrow(CustomerController::notFound);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAnyRole('TENANT_ADMIN','BILLING_MANAGER')")
    Customer rename(@AuthenticationPrincipal Caller caller, @PathVariable UUID id, @Valid @RequestBody Rename r) {
        int changed = db.sql("UPDATE customer_accounts SET name = ? WHERE tenant_id = ? AND id = ?")
                .params(r.name(), caller.tenantId(), id).update();
        if (changed == 0) throw notFound();
        return read(caller, id);
    }

    // Same answer for "does not exist" and "belongs to another tenant".
    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Customer not found");
    }
}
