package ai.metermind.quota;

import ai.metermind.billing.Periods;
import ai.metermind.billing.UsageService;
import ai.metermind.security.Tokens;
import ai.metermind.web.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Quota reservations. PostgreSQL is the durable record; Redis is the fast counter that makes
 * "check the remaining budget and take some" one atomic step.
 *
 * Consumed budget = all usage in the ledger for the month + reservations still HELD.
 *
 * Every failure between Redis and PostgreSQL leaves the counter counting too much (safe, fixed by a rebuild)
 * or marks the scope in quota_recovery_queue. While a scope is queued, new reservations get 503 until the
 * counter is rebuilt from PostgreSQL. A counter is never guessed or started at zero unless PostgreSQL proves zero.
 *
 * Locking: everything that adds consumption (reserve, commit, direct usage) holds a shared advisory lock on the
 * scope until its transaction ends; rebuilding holds it exclusively. So a rebuild never reads PostgreSQL in the
 * middle of one of them, and never overwrites an increment it did not see.
 */
@Service
public class QuotaService {
    private static final Logger log = LoggerFactory.getLogger(QuotaService.class);

    record Reservation(UUID id, String reservationId, UUID customerId, UUID metricId, LocalDate period,
            long quantity, String state, Instant expiresAt, String requestHash, UUID usageEventId) {}

    /** What the API returns: the reservation, what is left (when Redis can say), and why this answer. */
    record Decision(String reservationId, UUID customerId, UUID metricId, LocalDate period, long quantity,
            String state, Instant expiresAt, UUID usageEventId, Long remaining, String reason) {}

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

    // ---------------------------------------------------------------- limits, rebuild, status

    /** The counter is removed before the limit changes, so a failure leaves no counter rather than a stale one. */
    void setLimit(QuotaCounter.Scope scope, long limit) {
        withRedis(() -> tx.executeWithoutResult(s -> {
            lockScope(scope, false);
            counter.delete(scope);
            try {
                db.sql("""
                        INSERT INTO quota_limits (tenant_id, customer_id, metric_id, limit_units) VALUES (?, ?, ?, ?)
                        ON CONFLICT (tenant_id, customer_id, metric_id) DO UPDATE SET limit_units = excluded.limit_units""")
                        .params(scope.tenantId(), scope.customerId(), scope.metricId(), limit).update();
            } catch (DataIntegrityViolationException e) {
                throw notFound();
            }
            loadCounterFromDatabase(scope);
        }));
    }

    /** Rebuild the counter from PostgreSQL and clear any recovery entry for the scope. */
    void rebuild(QuotaCounter.Scope scope) {
        withRedis(() -> tx.executeWithoutResult(s -> {
            lockScope(scope, false);
            loadCounterFromDatabase(scope);
            db.sql("""
                    DELETE FROM quota_recovery_queue
                    WHERE tenant_id = ? AND customer_id = ? AND metric_id = ? AND period_start = ?""")
                    .params(scope.tenantId(), scope.customerId(), scope.metricId(), scope.period()).update();
        }));
        metrics.counter("metermind.quota.decisions", "result", "rebuilt").increment();
    }

    private void loadCounterFromDatabase(QuotaCounter.Scope scope) {
        long limit = limit(scope);
        Object[] where = {scope.tenantId(), scope.customerId(), scope.metricId(), scope.period()};
        // Committed consumption is the ledger itself: committed reservations and directly submitted usage.
        long committed = db.sql("""
                SELECT coalesce(sum(quantity), 0) FROM usage_events
                WHERE tenant_id = ? AND customer_id = ? AND metric_id = ? AND period_start = ?""")
                .params(where).query(Long.class).single();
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
        String recovery = recoveryReason(scope);
        Long remaining = recovery == null ? remainingOrNull(scope) : null;
        out.put("available", remaining != null);
        out.put("remaining", remaining);
        out.put("recoveryPending", recovery != null);
        out.put("recoveryReason", recovery);
        return out;
    }

    // ---------------------------------------------------------------- reserve

