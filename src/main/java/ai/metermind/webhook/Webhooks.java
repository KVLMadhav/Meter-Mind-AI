package ai.metermind.webhook;

import ai.metermind.invoice.InvoiceFinalized;
import ai.metermind.security.Caller;
import ai.metermind.security.Roles;
import ai.metermind.security.Tokens;
import ai.metermind.web.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/webhooks")
public class Webhooks {
    static final int MAX_ATTEMPTS = 5;

    record NewTarget(@NotBlank @Size(max = 500) String url) {}
    record Target(UUID id, String url, String signingSecret) {}
    private record Due(UUID id, String url, byte[] encryptedSecret, String type, String payload, int attempts,
            String correlationId, UUID targetId) {}

    private final JdbcClient db;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final SecretCipher cipher;
    private final boolean allowPrivate;
    private final double backoffSeconds;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    Webhooks(JdbcClient db, ObjectMapper json, MeterRegistry metrics, SecretCipher cipher,
            @Value("${metermind.webhooks.allow-private}") boolean allowPrivate,
            @Value("${metermind.webhooks.backoff-seconds:5}") double backoffSeconds) {
        this.db = db;
        this.json = json;
        this.metrics = metrics;
        this.cipher = cipher;
        this.allowPrivate = allowPrivate;
        this.backoffSeconds = backoffSeconds;
        // How much webhook work is waiting or has given up. No tenant or target IDs as labels.
        io.micrometer.core.instrument.Gauge.builder("metermind.webhook.pending", this,
                w -> w.number("SELECT count(*) FROM webhook_deliveries WHERE status = 'PENDING'")).register(metrics);
        io.micrometer.core.instrument.Gauge.builder("metermind.webhook.failed", this,
                w -> w.number("SELECT count(*) FROM webhook_deliveries WHERE status = 'FAILED'")).register(metrics);
    }

    private double number(String sql) {
        return db.sql(sql).query(Double.class).single();
    }

