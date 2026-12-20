package ai.metermind.quota;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/** The live counter. Each Lua script runs atomically inside Redis. */
@Component
class QuotaCounter {
    record Scope(UUID tenantId, UUID customerId, UUID metricId, LocalDate period) {
        String key() { return "mm:quota:" + tenantId + ":" + customerId + ":" + metricId + ":" + period; }
    }

    static final long NO_COUNTER = -2;
    static final long DENIED = -1;

    // Returns remaining units, or -1 denied, or -2 counter unknown. Never creates a counter.
    private static final DefaultRedisScript<Long> RESERVE = new DefaultRedisScript<>("""
            if redis.call('exists', KEYS[1]) == 0 then return -2 end
            local used = tonumber(redis.call('hget', KEYS[1], 'used'))
            local limit = tonumber(redis.call('hget', KEYS[1], 'limit'))
            if not used or not limit then return -2 end
            local q = tonumber(ARGV[2])
            -- A leftover hold from a request that timed out: count this request's quantity instead.
            local old = tonumber(redis.call('hget', KEYS[1], ARGV[1]) or '0')
            if used - old + q > limit then return -1 end
            used = used - old
            redis.call('hset', KEYS[1], 'used', used)
            redis.call('hdel', KEYS[1], ARGV[1])
            redis.call('hset', KEYS[1], ARGV[1], q)
            redis.call('hincrby', KEYS[1], 'used', q)
            return limit - used - q
            """, Long.class);

    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            local q = redis.call('hget', KEYS[1], ARGV[1])
            if not q then return 0 end
            redis.call('hdel', KEYS[1], ARGV[1])
            redis.call('hincrby', KEYS[1], 'used', -tonumber(q))
            return 1
            """, Long.class);

    private static final DefaultRedisScript<Long> REPLACE = new DefaultRedisScript<>("""
            redis.call('del', KEYS[1])
            for i = 1, #ARGV, 2 do redis.call('hset', KEYS[1], ARGV[i], ARGV[i + 1]) end
            return 1
            """, Long.class);

    // Usage submitted directly (not through a reservation) still uses up budget. Only touches an existing counter:
    // when there is no counter, the next rebuild reads that usage from the ledger anyway.
    private static final DefaultRedisScript<Long> ADD_COMMITTED = new DefaultRedisScript<>("""
            if redis.call('exists', KEYS[1]) == 0 then return 0 end
            redis.call('hincrby', KEYS[1], 'used', tonumber(ARGV[1]))
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;

    QuotaCounter(StringRedisTemplate redis) { this.redis = redis; }

    long reserve(Scope scope, String reservationId, long quantity) {
        return redis.execute(RESERVE, List.of(scope.key()), "h:" + reservationId, Long.toString(quantity));
    }

    void release(Scope scope, String reservationId) {
        redis.execute(RELEASE, List.of(scope.key()), "h:" + reservationId);
    }

    void addCommitted(Scope scope, long quantity) {
        redis.execute(ADD_COMMITTED, List.of(scope.key()), Long.toString(quantity));
    }

    void replace(Scope scope, long limit, long committed, Map<String, Long> holds) {
        var args = new ArrayList<String>();
        args.add("limit");
        args.add(Long.toString(limit));
        args.add("used");
        args.add(Long.toString(committed + holds.values().stream().mapToLong(Long::longValue).sum()));
        holds.forEach((id, q) -> {
            args.add("h:" + id);
            args.add(Long.toString(q));
        });
        redis.execute(REPLACE, List.of(scope.key()), args.toArray());
    }

    void delete(Scope scope) {
        redis.delete(scope.key());
    }

    /** Null when Redis has no trustworthy counter. */
    Long remaining(Scope scope) {
        var values = redis.<String, String>opsForHash().multiGet(scope.key(), List.of("limit", "used"));
        if (values.get(0) == null || values.get(1) == null) return null;
        return Long.parseLong(values.get(0)) - Long.parseLong(values.get(1));
    }
}
