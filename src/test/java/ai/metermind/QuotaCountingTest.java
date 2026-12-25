package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * The live quota counter may be too high after a failure, never too low. Found by scripts/failure_drills.py:
 * killing the app between the PostgreSQL commit and the Redis increment left usage that no quota ever saw.
 */
class QuotaCountingTest extends ApiTest {
    @Autowired StringRedisTemplate redis;
    @Autowired DataSource dataSource;

    Fixture withQuota(long limit) throws Exception {
        var f = fixture();
        assertThat(call("PUT", "/api/quotas", f.token(), "{\"customerId\":\"" + f.customerId() + "\",\"metricId\":\""
                + f.metricId() + "\",\"limit\":" + limit + "}").status()).isEqualTo(200);
        return f;
    }

    String key(Fixture f) {
        return redis.keys("mm:quota:*:" + f.customerId() + ":*").iterator().next();
    }

    long used(Fixture f) {
        return Long.parseLong((String) redis.opsForHash().get(key(f), "used"));
    }

    CompletableFuture<Integer> async(java.util.concurrent.Callable<Reply> call) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return call.call().status();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    Reply submitNow(Fixture f, String event, long quantity) throws Exception {
        return call("POST", "/api/usage-events", f.token(), usageBody(f, event, quantity)
                .replace(f.period().plusDays(2).toInstant().toString(), Instant.now().minusSeconds(5).toString()));
    }

    /** The crash case, made repeatable: PostgreSQL refuses the commit after Redis has been told. */
    @Test
    void whenTheCommitFailsTheCounterIsTooHighNeverTooLow() throws Exception {
        var f = withQuota(100);
        String event = "commitfail-" + UUID.randomUUID();
        // A deferred trigger runs at COMMIT, which is as late as a failure can be.
        db.sql("CREATE OR REPLACE FUNCTION test_commit_fail() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "IF NEW.event_id LIKE 'commitfail-%' THEN RAISE EXCEPTION 'forced at commit'; END IF; RETURN NULL; END $$").update();
        db.sql("CREATE CONSTRAINT TRIGGER test_commit_fail AFTER INSERT ON usage_events DEFERRABLE INITIALLY DEFERRED "
                + "FOR EACH ROW EXECUTE FUNCTION test_commit_fail()").update();
        try {
            assertThat(submitNow(f, event, 7).status()).isEqualTo(500);
        } finally {
            db.sql("DROP TRIGGER test_commit_fail ON usage_events").update();
        }
        assertThat(count("SELECT count(*) FROM usage_events WHERE event_id = ?", event)).isZero();
        assertThat(used(f)).isEqualTo(7);
        call("POST", "/api/quotas/rebuild", f.token(),
                "{\"customerId\":\"" + f.customerId() + "\",\"metricId\":\"" + f.metricId() + "\"}");
        assertThat(used(f)).isZero();
    }

    /** While a rebuild is reading PostgreSQL, direct usage and commits wait, so neither can be overwritten. */
    @Test
    void directUsageAndCommitsWaitForARebuild() throws Exception {
        var f = withQuota(100);
        String reservation = UUID.randomUUID().toString();
        assertThat(call("POST", "/api/quotas/reservations", f.token(), "{\"reservationId\":\"" + reservation
                + "\",\"customerId\":\"" + f.customerId() + "\",\"metricId\":\"" + f.metricId() + "\",\"quantity\":2}").status())
                .isEqualTo(200);
        String event = UUID.randomUUID().toString();
        CompletableFuture<Integer> usage;
        CompletableFuture<Integer> commit;
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            // The same lock a rebuild takes.
            try (var lock = connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
                lock.setString(1, key(f));
                lock.execute();
            }
            usage = async(() -> submitNow(f, event, 5));
            commit = async(() -> call("POST", "/api/quotas/reservations/" + reservation + "/commit", f.token(), null));
            TimeUnit.MILLISECONDS.sleep(700);
            assertThat(usage.isDone()).isFalse();
            assertThat(commit.isDone()).isFalse();
            assertThat(used(f)).isEqualTo(2);
            connection.rollback();
        }
        assertThat(usage.join()).isEqualTo(202);
        assertThat(commit.join()).isEqualTo(200);
        assertThat(used(f)).isEqualTo(7);
    }

    @Test
    void usageWithoutAQuotaCreatesNoCounter() throws Exception {
        var f = fixture();
        assertThat(submitNow(f, UUID.randomUUID().toString(), 5).status()).isEqualTo(202);
        assertThat(redis.keys("mm:quota:*:" + f.customerId() + ":*")).isEmpty();
    }
}
