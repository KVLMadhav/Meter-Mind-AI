package ai.metermind.apikey;

import ai.metermind.security.Caller;
import ai.metermind.security.Roles;
import ai.metermind.security.Tokens;
import ai.metermind.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
class ApiKeyController {
    record NewKey(@NotBlank @Size(max = 100) String name) {}
    record CreatedKey(UUID id, String name, String scope, String key) {}

    private final JdbcClient db;

    ApiKeyController(JdbcClient db) { this.db = db; }

    /**
     * The secret appears in this response only. Admins only: a key can submit billable usage, which a DEVELOPER
     * may not do, so a DEVELOPER who could create one would be giving themselves that right.
     */
    @PostMapping("/api/api-keys")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize(Roles.ADMIN)
    CreatedKey create(@AuthenticationPrincipal Caller caller, @Valid @RequestBody NewKey r) {
        var created = new CreatedKey(UUID.randomUUID(), r.name(), "usage:write", Tokens.create("mmk_"));
        db.sql("INSERT INTO api_keys (id, tenant_id, created_by, name, key_hash, scope) VALUES (?, ?, ?, ?, ?, ?)")
                .params(created.id(), caller.tenantId(), caller.userId(), created.name(),
                        Tokens.hash(created.key()), created.scope())
                .update();
        return created;
    }

    /** A DEVELOPER may still revoke: shutting off a leaked key should not wait for an admin. */
    @DeleteMapping("/api/api-keys/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAnyRole('TENANT_ADMIN','DEVELOPER')")
    void revoke(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        int changed = db.sql("UPDATE api_keys SET revoked_at = now() WHERE tenant_id = ? AND id = ? AND revoked_at IS NULL")
                .params(caller.tenantId(), id).update();
        if (changed == 0) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "API key not found");
    }

    /** Lets a client check its ingestion key. Day 2 adds usage submission under the same scope. */
    @GetMapping("/api/ingestion/whoami")
    @PreAuthorize("hasAuthority('SCOPE_usage:write')")
    Map<String, UUID> whoami(@AuthenticationPrincipal Caller caller) {
        return Map.of("tenantId", caller.tenantId());
    }
}