    Decision reserve(QuotaCounter.Scope scope, String reservationId, long quantity, int ttlSeconds) {
        try {
            var result = attempt(scope, reservationId, quantity, ttlSeconds);
            return decision(scope.tenantId(), result.reservation(), result.replay() ? "REPLAYED" : "RESERVED");
        } catch (ApiException e) {
            // A brand-new month has no counter yet. If PostgreSQL proves nothing was used, start it and try again.
            if (e.code().equals("QUOTA_UNAVAILABLE") && recoveryReason(scope) == null && startNewPeriod(scope)) {
                var result = attempt(scope, reservationId, quantity, ttlSeconds);
                return decision(scope.tenantId(), result.reservation(), result.replay() ? "REPLAYED" : "RESERVED");
            }
            throw e;
        }
    }

    /** One reserve attempt, and whether it only replayed a reservation made earlier with the same ID. */
    private record Attempt(Reservation reservation, boolean replay) {}

    /** A month with no usage and no held reservations is provably zero, so its counter may be created. */
    private boolean startNewPeriod(QuotaCounter.Scope scope) {
        return withRedis(() -> tx.execute(s -> {
            lockScope(scope, false);
            Object[] where = {scope.tenantId(), scope.customerId(), scope.metricId(), scope.period()};
            long usedBefore = db.sql("""
                    SELECT (SELECT count(*) FROM usage_events WHERE tenant_id = ? AND customer_id = ?
                            AND metric_id = ? AND period_start = ?)
                         + (SELECT count(*) FROM reservations WHERE tenant_id = ? AND customer_id = ?
                            AND metric_id = ? AND period_start = ? AND state = 'HELD')""")
                    .params(where[0], where[1], where[2], where[3], where[0], where[1], where[2], where[3])
                    .query(Long.class).single();
            if (usedBefore > 0) return false;
            loadCounterFromDatabase(scope);
            return true;
        }));
    }