    /** The signing secret appears in this response only. It is stored encrypted. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize(Roles.ADMIN)
    Target create(@AuthenticationPrincipal Caller c, @Valid @RequestBody NewTarget r) throws GeneralSecurityException {
        try {
            UrlGuard.check(r.url(), allowPrivate);
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNSAFE_WEBHOOK_URL", e.getMessage());
        }
        var target = new Target(UUID.randomUUID(), r.url(), Tokens.create("whsec_"));
        db.sql("INSERT INTO webhook_targets (id, tenant_id, url, signing_secret_enc) VALUES (?, ?, ?, ?)")
                .params(target.id(), c.tenantId(), target.url(), cipher.encrypt(target.id(), target.signingSecret())).update();
        return target;
    }

    /** The configured targets. The signing secret is never shown again after creation. */
    @GetMapping
    @PreAuthorize(Roles.ADMIN)
    List<Map<String, Object>> targets(@AuthenticationPrincipal Caller c) {
        return db.sql("SELECT id, url, active FROM webhook_targets WHERE tenant_id = ? ORDER BY url, id")
                .param(c.tenantId()).query().listOfRows();
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize(Roles.ADMIN)
    void disable(@AuthenticationPrincipal Caller c, @PathVariable UUID id) {
        if (db.sql("UPDATE webhook_targets SET active = false WHERE tenant_id = ? AND id = ?")
                .params(c.tenantId(), id).update() == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Webhook not found");
        }
    }

    @GetMapping("/deliveries")
    @PreAuthorize(Roles.BILL)
    List<Map<String, Object>> deliveries(@AuthenticationPrincipal Caller c) {
        return db.sql("""
                SELECT id, target_id AS "targetId", event_type AS "eventType", invoice_id AS "invoiceId", status,
                       attempts, http_status AS "httpStatus", last_error AS "lastError", created_at AS "createdAt",
                       delivered_at AS "deliveredAt", manual_retries AS "manualRetries", payload_hash AS "payloadHash"
                FROM webhook_deliveries WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 200""")
                .param(c.tenantId()).query().listOfRows();
    }

    /** Every attempt of one delivery, oldest first. */
    @GetMapping("/deliveries/{id}/attempts")
    @PreAuthorize(Roles.BILL)
    List<Map<String, Object>> attempts(@AuthenticationPrincipal Caller c, @PathVariable UUID id) {
        ownDelivery(c, id);
        return db.sql("""
                SELECT attempt, http_status AS "httpStatus", error, at FROM webhook_attempts
                WHERE delivery_id = ? ORDER BY attempt""").param(id).query().listOfRows();
    }

    /**
     * Sends a delivery that gave up (FAILED) once more. It keeps the same delivery ID and payload,
     * so a receiver that already processed it will recognise the duplicate.
     */
    @PostMapping("/deliveries/{id}/retry")
    @PreAuthorize(Roles.ADMIN)
    Map<String, Object> retry(@AuthenticationPrincipal Caller c, @PathVariable UUID id) {
        ownDelivery(c, id);
        int changed = db.sql("""
                UPDATE webhook_deliveries SET status = 'PENDING', next_attempt_at = now(), claim_expires_at = NULL,
                    manual_retries = manual_retries + 1
                WHERE tenant_id = ? AND id = ? AND status = 'FAILED'""").params(c.tenantId(), id).update();
        if (changed == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_FAILED", "Only a failed delivery can be retried");
        }
        return Map.of("id", id, "status", "PENDING");
    }

    // Another tenant's delivery looks exactly like a missing one.
    private void ownDelivery(Caller c, UUID id) {
        if (db.sql("SELECT count(*) FROM webhook_deliveries WHERE tenant_id = ? AND id = ?").params(c.tenantId(), id)
                .query(Long.class).single() == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Delivery not found");
        }
    }

    /** Runs inside the finalizing transaction, so a delivery exists only if the invoice was committed. */
    @EventListener
    void queue(InvoiceFinalized event) {
        String type = event.kind().equals("ADJUSTMENT") ? "invoice.adjusted" : "invoice.finalized";
        for (UUID target : db.sql("SELECT id FROM webhook_targets WHERE tenant_id = ? AND active")
                .param(event.tenantId()).query(UUID.class).list()) {
            UUID id = UUID.randomUUID();
            var body = new LinkedHashMap<String, Object>();
            body.put("deliveryId", id.toString());
            body.put("type", type);
            body.put("invoiceId", event.invoiceId().toString());
            body.put("currency", event.currency());
            body.put("total", event.total().toPlainString());
            String payload = json.writeValueAsString(body);
            db.sql("""
                    INSERT INTO webhook_deliveries (id, tenant_id, target_id, event_type, invoice_id, payload, payload_hash,
                        correlation_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")
                    .params(id, event.tenantId(), target, type, event.invoiceId(), payload, Tokens.hash(payload),
                            org.slf4j.MDC.get(ai.metermind.web.CorrelationIdFilter.KEY)).update();
        }
    }

    @Scheduled(fixedDelayString = "${metermind.webhooks.delay-ms:500}")
    void deliver() {
        db.sql("""
                UPDATE webhook_deliveries d SET claim_expires_at = now() + interval '60 seconds', attempts = d.attempts + 1
                FROM webhook_targets t
                WHERE t.id = d.target_id AND t.active AND d.id IN (
                    SELECT id FROM webhook_deliveries WHERE status = 'PENDING' AND next_attempt_at <= now()
                    AND (claim_expires_at IS NULL OR claim_expires_at < now()) LIMIT 5 FOR UPDATE SKIP LOCKED)
                RETURNING d.id, t.url, t.signing_secret_enc, d.event_type, d.payload, d.attempts, d.correlation_id,
                    t.id""")
                .query((rs, n) -> new Due(rs.getObject(1, UUID.class), rs.getString(2), rs.getBytes(3),
                        rs.getString(4), rs.getString(5), rs.getInt(6), rs.getString(7), rs.getObject(8, UUID.class)))
                .list().forEach(this::send);
    }

    private void send(Due due) {
        Integer status = null;
        String error = null;
        // Log lines of this attempt carry the correlation ID of the request that finalized the invoice.
        if (due.correlationId() != null) org.slf4j.MDC.put(ai.metermind.web.CorrelationIdFilter.KEY, due.correlationId());
        try {
            String timestamp = Long.toString(Instant.now().getEpochSecond());
            String secret = cipher.decrypt(due.targetId(), due.encryptedSecret());
            var request = HttpRequest.newBuilder(UrlGuard.check(due.url(), allowPrivate))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header("X-MeterMind-Delivery", due.id().toString())
                    .header("X-MeterMind-Event", due.type())
                    .header("X-MeterMind-Timestamp", timestamp)
                    .header("X-MeterMind-Signature", "v1=" + sign(secret, timestamp, due.payload()))
                    .header("X-Correlation-ID", due.correlationId() == null ? due.id().toString() : due.correlationId())
                    .POST(HttpRequest.BodyPublishers.ofString(due.payload())).build();
            status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            error = e.getClass().getSimpleName();
        }
        boolean ok = status != null && status >= 200 && status < 300;
        if (!ok) metrics.counter("metermind.webhook.failures").increment();
        // Only the event type and outcome are logged: never the secret or the payload.
        org.slf4j.LoggerFactory.getLogger(getClass()).info("Webhook {} attempt {}: {}", due.type(), due.attempts(),
                ok ? "delivered" : status != null ? "HTTP " + status : error);
        org.slf4j.MDC.remove(ai.metermind.web.CorrelationIdFilter.KEY);
        db.sql("INSERT INTO webhook_attempts (delivery_id, attempt, http_status, error) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING")
                .params(due.id(), due.attempts(), status, error).update();
        db.sql("""
                UPDATE webhook_deliveries SET status = ?, http_status = ?, last_error = ?, claim_expires_at = NULL,
                    next_attempt_at = now() + make_interval(secs => ?),
                    delivered_at = CASE WHEN ? THEN now() END WHERE id = ?""")
                .params(ok ? "DELIVERED" : due.attempts() >= MAX_ATTEMPTS ? "FAILED" : "PENDING", status, error,
                        backoffSeconds * Math.pow(2, due.attempts() - 1), ok, due.id())
                .update();
    }

    static String sign(String secret, String timestamp, String payload) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal((timestamp + "." + payload).getBytes(StandardCharsets.UTF_8)));
    }
}
