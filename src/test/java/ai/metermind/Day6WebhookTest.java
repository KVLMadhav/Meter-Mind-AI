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
import org.junit.jupiter.api.Test;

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
}
