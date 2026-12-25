package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Real HTTP against real services. Point TEST_DB_URL at a scratch database. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=${TEST_DB_URL:jdbc:postgresql://localhost:5432/metermind_test}",
        "metermind.seed-demo=true", "metermind.topic=metermind.usage.test", "spring.kafka.consumer.group-id=metermind-test", "metermind.webhooks.allow-private=true", "metermind.webhooks.backoff-seconds=0", "metermind.demo-password=test-only-password",
        "metermind.expiry-delay-ms=50", "metermind.quota-reconcile-ms=200"})
abstract class ApiTest {
    static final String PASSWORD = "test-only-password";
    /** A new random key for every test run, so no key is ever committed. */
    static final String SECRET_KEY = java.util.Base64.getEncoder().encodeToString(new java.security.SecureRandom().generateSeed(32));

    @DynamicPropertySource
    static void webhookSecretKey(DynamicPropertyRegistry registry) {
        registry.add("metermind.webhooks.secret-key", () -> SECRET_KEY);
    }

    @Value("${local.server.port}") int port;
    @Autowired JdbcClient db;

    final HttpClient http = HttpClient.newHttpClient();
    final ObjectMapper json = new ObjectMapper();

    record Reply(int status, JsonNode body, String correlationId) {}

    /** A customer subscribed to the standard plan: 1,000 free, up to 10,000 at 0.10, then 0.07. */
    record Fixture(String token, String customerId, String metricId, String planId, ZonedDateTime period) {}

    Fixture fixture() throws Exception {
        String token = token("acme", "admin@acme.test");
        String unique = UUID.randomUUID().toString().substring(0, 8);
        String customer = created(token, "/api/customers", "{\"externalRef\":\"" + unique + "\",\"name\":\"Initech " + unique + "\"}");
        String metric = created(token, "/api/metrics", "{\"code\":\"ai_requests_" + unique + "\",\"unit\":\"request\"}");
        String plan = created(token, "/api/plans", "{\"planCode\":\"std-" + unique + "\",\"version\":1,\"metricId\":\"" + metric
                + "\",\"currency\":\"INR\",\"tiers\":[{\"upTo\":1000,\"unitPrice\":0},{\"upTo\":10000,\"unitPrice\":0.10},{\"unitPrice\":0.07}]}");
        // Last month, so the period has ended and can be invoiced.
        ZonedDateTime period = ZonedDateTime.now(ZoneOffset.UTC).withDayOfMonth(1).toLocalDate()
                .atStartOfDay(ZoneOffset.UTC).minusMonths(1);
        created(token, "/api/subscriptions", "{\"customerId\":\"" + customer + "\",\"planVersionId\":\"" + plan
                + "\",\"startsAt\":\"" + period.toInstant() + "\"}");
        return new Fixture(token, customer, metric, plan, period);
    }

    String usageBody(Fixture f, String eventId, long quantity) {
        return "{\"eventId\":\"" + eventId + "\",\"customerId\":\"" + f.customerId() + "\",\"metricId\":\"" + f.metricId()
                + "\",\"quantity\":" + quantity + ",\"occurredAt\":\"" + f.period().plusDays(2).toInstant() + "\"}";
    }

    Reply submit(Fixture f, String eventId, long quantity) throws Exception {
        return call("POST", "/api/usage-events", f.token(), usageBody(f, eventId, quantity));
    }

    String created(String token, String path, String body) throws Exception {
        Reply reply = call("POST", path, token, body);
        assertThat(reply.status()).as(path + " " + reply.body()).isEqualTo(201);
        return reply.body().path("id").asString();
    }

    String token(String tenant, String email) throws Exception {
        return login(tenant, email).path("accessToken").asString();
    }

    JsonNode login(String tenant, String email) throws Exception {
        Reply reply = call("POST", "/api/auth/login", null,
                "{\"tenant\":\"" + tenant + "\",\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(reply.status()).isEqualTo(200);
        return reply.body();
    }

    Reply refresh(String token) throws Exception {
        return call("POST", "/api/auth/refresh", null, "{\"refreshToken\":\"" + token + "\"}");
    }

    String createCustomer(String token) throws Exception {
        return created(token, "/api/customers", "{\"externalRef\":\"" + UUID.randomUUID() + "\",\"name\":\"Initech\"}");
    }

    URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    Reply call(String method, String path, String token, String body) throws Exception {
        return call(method, path, token, body, null);
    }

    /** Same as call(), but sends our own X-Correlation-ID so a test can check how it is used. */
    Reply call(String method, String path, String token, String body, String correlationId) throws Exception {
        var request = HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (correlationId != null) request.header("X-Correlation-ID", correlationId);
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        JsonNode node = response.body().isEmpty() ? null : json.readTree(response.body());
        return new Reply(response.statusCode(), node, response.headers().firstValue("X-Correlation-ID").orElse(null));
    }

    long count(String sql, Object... params) {
        return db.sql(sql).params(params).query(Long.class).single();
    }

    static void await(String what, Supplier<Boolean> condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (!condition.get()) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("Timed out waiting for " + what);
            Thread.sleep(100);
        }
    }
}
