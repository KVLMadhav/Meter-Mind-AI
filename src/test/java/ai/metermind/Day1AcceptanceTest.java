package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Real HTTP against a real PostgreSQL. Point DB_URL at a scratch database. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.datasource.url=${TEST_DB_URL:jdbc:postgresql://localhost:5432/metermind_test}",
        "metermind.seed-demo=true", "metermind.demo-password=test-only-password"})
@ExtendWith(OutputCaptureExtension.class)
class Day1AcceptanceTest {
    private static final String PASSWORD = "test-only-password";

    @Value("${local.server.port}") int port;
    @Autowired JdbcClient db;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();
    private String acmeAdmin;
    private String acmeViewer;
    private String globexAdmin;

    record Reply(int status, JsonNode body, String correlationId) {}

    @BeforeEach
    void signIn() throws Exception {
        acmeAdmin = login("acme", "admin@acme.test").path("accessToken").asString();
        acmeViewer = login("acme", "viewer@acme.test").path("accessToken").asString();
        globexAdmin = login("globex", "admin@globex.test").path("accessToken").asString();
    }

    @Test
    void userReadsOwnTenantCustomer() throws Exception {
        String id = createCustomer(acmeAdmin);
        Reply read = call("GET", "/api/customers/" + id, acmeViewer, null);
        assertThat(read.status()).isEqualTo(200);
        assertThat(read.body().path("id").asString()).isEqualTo(id);
    }

    @Test
    void viewerCannotCreateOrRename() throws Exception {
        String id = createCustomer(acmeAdmin);
        Reply create = call("POST", "/api/customers", acmeViewer, "{\"externalRef\":\"x\",\"name\":\"x\"}");
        assertThat(create.status()).isEqualTo(403);
        assertThat(create.body().path("code").asString()).isEqualTo("FORBIDDEN");
        assertThat(call("PUT", "/api/customers/" + id, acmeViewer, "{\"name\":\"y\"}").status()).isEqualTo(403);
    }

    @Test
    void anotherTenantCannotReadOrChangeAndCannotTellItExists() throws Exception {
        String id = createCustomer(acmeAdmin);
        Reply read = call("GET", "/api/customers/" + id, globexAdmin, null);
        Reply missing = call("GET", "/api/customers/" + UUID.randomUUID(), globexAdmin, null);
        assertThat(read.status()).isEqualTo(404);
        assertThat(missing.status()).isEqualTo(404);
        assertThat(read.body().path("message")).isEqualTo(missing.body().path("message"));
        assertThat(call("PUT", "/api/customers/" + id, globexAdmin, "{\"name\":\"stolen\"}").status()).isEqualTo(404);
        assertThat(call("GET", "/api/customers/" + id, acmeAdmin, null).body().path("name").asString())
                .isEqualTo("Initech");
    }

    @Test
    void stableErrors() throws Exception {
        for (String email : new String[] {"admin@acme.test", "nobody@acme.test"}) {
            Reply bad = call("POST", "/api/auth/login", null,
                    "{\"tenant\":\"acme\",\"email\":\"" + email + "\",\"password\":\"wrong\"}");
            assertThat(bad.status()).isEqualTo(401);
            assertThat(bad.body().path("code").asString()).isEqualTo("INVALID_CREDENTIALS");
            assertThat(bad.body().path("correlationId").asString()).isEqualTo(bad.correlationId());
        }
        assertThat(call("GET", "/api/customers/" + UUID.randomUUID(), null, null).status()).isEqualTo(401);
        assertThat(call("POST", "/api/customers", acmeAdmin, "{\"externalRef\":\"\"}").status()).isEqualTo(400);
        assertThat(call("POST", "/api/customers", acmeAdmin, "not json").status()).isEqualTo(400);
        assertThat(call("GET", "/api/nothing", acmeAdmin, null).status()).isEqualTo(404);
        assertThat(call("GET", "/actuator/health", null, null).status()).isEqualTo(200);
    }

