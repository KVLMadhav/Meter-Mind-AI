package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.metermind.webhook.UrlGuard;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

class Day6WebhookTest extends ApiTest {
    record Got(String delivery, String timestamp, String signature, String body) {}

    @Test
    void signedDeliveryRetriesWithoutIssuingASecondInvoice() throws Exception {
        List<Got> received = new CopyOnWriteArrayList<>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", ex -> {
            var h = ex.getRequestHeaders();
            received.add(new Got(h.getFirst("X-MeterMind-Delivery"), h.getFirst("X-MeterMind-Timestamp"),
                    h.getFirst("X-MeterMind-Signature"), new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            ex.sendResponseHeaders(received.size() == 1 ? 500 : 200, -1);
            ex.close();
        });
        server.start();
        var f = fixture();
        String targetId = null;
        try {
            var target = call("POST", "/api/webhooks", f.token(),
                    "{\"url\":\"http://127.0.0.1:" + server.getAddress().getPort() + "/hook\"}");
            assertThat(target.status()).isEqualTo(201);
            targetId = target.body().path("id").asString();
            submit(f, UUID.randomUUID().toString(), 12000);
            await("aggregation", () -> count("SELECT count(*) FROM usage_aggregates WHERE customer_id = ?::uuid", f.customerId()) == 1);
            String id = call("POST", "/api/invoices", f.token(), "{\"customerId\":\"" + f.customerId() + "\",\"metricId\":\""
                    + f.metricId() + "\",\"periodStart\":\"" + f.period().toLocalDate() + "\"}").body().path("id").asString();
            call("POST", "/api/invoices/" + id + "/reconcile", f.token(), null);
            call("POST", "/api/invoices/" + id + "/finalize", f.token(), null);
            await("two attempts", () -> count("SELECT count(*) FROM webhook_deliveries WHERE invoice_id = ?::uuid AND status = 'DELIVERED'", id) == 1);

            assertThat(received).hasSize(2);
            assertThat(received.get(0).delivery()).isEqualTo(received.get(1).delivery());
            var got = received.get(1);
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(target.body().path("signingSecret").asString().getBytes(), "HmacSHA256"));
            assertThat(got.signature()).isEqualTo("v1=" + HexFormat.of()
                    .formatHex(mac.doFinal((got.timestamp() + "." + got.body()).getBytes(StandardCharsets.UTF_8))));
            assertThat(count("SELECT count(*) FROM invoices WHERE customer_id = ?::uuid", f.customerId())).isOne();
            // The signature above was made with this secret, but the database only holds an encrypted copy.
            assertThat(count("""
                    SELECT count(*) FROM webhook_targets t WHERE id = ?::uuid AND length(signing_secret_enc) > 29
                    AND position(?::bytea IN signing_secret_enc) = 0 AND t::text NOT LIKE '%whsec_%'""",
                    targetId, target.body().path("signingSecret").asString())).isOne();
        } finally {
            if (targetId != null) call("DELETE", "/api/webhooks/" + targetId, f.token(), null);
            server.stop(0);
        }
    }

    @Test
    void unsafeDestinationsAreRejected() {
        for (String url : new String[] {"http://example.com", "https://127.0.0.1/x", "https://localhost/x",
                "https://10.0.0.5/x", "https://192.168.1.1/x", "https://169.254.169.254/latest", "https://[::1]/x",
                "https://[fd00::1]/x", "https://100.64.0.1/x", "https://user:pw@8.8.8.8/x", "ftp://8.8.8.8/x", "https://0.0.0.0/"}) {
            assertThatThrownBy(() -> UrlGuard.check(url, false)).as(url).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(UrlGuard.check("https://8.8.8.8/hook", false).getHost()).isEqualTo("8.8.8.8");
    }

    @Test
    void onlyAdminsConfigureWebhooksAndMetricsAreExposed() throws Exception {
        assertThat(call("POST", "/api/webhooks", token("acme", "viewer@acme.test"), "{\"url\":\"https://8.8.8.8\"}").status())
                .isEqualTo(403);
        var response = http.send(java.net.http.HttpRequest.newBuilder(uri("/actuator/prometheus")).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(response.body()).contains("metermind_outbox_pending");
        assertThat(call("GET", "/api/auth/me", token("acme", "viewer@acme.test"), null).body().path("role").asString())
                .isEqualTo("VIEWER");
    }

    /** A customer with 12,000 units last month, drafted, reconciled and finalized. Returns the invoice ID. */
    String finalizedInvoice(Fixture f, String correlationId) throws Exception {
        submit(f, UUID.randomUUID().toString(), 12000);
        await("aggregation", () -> count("SELECT count(*) FROM usage_aggregates WHERE customer_id = ?::uuid", f.customerId()) == 1);
        String id = call("POST", "/api/invoices", f.token(), "{\"customerId\":\"" + f.customerId() + "\",\"metricId\":\""
                + f.metricId() + "\",\"periodStart\":\"" + f.period().toLocalDate() + "\"}").body().path("id").asString();
        call("POST", "/api/invoices/" + id + "/reconcile", f.token(), null);
        assertThat(call("POST", "/api/invoices/" + id + "/finalize", f.token(), null, correlationId).status()).isEqualTo(200);
        return id;
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void deliveryCarriesTheCorrelationIdAndTheSecretIsNeverShownAgain(CapturedOutput output) throws Exception {
        List<String> correlation = new CopyOnWriteArrayList<>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", ex -> {
            correlation.add(ex.getRequestHeaders().getFirst("X-Correlation-ID"));
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        server.start();
        var f = fixture();
        String targetId = null;
        try {
            var target = call("POST", "/api/webhooks", f.token(),
                    "{\"url\":\"http://127.0.0.1:" + server.getAddress().getPort() + "/hook\"}");
            targetId = target.body().path("id").asString();
            String secret = target.body().path("signingSecret").asString();
            assertThat(secret).startsWith("whsec_");

            String invoice = finalizedInvoice(f, "day6-trace-1");
            await("delivered", () -> count("SELECT count(*) FROM webhook_deliveries WHERE invoice_id = ?::uuid AND status = 'DELIVERED'", invoice) == 1);
            assertThat(correlation).containsExactly("day6-trace-1");

            var list = call("GET", "/api/webhooks", f.token(), null);
            assertThat(list.status()).isEqualTo(200);
            assertThat(list.body().toString()).contains(targetId).doesNotContain(secret).doesNotContain("signingSecret");
            assertThat(call("GET", "/api/webhooks", token("acme", "viewer@acme.test"), null).status()).isEqualTo(403);
            assertThat(call("GET", "/api/webhooks", token("globex", "admin@globex.test"), null).body().toString())
                    .doesNotContain(targetId);
            assertThat(output.getAll()).doesNotContain(secret).contains("Webhook invoice.finalized attempt 1: delivered");
        } finally {
            if (targetId != null) call("DELETE", "/api/webhooks/" + targetId, f.token(), null);
            server.stop(0);
        }
    }

    @Test
    void failedDeliveryCanBeRetriedByAnAdminWithTheSameDeliveryId() throws Exception {
        var healthy = new AtomicBoolean(false);
        List<String> deliveries = new CopyOnWriteArrayList<>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", ex -> {
            deliveries.add(ex.getRequestHeaders().getFirst("X-MeterMind-Delivery"));
            ex.sendResponseHeaders(healthy.get() ? 204 : 503, -1);
            ex.close();
        });
        server.start();
        var f = fixture();
        String targetId = null;
        try {
            targetId = call("POST", "/api/webhooks", f.token(),
                    "{\"url\":\"http://127.0.0.1:" + server.getAddress().getPort() + "/hook\"}").body().path("id").asString();
            String invoice = finalizedInvoice(f, null);
            // Five attempts, all refused by the receiver, then the delivery gives up.
            await("failed", () -> count("SELECT count(*) FROM webhook_deliveries WHERE invoice_id = ?::uuid AND status = 'FAILED'", invoice) == 1);
            String delivery = db.sql("SELECT id::text FROM webhook_deliveries WHERE invoice_id = ?::uuid").param(invoice)
                    .query(String.class).single();
            assertThat(call("GET", "/api/webhooks/deliveries/" + delivery + "/attempts", f.token(), null).body().size()).isEqualTo(5);

            assertThat(call("POST", "/api/webhooks/deliveries/" + delivery + "/retry", token("acme", "viewer@acme.test"), null)
                    .status()).isEqualTo(403);
            assertThat(call("POST", "/api/webhooks/deliveries/" + delivery + "/retry", token("globex", "admin@globex.test"), null)
                    .status()).isEqualTo(404);

            healthy.set(true);
            assertThat(call("POST", "/api/webhooks/deliveries/" + delivery + "/retry", f.token(), null).status()).isEqualTo(200);
            await("delivered", () -> count("SELECT count(*) FROM webhook_deliveries WHERE invoice_id = ?::uuid AND status = 'DELIVERED'", invoice) == 1);
            assertThat(call("POST", "/api/webhooks/deliveries/" + delivery + "/retry", f.token(), null).body().path("code")
                    .asString()).isEqualTo("NOT_FAILED");

            // Six attempts in all, every one with the same delivery ID, and still one invoice.
            assertThat(deliveries).hasSize(6).containsOnly(delivery);
            assertThat(count("SELECT count(*) FROM invoices WHERE customer_id = ?::uuid", f.customerId())).isOne();
        } finally {
            if (targetId != null) call("DELETE", "/api/webhooks/" + targetId, f.token(), null);
            server.stop(0);
        }
    }

    @Test
    void redirectsAreNotFollowed() throws Exception {
        var elsewhere = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", ex -> {
            ex.getResponseHeaders().add("Location", "/elsewhere");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.createContext("/elsewhere", ex -> {
            elsewhere.incrementAndGet();
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        server.start();
        var f = fixture();
        String targetId = null;
        try {
            targetId = call("POST", "/api/webhooks", f.token(),
                    "{\"url\":\"http://127.0.0.1:" + server.getAddress().getPort() + "/hook\"}").body().path("id").asString();
            String invoice = finalizedInvoice(f, null);
            await("first attempt", () -> count("""
                    SELECT count(*) FROM webhook_attempts a JOIN webhook_deliveries d ON d.id = a.delivery_id
                    WHERE d.invoice_id = ?::uuid AND a.http_status = 302""", invoice) >= 1);
            assertThat(elsewhere.get()).isZero();
            assertThat(count("SELECT count(*) FROM webhook_deliveries WHERE invoice_id = ?::uuid AND status = 'DELIVERED'", invoice))
                    .isZero();
        } finally {
            if (targetId != null) call("DELETE", "/api/webhooks/" + targetId, f.token(), null);
            server.stop(0);
        }
    }
}
