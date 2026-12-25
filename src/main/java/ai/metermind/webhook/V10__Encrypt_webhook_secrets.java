package ai.metermind.webhook;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.stereotype.Component;

/**
 * Migration V10: webhook signing secrets are encrypted. In Java, not SQL, because the key must not reach the
 * database. Spring Boot hands this bean to Flyway, which runs it once, in one transaction, after V9.
 */
@Component
class V10__Encrypt_webhook_secrets extends BaseJavaMigration {
    private final SecretCipher cipher;

    V10__Encrypt_webhook_secrets(SecretCipher cipher) { this.cipher = cipher; }

    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        try (Statement sql = connection.createStatement()) {
            sql.execute("ALTER TABLE webhook_targets ADD COLUMN signing_secret_enc bytea");
            try (ResultSet rows = sql.executeQuery("SELECT id, signing_secret FROM webhook_targets");
                    PreparedStatement update = connection.prepareStatement(
                            "UPDATE webhook_targets SET signing_secret_enc = ? WHERE id = ?")) {
                while (rows.next()) {
                    UUID id = rows.getObject(1, UUID.class);
                    update.setBytes(1, cipher.encrypt(id, rows.getString(2)));
                    update.setObject(2, id);
                    update.executeUpdate();
                }
            }
            sql.execute("ALTER TABLE webhook_targets ALTER COLUMN signing_secret_enc SET NOT NULL");
            sql.execute("ALTER TABLE webhook_targets DROP COLUMN signing_secret");
            // DROP COLUMN only hides the old values; they stay readable in the table's file. CLUSTER writes a new
            // file without them. Backups and archived WAL made before this migration still hold the old secrets.
            sql.execute("CLUSTER webhook_targets USING webhook_targets_pkey");
        }
    }
}