    private Attempt attempt(QuotaCounter.Scope scope, String reservationId, long quantity, int ttlSeconds) {
        String hash = Tokens.hash(scope.customerId() + "|" + scope.metricId() + "|" + quantity);
        Attempt result;
        try {
            result = withRedis(() -> tx.execute(s -> {
                lockScope(scope, true);
                limit(scope);
                UUID id = UUID.randomUUID();
                Instant expires = Instant.now().plusSeconds(ttlSeconds);
                // A concurrent request with the same ID waits on this insert until we commit.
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
                    return new Attempt(existing, true);
                }
                // Fail closed: a queued scope may have a counter that is too low.
                if (recoveryReason(scope) != null) {
                    throw unavailable("The quota counter is being rebuilt");
                }
                long remaining = counter.reserve(scope, reservationId, quantity);
                if (remaining == QuotaCounter.NO_COUNTER) {
                    throw unavailable("The quota counter must be rebuilt");
                }
                String state = remaining == QuotaCounter.DENIED ? "DENIED" : "HELD";
                transition(id, state);
                metrics.counter("metermind.quota.decisions", "result", state.equals("HELD") ? "allowed" : "denied")
                        .increment();
                return new Attempt(find(scope.tenantId(), reservationId), false);
            }));
        } catch (ApiException e) {
            if (e.code().equals("QUOTA_UNAVAILABLE") && recoveryReason(scope) == null) {
                // Redis errors and missing counters get rebuilt in the background by reconcile().
                // A brand-new month is the exception: reserve() starts it at once without queueing.
                boolean redisError = e.getMessage().equals(REDIS_DOWN);
                if (redisError || !provablyEmpty(scope)) {
                    queueRecovery(scope, redisError ? "REDIS_ERROR" : "COUNTER_MISSING", e.getMessage());
                }
            }
            throw e;
        }
        if (result.reservation().state().equals("DENIED")) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "QUOTA_EXCEEDED", "Quota exceeded");
        }
        return result;
    }

    private boolean provablyEmpty(QuotaCounter.Scope scope) {
        return db.sql("""
                SELECT NOT EXISTS (SELECT 1 FROM usage_events WHERE tenant_id = ? AND customer_id = ? AND metric_id = ?
                                   AND period_start = ?)
                   AND NOT EXISTS (SELECT 1 FROM reservations WHERE tenant_id = ? AND customer_id = ? AND metric_id = ?
                                   AND period_start = ? AND state = 'HELD')""")
                .params(scope.tenantId(), scope.customerId(), scope.metricId(), scope.period(),
                        scope.tenantId(), scope.customerId(), scope.metricId(), scope.period())
                .query(Boolean.class).single();
    }

    // ---------------------------------------------------------------- commit, release, expiry

    /**
     * Commit records the usage exactly once. Commit, release and expiry all lock the same reservation row,
     * so whichever gets the lock first wins and the others see the final state.
     * A commit after expires_at is refused even if the sweeper has not run yet: the deadline decides, not timing.
     */
    Decision commit(UUID tenantId, String reservationId, Instant occurredAt) {
        var result = tx.execute(s -> {
            var r = lockRow(tenantId, reservationId);
            if (r.state().equals("COMMITTED")) return Map.entry(r, "ALREADY_COMMITTED");
            // A rebuild reads the ledger and the held reservations in two queries. Without this lock, a commit
            // between them would be missing from both, and the counter would come out too low.
            lockScope(new QuotaCounter.Scope(tenantId, r.customerId(), r.metricId(), r.period()), true);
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
            return Map.entry(find(tenantId, reservationId), "COMMITTED");
        });
        // The Redis hold stays in "used": a committed hold is now consumption, so the counter needs no change.
        return decision(tenantId, result.getKey(), result.getValue());
    }

    Decision release(UUID tenantId, String reservationId) {
        var r = end(tenantId, reservationId, "RELEASED");
        return decision(tenantId, r.getKey(), r.getValue() ? "RELEASED" : "ALREADY_RELEASED");
    }

    @Scheduled(fixedDelayString = "${metermind.expiry-delay-ms:1000}")
    void expire() {
        db.sql("SELECT tenant_id, reservation_id FROM reservations WHERE state = 'HELD' AND expires_at <= now() LIMIT 100")
                .query((rs, n) -> Map.entry(rs.getObject(1, UUID.class), rs.getString(2))).list()
                .forEach(e -> {
                    try {
                        if (end(e.getKey(), e.getValue(), "EXPIRED").getValue()) {
                            metrics.counter("metermind.quota.decisions", "result", "expired").increment();
                        }
                    } catch (ApiException alreadyFinished) {
                        // Committed or released first. That winner stands.
                    }
                });
    }

    /** Moves a HELD reservation to RELEASED or EXPIRED. Returns the row and whether this call changed it. */
    private Map.Entry<Reservation, Boolean> end(UUID tenantId, String reservationId, String target) {
        var result = tx.execute(s -> {
            var current = lockRow(tenantId, reservationId);
            if (current.state().equals(target)) return Map.entry(current, false);
            if (!current.state().equals("HELD")) {
                throw new ApiException(HttpStatus.CONFLICT, "RESERVATION_NOT_HELD", "Reservation is " + current.state());
            }
            transition(current.id(), target);
            return Map.entry(find(tenantId, reservationId), true);
        });
        if (result.getValue()) {
            // Redis is touched only after PostgreSQL committed. If this fails the counter stays too high,
            // so the scope is queued and rebuilt.
            var r = result.getKey();
            var scope = new QuotaCounter.Scope(tenantId, r.customerId(), r.metricId(), r.period());
            try {
                counter.release(scope, reservationId);
            } catch (DataAccessException e) {
                metrics.counter("metermind.quota.decisions", "result", "redis_failure").increment();
                queueRecovery(scope, "RELEASE_NOT_APPLIED", e.getClass().getSimpleName());
            }
        }
        return result;
    }

    // ---------------------------------------------------------------- direct usage

    /**
     * Stores usage sent directly (not through a reservation) and counts it against the quota. The usage has
     * already happened, so it is never refused, but later reservations see less room.
     *
     * Redis is incremented before PostgreSQL commits. A crash between the two leaves the counter too high
     * (safe, fixed by a rebuild). The other order would leave it too low, which allows over-reservation, and
     * nothing would notice: a retry of the event is a duplicate and is not counted again.
     * If Redis cannot be updated, the scope is queued in the same transaction and reservations are refused
     * until it is rebuilt.
     */
    public UsageService.Accepted acceptDirectUsage(UUID tenantId, UsageService.Command cmd) {
        var scope = new QuotaCounter.Scope(tenantId, cmd.customerId(), cmd.metricId(), Periods.of(cmd.occurredAt()));
        return tx.execute(s -> {
            lockScope(scope, true);
            var accepted = usage.accept(tenantId, cmd);
            if (!accepted.duplicate() && hasLimit(scope)) {
                try {
                    counter.addCommitted(scope, cmd.quantity());
                } catch (DataAccessException e) {
                    metrics.counter("metermind.quota.decisions", "result", "redis_failure").increment();
                    queueRecovery(scope, "DIRECT_USAGE_NOT_COUNTED", e.getClass().getSimpleName());
                }
            }
            return accepted;
        });
    }

    private boolean hasLimit(QuotaCounter.Scope scope) {
        return db.sql("""
                SELECT EXISTS (SELECT 1 FROM quota_limits WHERE tenant_id = ? AND customer_id = ? AND metric_id = ?)""")
                .params(scope.tenantId(), scope.customerId(), scope.metricId()).query(Boolean.class).single();
    }

    // ---------------------------------------------------------------- recovery queue

    private void queueRecovery(QuotaCounter.Scope scope, String reason, String error) {
        // Only scopes that have a quota can have a counter worth rebuilding.
        int queued = db.sql("""
                INSERT INTO quota_recovery_queue (tenant_id, customer_id, metric_id, period_start, reason, last_error)
                SELECT tenant_id, customer_id, metric_id, ?, ?, ? FROM quota_limits
                WHERE tenant_id = ? AND customer_id = ? AND metric_id = ?
                ON CONFLICT (tenant_id, customer_id, metric_id, period_start)
                DO UPDATE SET reason = excluded.reason, last_error = excluded.last_error""")
                .params(scope.period(), reason, error, scope.tenantId(), scope.customerId(), scope.metricId())
                .update();
        if (queued > 0) {
            metrics.counter("metermind.quota.decisions", "result", "recovery_required").increment();
            log.warn("Quota counter queued for rebuild: {}", reason);
        }
    }

    private String recoveryReason(QuotaCounter.Scope scope) {
        return db.sql("""
                SELECT reason FROM quota_recovery_queue
                WHERE tenant_id = ? AND customer_id = ? AND metric_id = ? AND period_start = ?""")
                .params(scope.tenantId(), scope.customerId(), scope.metricId(), scope.period())
                .query(String.class).optional().orElse(null);
    }

    /** Rebuilds every queued counter. When Redis is still down the entry stays and is tried again later. */
    @Scheduled(fixedDelayString = "${metermind.quota-reconcile-ms:2000}")
    void reconcile() {
        List<QuotaCounter.Scope> queued = db.sql("""
                SELECT tenant_id, customer_id, metric_id, period_start FROM quota_recovery_queue
                ORDER BY queued_at LIMIT 50""")
                .query((rs, n) -> new QuotaCounter.Scope(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class), rs.getDate(4).toLocalDate()))
                .list();
        for (var scope : queued) {
            try {
                rebuild(scope);
                log.info("Quota counter rebuilt from PostgreSQL");
            } catch (ApiException e) {
                metrics.counter("metermind.quota.decisions", "result", "rebuild_failed").increment();
                db.sql("""
                        UPDATE quota_recovery_queue SET attempts = attempts + 1, last_error = ?
                        WHERE tenant_id = ? AND customer_id = ? AND metric_id = ? AND period_start = ?""")
                        .params(e.code(), scope.tenantId(), scope.customerId(), scope.metricId(), scope.period())
                        .update();
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private static final String REDIS_DOWN = "The quota service is unavailable";

    private <T> T withRedis(java.util.function.Supplier<T> work) {
        try {
            return work.get();
        } catch (RedisConnectionFailureException | RedisSystemException | QueryTimeoutException e) {
            metrics.counter("metermind.quota.decisions", "result", "redis_failure").increment();
            throw unavailable(REDIS_DOWN);
        }
    }

    private void withRedis(Runnable work) {
        withRedis(() -> {
            work.run();
            return null;
        });
    }

    private Decision decision(UUID tenantId, Reservation r, String reason) {
        var scope = new QuotaCounter.Scope(tenantId, r.customerId(), r.metricId(), r.period());
        Long remaining = recoveryReason(scope) == null ? remainingOrNull(scope) : null;
        return new Decision(r.reservationId(), r.customerId(), r.metricId(), r.period(), r.quantity(), r.state(),
                r.expiresAt(), r.usageEventId(), remaining, reason);
    }

    // Remaining capacity, or null when Redis cannot answer. Never shown as a guess.
    private Long remainingOrNull(QuotaCounter.Scope scope) {
        try {
            Long left = counter.remaining(scope);
            return left == null ? null : Math.max(0, left);
        } catch (DataAccessException e) {
            log.warn("Redis unavailable for quota status");
            return null;
        }
    }

    private void lockScope(QuotaCounter.Scope scope, boolean shared) {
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
