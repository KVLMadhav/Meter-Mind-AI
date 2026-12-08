package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.function.IntFunction;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

class Day4QuotaTest extends ApiTest {
    @Autowired StringRedisTemplate redis;

    Fixture withQuota(long limit) throws Exception {
        var f = fixture();
        var set = call("PUT", "/api/quotas", f.token(), "{\"customerId\":\"" + f.customerId() + "\",\"metricId\":\""
                + f.metricId() + "\",\"limit\":" + limit + "}");
        assertThat(set.status()).isEqualTo(200);
        return f;
    }

    Reply reserve(Fixture f, String id, long quantity, int ttl) throws Exception {
        return call("POST", "/api/quotas/reservations", f.token(), "{\"reservationId\":\"" + id + "\",\"customerId\":\""
                + f.customerId() + "\",\"metricId\":\"" + f.metricId() + "\",\"quantity\":" + quantity + ",\"ttlSeconds\":" + ttl + "}");
    }

    Reply act(Fixture f, String id, String action) throws Exception {
        return call("POST", "/api/quotas/reservations/" + id + "/" + action, f.token(), null);
    }

    long remaining(Fixture f) throws Exception {
        return call("GET", "/api/quotas?customerId=" + f.customerId() + "&metricId=" + f.metricId(), f.token(), null)
                .body().path("remaining").asLong();
    }

    interface Call { int run() throws Exception; }

    static List<Integer> parallel(int n, IntFunction<Call> work) {
        try (var pool = Executors.newFixedThreadPool(Math.min(n, 20))) {
            return IntStream.range(0, n).mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                try {
                    return work.apply(i).run();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, pool)).toList().stream().map(CompletableFuture::join).toList();
        }
    }

    /** Reserved usage is dated now, so the plan must cover the current month. */
    @Test
    void fiftyRequestsForTwoUnitsAllocateExactlyTwo() throws Exception {
        var f = withQuota(2);
        String prefix = UUID.randomUUID().toString();
        var results = parallel(50, i -> () -> reserve(f, prefix + i, 1, 300).status());
        assertThat(results.stream().filter(s -> s == 200).count()).isEqualTo(2);
        assertThat(results.stream().filter(s -> s == 429).count()).isEqualTo(48);
        assertThat(remaining(f)).isZero();
    }

    @Test
    void retriesDoNotReserveTwiceAndChangedRetryConflicts() throws Exception {
        var f = withQuota(10);
        String id = UUID.randomUUID().toString();
        assertThat(parallel(10, i -> () -> reserve(f, id, 3, 300).status())).containsOnly(200);
        assertThat(remaining(f)).isEqualTo(7);
        assertThat(reserve(f, id, 4, 300).status()).isEqualTo(409);
    }

    @Test
    void commitAndReleaseHaveOneWinnerAndUsageIsRecordedOnce() throws Exception {
        var f = withQuota(100);
        for (int round = 0; round < 8; round++) {
            String id = UUID.randomUUID().toString();
            reserve(f, id, 1, 300);
            var results = parallel(2, i -> () -> act(f, id, i == 0 ? "commit" : "release").status());
            assertThat(results).containsExactlyInAnyOrder(200, 409);
            long usage = count("SELECT count(*) FROM usage_events WHERE event_id = ?", "rsv:" + id);
            assertThat(usage).isEqualTo(results.get(0) == 200 ? 1 : 0);
        }
        String id = UUID.randomUUID().toString();
        reserve(f, id, 5, 300);
        assertThat(act(f, id, "commit").status()).isEqualTo(200);
        assertThat(act(f, id, "commit").status()).isEqualTo(200);
        assertThat(count("SELECT count(*) FROM usage_events WHERE event_id = ?", "rsv:" + id)).isOne();
    }

    @Test
    void expiredReservationFreesCapacityAndCannotBeCommitted() throws Exception {
        var f = withQuota(1);
        String id = UUID.randomUUID().toString();
        reserve(f, id, 1, 1);
        Thread.sleep(1100);
        assertThat(act(f, id, "commit").status()).isEqualTo(409);
        await("expiry", () -> count("SELECT count(*) FROM reservations WHERE reservation_id = ? AND state = 'EXPIRED'", id) == 1);
        assertThat(reserve(f, UUID.randomUUID().toString(), 1, 300).status()).isEqualTo(200);
    }

    @Test
    void lostCounterFailsClosedUntilRebuilt() throws Exception {
        var f = withQuota(3);
        reserve(f, UUID.randomUUID().toString(), 2, 300);
        redis.delete(redis.keys("mm:quota:*:" + f.customerId() + ":*"));
        var rejected = reserve(f, UUID.randomUUID().toString(), 1, 300);
        assertThat(rejected.status()).isEqualTo(503);
        assertThat(rejected.body().path("code").asString()).isEqualTo("QUOTA_UNAVAILABLE");
        call("POST", "/api/quotas/rebuild", f.token(),
                "{\"customerId\":\"" + f.customerId() + "\",\"metricId\":\"" + f.metricId() + "\"}");
        assertThat(remaining(f)).isEqualTo(1);
    }

    @Test
    void unresponsiveRedisGives503() throws Exception {
        var f = withQuota(3);
        redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c ->
                c.execute("CLIENT", "PAUSE".getBytes(), "2500".getBytes()));
        assertThat(reserve(f, UUID.randomUUID().toString(), 1, 300).status()).isEqualTo(503);
        Thread.sleep(2600);
        // Redis may run the timed-out command late. That can only count too much, and a rebuild corrects it.
        assertThat(remaining(f)).isBetween(2L, 3L);
        call("POST", "/api/quotas/rebuild", f.token(),
                "{\"customerId\":\"" + f.customerId() + "\",\"metricId\":\"" + f.metricId() + "\"}");
        assertThat(remaining(f)).isEqualTo(3);
    }

    @Test
    void leftoverHoldCannotUndercountALargerRetry() throws Exception {
        var f = withQuota(10);
        String id = UUID.randomUUID().toString();
        String key = redis.keys("mm:quota:*:" + f.customerId() + ":*").iterator().next();
        redis.opsForHash().put(key, "h:" + id, "1");
        redis.opsForHash().increment(key, "used", 1);
        assertThat(reserve(f, id, 4, 300).status()).isEqualTo(200);
        assertThat(remaining(f)).isEqualTo(6);
    }

    @Test
    void aMonthWithNoReservationsStartsItsOwnCounter() throws Exception {
        var f = withQuota(2);
        redis.delete(redis.keys("mm:quota:*:" + f.customerId() + ":*"));
        assertThat(reserve(f, UUID.randomUUID().toString(), 1, 300).status()).isEqualTo(200);
        assertThat(remaining(f)).isEqualTo(1);
    }

    @Test
    void otherTenantCannotTouchOurQuota() throws Exception {
        var f = withQuota(3);
        String id = UUID.randomUUID().toString();
        reserve(f, id, 1, 300);
        var other = new Fixture(token("globex", "admin@globex.test"), f.customerId(), f.metricId(), f.planId(),
                ZonedDateTime.now(ZoneOffset.UTC));
        assertThat(reserve(other, UUID.randomUUID().toString(), 1, 300).status()).isEqualTo(404);
        assertThat(act(other, id, "release").status()).isEqualTo(404);
        assertThat(remaining(f)).isEqualTo(2);
    }
}
