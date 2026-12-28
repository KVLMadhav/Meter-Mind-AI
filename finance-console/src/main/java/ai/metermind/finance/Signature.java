package ai.metermind.finance;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Checks that a webhook was signed by MeterMind and is not an old one sent again. */
public final class Signature {
    private static final long MAX_AGE_SECONDS = 300;

    private Signature() {}

    public static boolean valid(String secret, String timestamp, byte[] body, String signature, Instant now) {
        if (secret == null || secret.isBlank() || signature == null || timestamp == null
                || !timestamp.matches("\\d{1,12}")) {
            return false;
        }
        if (Math.abs(now.getEpochSecond() - Long.parseLong(timestamp)) > MAX_AGE_SECONDS) return false;
        byte[] expected = sign(secret, timestamp, body).getBytes(StandardCharsets.UTF_8);
        // Compares in constant time, so the response time says nothing about how many characters matched.
        return MessageDigest.isEqual(expected, signature.getBytes(StandardCharsets.UTF_8));
    }

    static String sign(String secret, String timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return "v1=" + HexFormat.of().formatHex(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
