package ai.metermind.auth;

import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Local demo data only. Off unless METERMIND_SEED_DEMO=true. */
@Component
@ConditionalOnProperty(name = "metermind.seed-demo", havingValue = "true")
class DemoSeeder implements ApplicationRunner {
    private final JdbcClient db;
    private final PasswordEncoder passwords;
    private final String password;

    DemoSeeder(JdbcClient db, PasswordEncoder passwords, @Value("${metermind.demo-password}") String password) {
        this.db = db;
        this.passwords = passwords;
        this.password = password;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (password.length() < 12) {
            throw new IllegalStateException("METERMIND_DEMO_PASSWORD must have at least 12 characters");
        }
        for (String slug : new String[] {"acme", "globex"}) {
            db.sql("INSERT INTO tenants (id, slug, name) VALUES (?, ?, ?) ON CONFLICT (slug) DO NOTHING")
                    .params(UUID.randomUUID(), slug, slug).update();
            member(slug, "admin@" + slug + ".test", "TENANT_ADMIN");
            member(slug, "viewer@" + slug + ".test", "VIEWER");
        }
    }

    private void member(String slug, String email, String role) {
        db.sql("INSERT INTO users (id, email, password_hash) VALUES (?, ?, ?) ON CONFLICT (email) DO NOTHING")
                .params(UUID.randomUUID(), email, passwords.encode(password)).update();
        db.sql("""
                INSERT INTO tenant_memberships (tenant_id, user_id, role)
                SELECT t.id, u.id, ? FROM tenants t, users u WHERE t.slug = ? AND u.email = ?
                ON CONFLICT DO NOTHING""")
                .params(role, slug, email).update();
    }
}
