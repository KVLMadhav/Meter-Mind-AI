package ai.metermind.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/** The cipher, and migration V10 on a scratch database that already holds clear-text secrets. No Spring needed. */
class WebhookSecretTest {
    static final String URL = System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/metermind_test");
    static final String USER = System.getenv().getOrDefault("DB_USER", "metermind");
    static final String DB_PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "local-dev-only");

    static SecretCipher newCipher() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return new SecretCipher(Base64.getEncoder().encodeToString(key));
    }

    @Test
    void roundTripWithAFreshNonceEachTime() throws Exception {
        var cipher = newCipher();
        UUID id = UUID.randomUUID();
        byte[] a = cipher.encrypt(id, "whsec_example"), b = cipher.encrypt(id, "whsec_example");
        assertThat(a).isNotEqualTo(b);
        assertThat(new String(a, StandardCharsets.ISO_8859_1)).doesNotContain("whsec_example");
        assertThat(cipher.decrypt(id, a)).isEqualTo("whsec_example");
    }

    @Test
    void aChangedOrMovedSecretOrAnotherKeyIsRefused() throws Exception {
        var cipher = newCipher();
        UUID id = UUID.randomUUID();
        byte[] stored = cipher.encrypt(id, "whsec_example");
        byte[] changed = stored.clone();
        changed[changed.length - 1] ^= 1;
        assertThatThrownBy(() -> cipher.decrypt(id, changed)).isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> cipher.decrypt(UUID.randomUUID(), stored)).isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> newCipher().decrypt(id, stored)).isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> cipher.decrypt(id, Arrays.copyOf(stored, 5))).isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    void theAppRefusesToStartWithoutAProperKey() {
        for (String bad : new String[] {"", "not base64!", Base64.getEncoder().encodeToString(new byte[16])}) {
            assertThatThrownBy(() -> new SecretCipher(bad)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("WEBHOOK_SECRET_KEY");
        }
    }

    @Test
    void migrationEncryptsExistingSecretsAndLeavesNoneOnDisk() throws Exception {
        String name = "secrets_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection admin = DriverManager.getConnection(URL, USER, DB_PASSWORD)) {
            admin.createStatement().execute("CREATE DATABASE " + name);
            try {
                migrate(URL.substring(0, URL.lastIndexOf('/') + 1) + name);
            } finally {
                admin.createStatement().execute("DROP DATABASE " + name + " WITH (FORCE)");
            }
        }
    }

    private void migrate(String url) throws Exception {
        var cipher = newCipher();
        var flyway = Flyway.configure().dataSource(url, USER, DB_PASSWORD).locations("classpath:db/migration");
        flyway.target("9").load().migrate();
        try (Connection db = DriverManager.getConnection(url, USER, DB_PASSWORD)) {
            var ids = new UUID[] {UUID.randomUUID(), UUID.randomUUID()};
            db.createStatement().execute("INSERT INTO tenants VALUES (gen_random_uuid(), 'old', 'old')");
            for (int i = 0; i < 2; i++) {
                db.createStatement().execute("INSERT INTO webhook_targets (id, tenant_id, url, signing_secret) "
                        + "SELECT '" + ids[i] + "', id, 'https://example.com', 'whsec_CLEARTEXT_" + i + "' FROM tenants");
            }
            assertThat(onDisk(db)).isTrue();   // proves the check below can see a clear-text secret

            flyway.target("latest").javaMigrations(new V10__Encrypt_webhook_secrets(cipher)).load().migrate();

            assertThat(onDisk(db)).isFalse();
            for (int i = 0; i < 2; i++) {
                var row = db.createStatement().executeQuery(
                        "SELECT signing_secret_enc FROM webhook_targets WHERE id = '" + ids[i] + "'");
                assertThat(row.next()).isTrue();
                assertThat(cipher.decrypt(ids[i], row.getBytes(1))).isEqualTo("whsec_CLEARTEXT_" + i);
            }
            var columns = db.createStatement().executeQuery("SELECT count(*) FROM information_schema.columns "
                    + "WHERE table_name = 'webhook_targets' AND column_name = 'signing_secret'");
            columns.next();
            assertThat(columns.getInt(1)).isZero();
        }
    }

    /** Reads the raw table file, the way someone with a copy of the disk would. */
    private static boolean onDisk(Connection db) throws Exception {
        db.createStatement().execute("CHECKPOINT");
        var row = db.createStatement().executeQuery("SELECT position('whsec_CLEARTEXT'::bytea IN "
                + "pg_read_binary_file(pg_relation_filepath('webhook_targets'))) > 0");
        row.next();
        return row.getBoolean(1);
    }
}
