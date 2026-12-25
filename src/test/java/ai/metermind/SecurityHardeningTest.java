package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

class SecurityHardeningTest extends ApiTest {
    @Autowired StringRedisTemplate redis;

    /** A new acme user with the given role and the test password. */
    String member(String role) {
        String email = role.toLowerCase() + "-" + UUID.randomUUID() + "@acme.test";
        db.sql("INSERT INTO users (id, email, password_hash) SELECT gen_random_uuid(), ?, password_hash FROM users WHERE email = 'admin@acme.test'")
                .param(email).update();
        db.sql("""
                INSERT INTO tenant_memberships (tenant_id, user_id, role)
                SELECT t.id, u.id, ? FROM tenants t, users u WHERE t.slug = 'acme' AND u.email = ?""")
                .params(role, email).update();
        return email;
    }

    Reply tryLogin(String email, String password) throws Exception {
        return call("POST", "/api/auth/login", null,
                "{\"tenant\":\"acme\",\"email\":\"" + email + "\",\"password\":\"" + password + "\"}");
    }

    @Test
    void theEleventhFailedLoginIsRefusedEvenWithTheRightPassword() throws Exception {
        String victim = member("VIEWER");
        String unknown = "nobody-" + UUID.randomUUID() + "@acme.test";
        for (String email : new String[] {victim, unknown}) {
            for (int i = 0; i < 10; i++) assertThat(tryLogin(email, "wrong").status()).isEqualTo(401);
            // A real and an unknown account get the same answer, so the limit does not reveal who exists.
            var refused = tryLogin(email, PASSWORD);
            assertThat(refused.status()).isEqualTo(429);
            assertThat(refused.body().path("code").asString()).isEqualTo("TOO_MANY_LOGIN_ATTEMPTS");
        }
        // Changing upper and lower case does not give new guesses, and other users are not affected.
        assertThat(tryLogin(victim.toUpperCase(), PASSWORD).status()).isEqualTo(429);
        assertThat(tryLogin("admin@acme.test", PASSWORD).status()).isEqualTo(200);
        assertThat(redis.keys("mm:login:*")).isNotEmpty().allMatch(k -> !k.contains("@")
                && redis.getExpire(k) > 0 && redis.getExpire(k) <= 300);
    }

    @Test
    void aSuccessfulLoginClearsTheCount() throws Exception {
        String email = member("VIEWER");
        for (int round = 0; round < 2; round++) {
            for (int i = 0; i < 9; i++) assertThat(tryLogin(email, "wrong").status()).isEqualTo(401);
            assertThat(tryLogin(email, PASSWORD).status()).isEqualTo(200);
        }
    }

    @Test
    void parallelGuessesCannotSlipPastTheLimit() throws Exception {
        String email = member("VIEWER");
        var results = Day4QuotaTest.parallel(30, i -> () -> tryLogin(email, "wrong").status());
        assertThat(results.stream().filter(s -> s == 401).count()).isEqualTo(10);
        assertThat(results.stream().filter(s -> s == 429).count()).isEqualTo(20);
    }

    @Test
    void loginStillWorksWhileRedisDoesNotAnswer() throws Exception {
        String email = member("VIEWER");
        redis.execute((RedisCallback<Object>) c -> c.execute("CLIENT", "PAUSE".getBytes(), "2500".getBytes()));
        assertThat(tryLogin(email, PASSWORD).status()).isEqualTo(200);
        Thread.sleep(2600);
    }

    @Test
    void aDeveloperCannotCreateAnIngestionKeyButCanRevokeOne() throws Exception {
        String developer = login("acme", member("DEVELOPER")).path("accessToken").asString();
        var refused = call("POST", "/api/api-keys", developer, "{\"name\":\"mine\"}");
        assertThat(refused.status()).isEqualTo(403);
        for (String role : new String[] {"BILLING_MANAGER", "VIEWER"}) {
            String token = login("acme", member(role)).path("accessToken").asString();
            assertThat(call("POST", "/api/api-keys", token, "{\"name\":\"mine\"}").status()).isEqualTo(403);
        }
        String key = created(token("acme", "admin@acme.test"), "/api/api-keys", "{\"name\":\"leaked\"}");
        assertThat(call("DELETE", "/api/api-keys/" + key, developer, null).status()).isEqualTo(204);
    }
}
