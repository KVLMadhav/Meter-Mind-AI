package ai.metermind.webhook;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Encrypts webhook signing secrets before they are stored (AES-256-GCM). They cannot be hashed like tokens,
 * because the original value is needed again to sign each delivery.
 *
 * Stored bytes: version (1), random nonce (12), ciphertext with its 16-byte tag. The target ID is authenticated
 * too, so a secret copied onto another tenant's row does not decrypt. The key never enters the database.
 */
@Component
class SecretCipher {
    private static final byte VERSION = 1;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    SecretCipher(@Value("${metermind.webhooks.secret-key}") String base64Key) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64Key.trim());
        } catch (IllegalArgumentException e) {
            bytes = new byte[0];
        }
        if (bytes.length != 32) {
            throw new IllegalStateException("WEBHOOK_SECRET_KEY must be 32 random bytes in Base64 (openssl rand -base64 32)");
        }
        this.key = new SecretKeySpec(bytes, "AES");
    }

    byte[] encrypt(UUID targetId, String secret) throws GeneralSecurityException {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        byte[] sealed = cipher(Cipher.ENCRYPT_MODE, targetId, nonce).doFinal(secret.getBytes(StandardCharsets.UTF_8));
        return ByteBuffer.allocate(1 + NONCE_BYTES + sealed.length).put(VERSION).put(nonce).put(sealed).array();
    }

    String decrypt(UUID targetId, byte[] stored) throws GeneralSecurityException {
        if (stored.length <= 1 + NONCE_BYTES || stored[0] != VERSION) {
            throw new GeneralSecurityException("Unknown format of a stored secret");
        }
        var in = ByteBuffer.wrap(stored, 1, stored.length - 1);
        byte[] nonce = new byte[NONCE_BYTES];
        in.get(nonce);
        byte[] sealed = new byte[in.remaining()];
        in.get(sealed);
        return new String(cipher(Cipher.DECRYPT_MODE, targetId, nonce).doFinal(sealed), StandardCharsets.UTF_8);
    }

    private Cipher cipher(int mode, UUID targetId, byte[] nonce) throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(targetId.toString().getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
}
