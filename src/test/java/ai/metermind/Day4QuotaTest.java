package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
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
        var replay = reserve(f, id, 3, 300);
        assertThat(replay.body().path("reason").asString()).isEqualTo("REPLAYED");
        assertThat(replay.body().path("remaining").asLong()).isEqualTo(7);
        assertThat(replay.body().path("state").asString()).isEqualTo("HELD");
        assertThat(replay.body().has("requestHash")).isFalse();
        var conflict = reserve(f, id, 4, 300);
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.body().path("code").asString()).isEqualTo("RESERVATION_CONFLICT");
    }

    /** Usage submitted with occurredAt = now, which is inside the quota's current month. */
    Reply submitNow(Fixture f, String eventId, long quantity) throws Exception {
        return submitAt(f, eventId, quantity, Instant.now().minusSeconds(5));
    }

    Reply submitAt(Fixture f, String eventId, long quantity, Instant occurredAt) throws Exception {
        String body = usageBody(f, eventId, quantity)
                .replace(f.period().plusDays(2).toInstant().toString(), occurredAt.toString());
        return call("POST", "/api/usage-events", f.token(), body);
    }

    void rebuild(Fixture f) throws Exception {
        call("POST", "/api/quotas/rebuild", f.token(),
                "{\"customerId\":\"" + f.customerId() + "\",\"metricId\":\"" + f.metricId() + "\"}");
    }

    @Test
    void directUsageUsesUpBudgetSoItCannotSkipTheQuota() throws Exception {
        var f = withQuota(10);
        String event = UUID.randomUUID().toString();
        Instant when = Instant.now().minusSeconds(5);
        assertThat(submitAt(f, event, 4, when).status()).isEqualTo(202);
        assertThat(remaining(f)).isEqualTo(6);
        // A retry of the same event is not counted twice.
        assertThat(submitAt(f, event, 4, when).body().path("duplicate").asBoolean()).isTrue();
        assertThat(remaining(f)).isEqualTo(6);

        assertThat(reserve(f, UUID.randomUUID().toString(), 7, 300).status()).isEqualTo(429);
        assertThat(reserve(f, UUID.randomUUID().toString(), 6, 300).status()).isEqualTo(200);
        // The rebuild reads the same answer from PostgreSQL: 4 in the ledger + 6 held = 10.
        rebuild(f);
        assertThat(remaining(f)).isZero();
    }

    @Test
    void directUsageThatRedisMissesBlocksReservationsUntilRebuilt() throws Exception {
        var f = withQuota(10);
        // Redis stops answering for 2.5 seconds. The usage is still stored, because PostgreSQL is the record.
        redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c ->
                c.execute("CLIENT", "PAUSE".getBytes(), "2500".getBytes()));
        assertThat(submitNow(f, UUID.randomUUID().toString(), 3).status()).isEqualTo(202);
        assertThat(count("SELECT count(*) FROM quota_recovery_queue WHERE customer_id = ?::uuid", f.customerId()))
                .isOne();

        var refused = reserve(f, UUID.randomUUID().toString(), 1, 300);
        assertThat(refused.status()).isEqualTo(503);
        assertThat(refused.body().path("code").asString()).isEqualTo("QUOTA_UNAVAILABLE");
        var status = call("GET", "/api/quotas?customerId=" + f.customerId() + "&metricId=" + f.metricId(), f.token(), null);
        assertThat(status.body().path("recoveryPending").asBoolean()).isTrue();
        assertThat(status.body().path("available").asBoolean()).isFalse();

        // Once Redis answers again, the background rebuild clears the queue and the counter includes the 3 units.
        await("rebuilt", () -> count("SELECT count(*) FROM quota_recovery_queue WHERE customer_id = ?::uuid",
                f.customerId()) == 0);
        assertThat(remaining(f)).isEqualTo(7);
        assertThat(reserve(f, UUID.randomUUID().toString(), 7, 300).status()).isEqualTo(200);
        assertThat(reserve(f, UUID.randomUUID().toString(), 1, 300).status()).isEqualTo(429);
    }

    @Test
    void commitRacingExpiryHasOneDeterministicWinner() throws Exception {
        var f = withQuota(100);
        var random = new java.util.Random(42);
        long committedUnits = 0;
        for (int round = 0; round < 10; round++) {
            String id = UUID.randomUUID().toString();
            assertThat(reserve(f, id, 1, 1).status()).isEqualTo(200);
            // Commit somewhere between just before and just after the 1-second deadline, while the sweeper runs every 50 ms.
            Thread.sleep(900 + random.nextInt(200));
            int commit = act(f, id, "commit").status();
            long usage = count("SELECT count(*) FROM usage_events WHERE event_id = ?", "rsv:" + id);
            if (commit == 200) {
                assertThat(usage).isOne();
                assertThat(count("SELECT count(*) FROM reservations WHERE reservation_id = ? AND state = 'COMMITTED'", id)).isOne();
                committedUnits++;
            } else {
                assertThat(commit).isEqualTo(409);
                assertThat(usage).isZero();
                await("expired", () -> count("SELECT count(*) FROM reservations WHERE reservation_id = ? AND state = 'EXPIRED'", id) == 1);
            }
            // A finished reservation never changes again.
            assertThat(act(f, id, "release").status()).isEqualTo(409);
        }
        System.out.println("Commit racing expiry: " + committedUnits + " rounds committed, "
                + (10 - committedUnits) + " rounds expired");
        // The live counter agrees with PostgreSQL: only committed units are still used.
        long live = remaining(f);
        rebuild(f);
        assertThat(remaining(f)).isEqualTo(live).isEqualTo(100 - committedUnits);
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
