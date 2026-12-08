package ai.metermind.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** Users send "Authorization: Bearer ..."; machines send "X-API-Key". */
class TokenAuthFilter extends OncePerRequestFilter {
    private final JdbcClient db;

    TokenAuthFilter(JdbcClient db) { this.db = db; }

    private record Found(Caller caller, String authority) {}

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String bearer = request.getHeader("Authorization");
        String apiKey = request.getHeader("X-API-Key");
        if (bearer != null && bearer.startsWith("Bearer ")) {
            // The role is read on every request, so a role change applies immediately.
            db.sql("""
                    SELECT t.tenant_id, t.user_id, t.family_id, m.role
                    FROM refresh_tokens t JOIN tenant_memberships m USING (tenant_id, user_id)
                    WHERE t.access_hash = ? AND t.revoked_at IS NULL AND t.access_expires_at > now()""")
                    .param(Tokens.hash(bearer.substring(7)))
                    .query((rs, n) -> new Found(new Caller(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                            rs.getObject(3, UUID.class)), "ROLE_" + rs.getString(4)))
                    .optional().ifPresent(this::authenticate);
        } else if (apiKey != null) {
            db.sql("SELECT tenant_id, scope FROM api_keys WHERE key_hash = ? AND revoked_at IS NULL")
                    .param(Tokens.hash(apiKey))
                    .query((rs, n) -> new Found(new Caller(rs.getObject(1, UUID.class), null, null),
                            "SCOPE_" + rs.getString(2)))
                    .optional().ifPresent(this::authenticate);
        }
        chain.doFilter(request, response);
    }

    private void authenticate(Found found) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                found.caller(), null, List.of(new SimpleGrantedAuthority(found.authority()))));
    }
}
