package ai.metermind.quota;

import ai.metermind.billing.Periods;
import ai.metermind.billing.UsageService;
import ai.metermind.security.Tokens;
import ai.metermind.web.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PostgreSQL is the durable record, Redis the fast atomic counter. Every failure between them
 * leaves Redis counting too much (safe) or no counter (rejects), never too little.
 * Reserving holds a shared advisory lock; rebuilding holds it exclusively.
 */
@Service
class QuotaService {
    record Reservation(UUID id, String reservationId, UUID customerId, UUID metricId, java.time.LocalDate period,
            long quantity, String state, Instant expiresAt, String requestHash, UUID usageEventId) {}

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final QuotaCounter counter;
    private final UsageService usage;
    private final MeterRegistry metrics;

    QuotaService(JdbcClient db, TransactionTemplate tx, QuotaCounter counter, UsageService usage, MeterRegistry metrics) {
        this.db = db;
        this.tx = tx;
        this.counter = counter;
        this.usage = usage;
        this.metrics = metrics;
    }

    /** The counter is removed before the limit changes, so a failure leaves no counter rather than a stale one. */
    void setLimit(QuotaCounter.Scope scope, long limit) {
        redisCall(() -> tx.executeWithoutResult(s -> {
        lock(scope, false);
        counter.delete(scope);
        try {
            db.sql("""
                    INSERT INTO quota_limits (tenant_id, customer_id, metric_id, limit_units) VALUES (?, ?, ?, ?)
                    ON CONFLICT (tenant_id, customer_id, metric_id) DO UPDATE SET limit_units = excluded.limit_units""")
                    .params(scope.tenantId(), scope.customerId(), scope.metricId(), limit).update();
        } catch (DataIntegrityViolationException e) {
            throw notFound();
        }
        load(scope);
        }));
    }

    /** Rebuild the counter from PostgreSQL. */
    void rebuild(QuotaCounter.Scope scope) {
        redisCall(() -> tx.executeWithoutResult(s -> {
            lock(scope, false);
            load(scope);
        }));
        metrics.counter("metermind.quota.decisions", "result", "rebuilt").increment();
    }

    /** A month with no held or committed units is provably zero, so its counter may be created. */
    private boolean startNewPeriod(QuotaCounter.Scope scope) {
        return redisCall(() -> tx.execute(s -> {
            lock(scope, false);
            long used = db.sql("""
                    SELECT count(*) FROM reservations WHERE tenant_id = ? AND customer_id = ? AND metric_id = ?
                    AND period_start = ? AND state IN ('HELD','COMMITTED')""")
                    .params(scope.tenantId(), scope.customerId(), scope.metricId(), scope.period()).query(Long.class).single();
            if (used > 0) return false;
            load(scope);
            return true;
        }));
    }

    private void load(QuotaCounter.Scope scope) {
            long limit = limit(scope);
            Object[] where = {scope.tenantId(), scope.customerId(), scope.metricId(), scope.period()};
            long committed = db.sql("""
                    SELECT coalesce(sum(quantity), 0) FROM reservations WHERE tenant_id = ? AND customer_id = ?
                    AND metric_id = ? AND period_start = ? AND state = 'COMMITTED'""").params(where).query(Long.class).single();
            var holds = new LinkedHashMap<String, Long>();
            db.sql("""
                    SELECT reservation_id, quantity FROM reservations WHERE tenant_id = ? AND customer_id = ?
                    AND metric_id = ? AND period_start = ? AND state = 'HELD'""").params(where)
                    .query((rs, n) -> holds.put(rs.getString(1), rs.getLong(2))).list();
            counter.replace(scope, limit, committed, holds);
    }

    Map<String, Object> status(QuotaCounter.Scope scope) {
        var out = new LinkedHashMap<String, Object>();
        out.put("limit", limit(scope));
        out.put("periodStart", scope.period().toString());
        Long remaining = null;
        try {
            remaining = counter.remaining(scope);
        } catch (DataAccessException e) {
            LoggerFactory.getLogger(getClass()).warn("Redis unavailable for quota status");
        }
        out.put("available", remaining != null);
        out.put("remaining", remaining);
        return out;
    }

