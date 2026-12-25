package ai.metermind.auth;

import ai.metermind.security.Caller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
class AuthController {
    record Login(@NotBlank String tenant, @NotBlank String email, @NotBlank @Size(max = 72) String password) {}
    record Refresh(@NotBlank String refreshToken) {}

    private final AuthService auth;
    private final LoginLimiter limiter;

    AuthController(AuthService auth, LoginLimiter limiter) {
        this.auth = auth;
        this.limiter = limiter;
    }

    @PostMapping("/login")
    AuthService.TokenPair login(@Valid @RequestBody Login r) {
        limiter.attempt(r.tenant(), r.email());
        var tokens = auth.login(r.tenant(), r.email(), r.password());
        limiter.succeeded(r.tenant(), r.email());
        return tokens;
    }

    @PostMapping("/refresh")
    AuthService.TokenPair refresh(@Valid @RequestBody Refresh r) {
        return auth.refresh(r.refreshToken());
    }

    @org.springframework.web.bind.annotation.GetMapping("/me")
    @PreAuthorize(ai.metermind.security.Roles.READ)
    java.util.Map<String, Object> me(@AuthenticationPrincipal Caller caller) {
        return auth.me(caller.tenantId(), caller.userId());
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAnyRole('TENANT_ADMIN','BILLING_MANAGER','DEVELOPER','VIEWER')")
    void logout(@AuthenticationPrincipal Caller caller) {
        auth.logout(caller.familyId());
    }
}
