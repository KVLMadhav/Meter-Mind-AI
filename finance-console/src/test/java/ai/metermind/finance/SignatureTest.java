package ai.metermind.finance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class SignatureTest {
    private static final byte[] BODY = "{\"total\":\"1040.00\"}".getBytes(StandardCharsets.UTF_8);
    private static final Instant NOW = Instant.ofEpochSecond(1_800_000_000L);
    private static final String TIME = "1800000000";
    private static final String GOOD = Signature.sign("secret", TIME, BODY);

    @Test
    void matchesAKnownHmac() {
        // printf '1.x' | openssl dgst -sha256 -hmac secret
        assertEquals("v1=33270e99f50e3d3ec295e0d7185dc323a6231c2739f396d70e6b71ea6a435486",
                Signature.sign("secret", "1", "x".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void acceptsAFreshSignature() {
        assertTrue(Signature.valid("secret", TIME, BODY, GOOD, NOW));
        assertTrue(Signature.valid("secret", TIME, BODY, GOOD, NOW.plusSeconds(300)));
    }

    @Test
    void rejectsAnythingElse() {
        byte[] changed = "{\"total\":\"9999.00\"}".getBytes(StandardCharsets.UTF_8);
        assertFalse(Signature.valid("secret", TIME, changed, GOOD, NOW), "changed body");
        assertFalse(Signature.valid("other", TIME, BODY, GOOD, NOW), "wrong secret");
        assertFalse(Signature.valid("secret", TIME, BODY, GOOD, NOW.plusSeconds(301)), "too old");
        assertFalse(Signature.valid("secret", "1800000001", BODY, GOOD, NOW), "changed time");
        assertFalse(Signature.valid("secret", "abc", BODY, GOOD, NOW), "time is not a number");
        assertFalse(Signature.valid("secret", TIME, BODY, null, NOW), "no signature");
        assertFalse(Signature.valid("", TIME, BODY, GOOD, NOW), "no secret configured");
    }
}
