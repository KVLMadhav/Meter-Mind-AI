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
    private record Due(UUID id, String url, String secret, String type, String payload, int attempts) {}

    private final JdbcClient db;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final boolean allowPrivate;
    private final double backoffSeconds;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    Webhooks(JdbcClient db, ObjectMapper json, MeterRegistry metrics,
            @Value("${metermind.webhooks.allow-private}") boolean allowPrivate,
            @Value("${metermind.webhooks.backoff-seconds:5}") double backoffSeconds) {
        this.db = db;
        this.json = json;
        this.metrics = metrics;
        this.allowPrivate = allowPrivate;
        this.backoffSeconds = backoffSeconds;
    }

    /** The signing secret appears in this response only. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize(Roles.ADMIN)
    Target create(@AuthenticationPrincipal Caller c, @Valid @RequestBody NewTarget r) {
        try {
            UrlGuard.check(r.url(), allowPrivate);
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNSAFE_WEBHOOK_URL", e.getMessage());
        }
        var target = new Target(UUID.randomUUID(), r.url(), Tokens.create("whsec_"));
        db.sql("INSERT INTO webhook_targets (id, tenant_id, url, signing_secret) VALUES (?, ?, ?, ?)")
                .params(target.id(), c.tenantId(), target.url(), target.signingSecret()).update();
        return target;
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
                       attempts, http_status AS "httpStatus", last_error AS "lastError", created_at AS "createdAt"
                FROM webhook_deliveries WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 200""")
                .param(c.tenantId()).query().listOfRows();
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
                    INSERT INTO webhook_deliveries (id, tenant_id, target_id, event_type, invoice_id, payload, payload_hash)
                    VALUES (?, ?, ?, ?, ?, ?, ?)""")
                    .params(id, event.tenantId(), target, type, event.invoiceId(), payload, Tokens.hash(payload)).update();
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
                RETURNING d.id, t.url, t.signing_secret, d.event_type, d.payload, d.attempts""")
                .query((rs, n) -> new Due(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getInt(6)))
                .list().forEach(this::send);
    }

    private void send(Due due) {
        Integer status = null;
        String error = null;
        try {
            String timestamp = Long.toString(Instant.now().getEpochSecond());
            var request = HttpRequest.newBuilder(UrlGuard.check(due.url(), allowPrivate))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header("X-MeterMind-Delivery", due.id().toString())
                    .header("X-MeterMind-Event", due.type())
                    .header("X-MeterMind-Timestamp", timestamp)
                    .header("X-MeterMind-Signature", "v1=" + sign(due.secret(), timestamp, due.payload()))
                    .POST(HttpRequest.BodyPublishers.ofString(due.payload())).build();
            status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            error = e.getClass().getSimpleName();
        }
        boolean ok = status != null && status >= 200 && status < 300;
        if (!ok) metrics.counter("metermind.webhook.failures").increment();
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