    @Test
    void refreshTokenWorksOnceAndReuseEndsTheLogin() throws Exception {
        String first = login("acme", "admin@acme.test").path("refreshToken").asString();
        Reply second = refresh(first);
        assertThat(second.status()).isEqualTo(200);
        assertThat(refresh(first).status()).isEqualTo(401);
        assertThat(refresh(second.body().path("refreshToken").asString()).status()).isEqualTo(401);
        assertThat(call("GET", "/api/customers/" + UUID.randomUUID(),
                second.body().path("accessToken").asString(), null).status()).isEqualTo(401);
    }

    @Test
    void concurrentRefreshHasOneWinner() throws Exception {
        String token = login("acme", "admin@acme.test").path("refreshToken").asString();
        var attempts = IntStream.range(0, 8).mapToObj(i -> CompletableFuture.supplyAsync(() -> {
            try {
                return refresh(token).status();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        })).toList();
        assertThat(attempts.stream().map(CompletableFuture::join).filter(s -> s == 200).count()).isEqualTo(1);
    }

    @Test
    void logoutEndsAccess() throws Exception {
        assertThat(call("POST", "/api/auth/logout", acmeAdmin, null).status()).isEqualTo(204);
        assertThat(call("POST", "/api/auth/logout", acmeAdmin, null).status()).isEqualTo(401);
    }

    @Test
    void secretsAreHashedAndNotLogged(CapturedOutput output) throws Exception {
        JsonNode tokens = login("acme", "admin@acme.test");
        String access = tokens.path("accessToken").asString();
        Reply created = call("POST", "/api/api-keys", access, "{\"name\":\"ingest\"}");
        assertThat(created.status()).isEqualTo(201);
        String key = created.body().path("key").asString();

        assertThat(whoami(key)).isEqualTo(200);
        assertThat(call("DELETE", "/api/api-keys/" + created.body().path("id").asString(), globexAdmin, null).status())
                .isEqualTo(404);
        assertThat(call("DELETE", "/api/api-keys/" + created.body().path("id").asString(), access, null).status())
                .isEqualTo(204);
        assertThat(whoami(key)).isEqualTo(401);

        assertThat(db.sql("SELECT count(*) FROM api_keys WHERE key_hash = ?").param(key).query(Long.class).single())
                .isZero();
        assertThat(output.getAll()).doesNotContain(PASSWORD, key, access, tokens.path("refreshToken").asString());
    }

    @Test
    void databaseRejectsSessionForNonMember() {
        assertThatThrownBy(() -> db.sql("""
                INSERT INTO refresh_tokens (id, family_id, tenant_id, user_id, refresh_hash, access_hash,
                    access_expires_at, refresh_expires_at)
                SELECT gen_random_uuid(), gen_random_uuid(), t.id, u.id, 'r', 'a', now(), now()
                FROM tenants t, users u WHERE t.slug = 'globex' AND u.email = 'admin@acme.test'""").update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private int whoami(String key) throws Exception {
        var request = HttpRequest.newBuilder(uri("/api/ingestion/whoami")).header("X-API-Key", key).build();
        return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private JsonNode login(String tenant, String email) throws Exception {
        Reply reply = call("POST", "/api/auth/login", null,
                "{\"tenant\":\"" + tenant + "\",\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(reply.status()).isEqualTo(200);
        return reply.body();
    }

    private Reply refresh(String token) throws Exception {
        return call("POST", "/api/auth/refresh", null, "{\"refreshToken\":\"" + token + "\"}");
    }

    private String createCustomer(String token) throws Exception {
        Reply reply = call("POST", "/api/customers", token,
                "{\"externalRef\":\"" + UUID.randomUUID() + "\",\"name\":\"Initech\"}");
        assertThat(reply.status()).isEqualTo(201);
        return reply.body().path("id").asString();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private Reply call(String method, String path, String token, String body) throws Exception {
        var request = HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        JsonNode node = response.body().isEmpty() ? null : json.readTree(response.body());
        return new Reply(response.statusCode(), node, response.headers().firstValue("X-Correlation-ID").orElse(null));
    }
}
