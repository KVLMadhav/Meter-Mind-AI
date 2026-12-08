package ai.metermind.auth;

import ai.metermind.security.Tokens;
import ai.metermind.web.ApiException;
import java.time.Duration;
import java.util.Locale;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {
    private static final Duration ACCESS = Duration.ofMinutes(15);
    private static final Duration REFRESH = Duration.ofDays(7);

    public record TokenPair(String accessToken, String refreshToken, long expiresInSeconds) {}
    private record Account(UUID tenantId, UUID userId, String passwordHash) {}
    private record Session(UUID familyId, UUID tenantId, UUID userId) {}

    private final JdbcClient db;
    private final PasswordEncoder passwords;
    private final String dummyHash;

    AuthService(JdbcClient db, PasswordEncoder passwords) {
        this.db = db;
        this.passwords = passwords;
        this.dummyHash = passwords.encode("timing-equaliser");
    }

    @Transactional
    public TokenPair login(String tenant, String email, String password) {
        var account = db.sql("""
                SELECT m.tenant_id, u.id, u.password_hash FROM users u
                JOIN tenant_memberships m ON m.user_id = u.id JOIN tenants t ON t.id = m.tenant_id
                WHERE t.slug = ? AND u.email = ?""")
                .params(tenant, email.toLowerCase(Locale.ROOT))
                .query((rs, n) -> new Account(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3)))
                .optional();
        // Always do one password check, so response time does not reveal which emails exist.
        boolean ok = passwords.matches(password, account.map(Account::passwordHash).orElse(dummyHash));
        if (account.isEmpty() || !ok) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid credentials");
        }
        return issue(new Session(UUID.randomUUID(), account.get().tenantId(), account.get().userId()));
    }

    /** Each refresh token works once. Reusing one revokes the whole login, and that revocation must commit. */
    @Transactional(noRollbackFor = ApiException.class)
    public TokenPair refresh(String refreshToken) {
        String hash = Tokens.hash(refreshToken);
        var session = db.sql("""
                UPDATE refresh_tokens SET revoked_at = now()
                WHERE refresh_hash = ? AND revoked_at IS NULL AND refresh_expires_at > now()
                RETURNING family_id, tenant_id, user_id""")
                .param(hash)
                .query((rs, n) -> new Session(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class)))
                .optional();
        if (session.isEmpty()) {
            db.sql("""
                    UPDATE refresh_tokens SET revoked_at = now() WHERE revoked_at IS NULL
                    AND family_id IN (SELECT family_id FROM refresh_tokens WHERE refresh_hash = ?)""")
                    .param(hash).update();
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_REFRESH_TOKEN", "Invalid refresh token");
        }
        return issue(session.get());
    }

    public java.util.Map<String, Object> me(UUID tenantId, UUID userId) {
        return db.sql("""
                SELECT u.email, t.slug AS tenant, m.role FROM tenant_memberships m
                JOIN users u ON u.id = m.user_id JOIN tenants t ON t.id = m.tenant_id
                WHERE m.tenant_id = ? AND m.user_id = ?""").params(tenantId, userId).query().singleRow();
    }

    public void logout(UUID familyId) {
        db.sql("UPDATE refresh_tokens SET revoked_at = now() WHERE family_id = ? AND revoked_at IS NULL")
                .param(familyId).update();
    }

    private TokenPair issue(Session s) {
        String access = Tokens.create("mma_");
        String refresh = Tokens.create("mmr_");
        db.sql("""
                INSERT INTO refresh_tokens (id, family_id, tenant_id, user_id, refresh_hash, access_hash,
                    access_expires_at, refresh_expires_at)
                VALUES (?, ?, ?, ?, ?, ?, now() + make_interval(secs => ?), now() + make_interval(secs => ?))""")
                .params(UUID.randomUUID(), s.familyId(), s.tenantId(), s.userId(), Tokens.hash(refresh),
                        Tokens.hash(access), (double) ACCESS.toSeconds(), (double) REFRESH.toSeconds())
                .update();
        return new TokenPair(access, refresh, ACCESS.toSeconds());
    }
}
