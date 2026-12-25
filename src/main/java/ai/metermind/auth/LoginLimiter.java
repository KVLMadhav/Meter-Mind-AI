package ai.metermind.auth;

import ai.metermind.security.Tokens;
import ai.metermind.web.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Locale;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Slows down password guessing: a limited number of failed logins per tenant and email in a time window.
 * The count lives in Redis, so all app instances share it. It is raised before the password is checked, so
 * parallel guesses cannot slip past it, and cleared by a successful login. Unknown emails are counted the same
 * way, so the answer does not reveal which accounts exist.
 *
 * If Redis is down, logins go on without the limit (fail open). Quotas do the opposite. Here refusing would lock
 * every user out during an outage, and each guess still costs a slow bcrypt check.
 */
@Component
class LoginLimiter {
    // INCR and EXPIRE in one step, so a crash between them cannot leave a counter that never expires.
    private static final DefaultRedisScript<Long> COUNT = new DefaultRedisScript<>("""
            local n = redis.call('incr', KEYS[1])
            if n == 1 then redis.call('expire', KEYS[1], ARGV[1]) end
            return n
            """, Long.class);

    private final StringRedisTemplate redis;
    private final MeterRegistry metrics;
    private final int maxAttempts;
    private final int windowSeconds;

    LoginLimiter(StringRedisTemplate redis, MeterRegistry metrics,
            @Value("${metermind.login.max-attempts:10}") int maxAttempts,
            @Value("${metermind.login.window-seconds:300}") int windowSeconds) {
        this.redis = redis;
        this.metrics = metrics;
        this.maxAttempts = maxAttempts;
        this.windowSeconds = windowSeconds;
    }

    // Hashed, so Redis holds no email addresses.
    static String key(String tenant, String email) {
        return "mm:login:" + Tokens.hash(tenant + "|" + email.toLowerCase(Locale.ROOT));
    }

    void attempt(String tenant, String email) {
        Long attempts;
        try {
            attempts = redis.execute(COUNT, List.of(key(tenant, email)), Integer.toString(windowSeconds));
        } catch (DataAccessException e) {
            metrics.counter("metermind.login.limiter.unavailable").increment();
            LoggerFactory.getLogger(getClass()).warn("Login limiter unavailable: {}", e.getClass().getSimpleName());
            return;
        }
        if (attempts != null && attempts > maxAttempts) {
            metrics.counter("metermind.login.blocked").increment();
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_LOGIN_ATTEMPTS",
                    "Too many failed logins. Try again in a few minutes");
        }
    }

    void succeeded(String tenant, String email) {
        try {
            redis.delete(key(tenant, email));
        } catch (DataAccessException e) {
            metrics.counter("metermind.login.limiter.unavailable").increment();
        }
    }
}