    Reservation reserve(QuotaCounter.Scope scope, String reservationId, long quantity, int ttlSeconds) {
        try {
            return attempt(scope, reservationId, quantity, ttlSeconds);
        } catch (ApiException e) {
            if (e.code().equals("QUOTA_UNAVAILABLE") && startNewPeriod(scope)) {
                return attempt(scope, reservationId, quantity, ttlSeconds);
            }
            throw e;
        }
    }

    private Reservation attempt(QuotaCounter.Scope scope, String reservationId, long quantity, int ttlSeconds) {
        String hash = Tokens.hash(scope.customerId() + "|" + scope.metricId() + "|" + quantity);
        Reservation result = redisCall(() -> tx.execute(s -> {
            lock(scope, true);
            limit(scope);
            UUID id = UUID.randomUUID();
            Instant expires = Instant.now().plusSeconds(ttlSeconds);
            // A concurrent request with the same ID waits here until we commit.
            int inserted = db.sql("""
                    INSERT INTO reservations (id, tenant_id, reservation_id, customer_id, metric_id, period_start,
                        quantity, request_hash, state, expires_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'DENIED', ?) ON CONFLICT (tenant_id, reservation_id) DO NOTHING""")
                    .params(id, scope.tenantId(), reservationId, scope.customerId(), scope.metricId(), scope.period(),
                            quantity, hash, Periods.ts(expires))
                    .update();
            if (inserted == 0) {
                var existing = find(scope.tenantId(), reservationId);
                if (!existing.requestHash().equals(hash)) {
                    metrics.counter("metermind.quota.decisions", "result", "conflict").increment();
                    throw new ApiException(HttpStatus.CONFLICT, "RESERVATION_CONFLICT",
                            "This reservationId was used with different data");
                }
                metrics.counter("metermind.quota.decisions", "result", "replay").increment();
                return existing;
            }
            long remaining = counter.reserve(scope, reservationId, quantity);
            if (remaining == QuotaCounter.NO_COUNTER) {
                throw unavailable("The quota counter must be rebuilt");
            }
            String state = remaining == QuotaCounter.DENIED ? "DENIED" : "HELD";
            transition(id, state);
            metrics.counter("metermind.quota.decisions", "result", state.equals("HELD") ? "allowed" : "denied").increment();
            return find(scope.tenantId(), reservationId);
        }));
        if (result.state().equals("DENIED")) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "QUOTA_EXCEEDED", "Quota exceeded");
        }
        return result;
    }

    /** Commit records the usage exactly once. It competes with release and expiry through one conditional update. */
    Reservation commit(UUID tenantId, String reservationId, Instant occurredAt) {
        return tx.execute(s -> {
            var r = lockRow(tenantId, reservationId);
            if (r.state().equals("COMMITTED")) return r;
            if (!r.state().equals("HELD") || !r.expiresAt().isAfter(Instant.now())) {
                throw new ApiException(HttpStatus.CONFLICT, "RESERVATION_NOT_HELD",
                        "Reservation is expired or finished. If the work happened, submit it as a usage event.");
            }
            Instant when = occurredAt != null ? occurredAt : Instant.now();
            if (!Periods.of(when).equals(r.period())) {
                throw new ApiException(HttpStatus.CONFLICT, "PERIOD_MISMATCH", "occurredAt is outside the reserved month");
            }
            var accepted = usage.accept(tenantId, new UsageService.Command("rsv:" + r.reservationId(), r.customerId(),
                    r.metricId(), r.quantity(), when, Map.of()));
            db.sql("UPDATE reservations SET state = 'COMMITTED', usage_event_id = ? WHERE id = ?")
                    .params(accepted.id(), r.id()).update();
            audit(r.id(), "COMMITTED");
            return find(tenantId, reservationId);
        });
    }

    Reservation release(UUID tenantId, String reservationId) {
        return end(tenantId, reservationId, "RELEASED");
    }

    @Scheduled(fixedDelayString = "${metermind.expiry-delay-ms:1000}")
    void expire() {
        db.sql("SELECT tenant_id, reservation_id FROM reservations WHERE state = 'HELD' AND expires_at <= now() LIMIT 100")
                .query((rs, n) -> Map.entry(rs.getObject(1, UUID.class), rs.getString(2))).list()
                .forEach(e -> {
                    try {
                        end(e.getKey(), e.getValue(), "EXPIRED");
                    } catch (ApiException alreadyFinished) {
                        // Committed or released first. That winner stands.
                    }
                });
    }

    private Reservation end(UUID tenantId, String reservationId, String target) {
        var r = tx.execute(s -> {
            var current = lockRow(tenantId, reservationId);
            if (current.state().equals(target)) return current;
            if (!current.state().equals("HELD")) {
                throw new ApiException(HttpStatus.CONFLICT, "RESERVATION_NOT_HELD", "Reservation is " + current.state());
            }
            transition(current.id(), target);
            return find(tenantId, reservationId);
        });
        // Redis is touched only after PostgreSQL committed. If this fails the counter stays too high until rebuilt.
        try {
            counter.release(new QuotaCounter.Scope(tenantId, r.customerId(), r.metricId(), r.period()), reservationId);
        } catch (DataAccessException e) {
            metrics.counter("metermind.quota.decisions", "result", "redis_failure").increment();
            LoggerFactory.getLogger(getClass()).warn("Counter release failed; rebuild the quota to reclaim capacity");
        }
        return r;
    }

    private <T> T redisCall(java.util.function.Supplier<T> work) {
        try {
            return work.get();
        } catch (org.springframework.data.redis.RedisConnectionFailureException
                | org.springframework.data.redis.RedisSystemException
                | org.springframework.dao.QueryTimeoutException e) {
            metrics.counter("metermind.quota.decisions", "result", "redis_failure").increment();
            throw unavailable("The quota service is unavailable");
        }
    }

    private void redisCall(Runnable work) {
        redisCall(() -> {
            work.run();
            return null;
        });
    }

    private void lock(QuotaCounter.Scope scope, boolean shared) {
        String function = shared ? "pg_advisory_xact_lock_shared" : "pg_advisory_xact_lock";
        db.sql("SELECT " + function + "(hashtextextended(?, 0))").param(scope.key()).query((rs, n) -> 0).single();
    }

    private long limit(QuotaCounter.Scope scope) {
        return db.sql("SELECT limit_units FROM quota_limits WHERE tenant_id = ? AND customer_id = ? AND metric_id = ?")
                .params(scope.tenantId(), scope.customerId(), scope.metricId()).query(Long.class).optional()
                .orElseThrow(QuotaService::notFound);
    }

    private void transition(UUID id, String state) {
        db.sql("UPDATE reservations SET state = ? WHERE id = ?").params(state, id).update();
        audit(id, state);
    }

    private void audit(UUID id, String state) {
        db.sql("INSERT INTO reservation_audit (reservation, state) VALUES (?, ?)").params(id, state).update();
    }

    private Reservation lockRow(UUID tenantId, String reservationId) {
        db.sql("SELECT id FROM reservations WHERE tenant_id = ? AND reservation_id = ? FOR UPDATE")
                .params(tenantId, reservationId).query(UUID.class).optional().orElseThrow(QuotaService::notFound);
        return find(tenantId, reservationId);
    }

    private Reservation find(UUID tenantId, String reservationId) {
        return db.sql("SELECT * FROM reservations WHERE tenant_id = ? AND reservation_id = ?")
                .params(tenantId, reservationId)
                .query((rs, n) -> new Reservation(rs.getObject("id", UUID.class), rs.getString("reservation_id"),
                        rs.getObject("customer_id", UUID.class), rs.getObject("metric_id", UUID.class),
                        rs.getDate("period_start").toLocalDate(), rs.getLong("quantity"), rs.getString("state"),
                        rs.getTimestamp("expires_at").toInstant(), rs.getString("request_hash"),
                        rs.getObject("usage_event_id", UUID.class)))
                .single();
    }

    private static ApiException unavailable(String message) {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "QUOTA_UNAVAILABLE", message);
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Quota or reservation not found");
    }
}
