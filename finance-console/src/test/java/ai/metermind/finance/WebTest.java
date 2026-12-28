package ai.metermind.finance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.regex.Pattern;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.webresources.DirResourceSet;
import org.apache.catalina.webresources.StandardRoot;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Starts a real Tomcat with the real servlets, filter and JSP pages. Only the ledger is a fake. */
class WebTest {
    private static final String SECRET = "test-secret";
    private static final FakeLedger LEDGER = new FakeLedger();
    private static Tomcat tomcat;
    private static String base;

    private final HttpClient browser = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();

    @BeforeAll
    static void start(@TempDir Path work) throws Exception {
        tomcat = new Tomcat();
        tomcat.setBaseDir(work.toString());
        tomcat.setPort(0);
        var context = (org.apache.catalina.core.StandardContext) tomcat.addWebapp("", new File("src/main/webapp").getAbsolutePath());
        context.setParentClassLoader(WebTest.class.getClassLoader());
        context.setDelegate(true); // the pages and this test must share one copy of each class
        var resources = new StandardRoot(context);
        resources.addPreResources(new DirResourceSet(resources, "/WEB-INF/classes",
                new File("target/classes").getAbsolutePath(), "/"));
        context.setResources(resources);
        context.getServletContext().setAttribute(Startup.LEDGER, LEDGER);
        context.getServletContext().setAttribute(Startup.SETTINGS, new Settings("finance", "right-password", SECRET));
        tomcat.start();
        assertTrue(context.getState().isAvailable(), "the web application did not start");
        base = "http://localhost:" + tomcat.getConnector().getLocalPort();
    }

    @AfterAll
    static void stop() throws Exception {
        tomcat.stop();
        tomcat.destroy();
    }

    @BeforeEach
    void empty() {
        LEDGER.entries.clear();
    }

    @Test
    void pagesNeedALogin() throws Exception {
        for (String page : new String[] {"/entries", "/entries?id=1", "/trial-balance"}) {
            var response = get(page);
            assertEquals(302, response.statusCode(), page);
            assertEquals("/login", response.headers().firstValue("Location").orElseThrow());
        }
    }

    @Test
    void wrongPasswordIsRefused() throws Exception {
        String csrf = csrf(get("/login").body());
        var response = form("/login", "csrf", csrf, "user", "finance", "password", "wrong");
        assertEquals(401, response.statusCode());
        assertTrue(response.body().contains("Wrong user name or password"));
        assertEquals(302, get("/entries").statusCode());
    }

    @Test
    void signedWebhookIsPostedOnceAndShownOnThePages() throws Exception {
        String event = event("inv-1", "1040.00");
        assertEquals(204, webhook(event, SECRET));
        assertEquals(204, webhook(event, SECRET)); // delivered again
        assertEquals(1, LEDGER.entries.size());

        login();
        String list = get("/entries").body();
        assertTrue(list.contains("inv-1") && list.contains("INR&nbsp;1,040.00"), list);
        String balance = get("/trial-balance").body();
        assertTrue(balance.contains("Accounts receivable") && balance.contains("debits equal credits"), balance);
    }

    @Test
    void badWebhooksAreRefused() throws Exception {
        assertEquals(401, webhook(event("inv-1", "1.00"), "wrong-secret"));
        assertEquals(400, webhook("{\"type\":\"invoice.finalized\"}", SECRET));
        assertEquals(400, webhook("not json", SECRET));
        assertEquals(400, webhook(event("inv-1", "abc"), SECRET));
        assertEquals(413, webhook("x".repeat(70_000), SECRET));
        assertEquals(204, webhook("{\"type\":\"something.else\"}", SECRET)); // not for us, so nothing to retry
        assertEquals(0, LEDGER.entries.size());

        assertEquals(204, webhook(event("inv-1", "1.00"), SECRET));
        assertEquals(409, webhook(event("inv-1", "2.00"), SECRET)); // same invoice, other amount
    }

    @Test
    void anEntryIsReversedOnceAndTheReasonIsEscaped() throws Exception {
        LEDGER.post("d", "inv-1", "INR", new BigDecimal("1040.00"));
        login();
        String csrf = csrf(get("/entries?id=1").body());
        var response = form("/entries", "csrf", csrf, "id", "1", "reason", "<script>alert(1)</script>");
        assertEquals(302, response.statusCode());
        assertEquals("/entries?id=2", response.headers().firstValue("Location").orElseThrow());

        String reversal = get("/entries?id=2").body();
        assertTrue(reversal.contains("&lt;script&gt;alert(1)"), reversal);
        assertFalse(reversal.contains("<script>"));
        assertFalse(get("/entries?id=1").body().contains("Post reversal"), "a reversed entry has no form");

        var again = form("/entries", "csrf", csrf, "id", "1", "reason", "again");
        assertEquals(409, again.statusCode());
        assertTrue(again.body().contains("already reversed"));
    }

    @Test
    void aPostWithoutTheCsrfTokenIsRefused() throws Exception {
        LEDGER.post("d", "inv-1", "INR", BigDecimal.TEN);
        login();
        assertEquals(403, form("/entries", "id", "1", "reason", "x").statusCode());
        assertEquals(1, LEDGER.entries.size());
    }

    @Test
    void theJournalHasPagesAndUnknownEntriesAre404() throws Exception {
        for (int i = 1; i <= 30; i++) LEDGER.post("d", "inv-" + i, "INR", BigDecimal.TEN);
        login();
        String first = get("/entries").body(), second = get("/entries?page=2").body();
        assertTrue(first.contains("inv-30") && first.contains("Older") && !first.contains("Newer"));
        assertTrue(second.contains("inv-5<") && second.contains("Newer") && !second.contains("Older"));
        for (String id : new String[] {"99", "abc", ""}) assertEquals(404, get("/entries?id=" + id).statusCode());
    }

    private void login() throws Exception {
        String csrf = csrf(get("/login").body());
        assertEquals(302, form("/login", "csrf", csrf, "user", "finance", "password", "right-password").statusCode());
    }

    private static String csrf(String page) {
        var match = Pattern.compile("name=\"csrf\" value=\"([^\"]+)\"").matcher(page);
        assertTrue(match.find(), page);
        return match.group(1);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return browser.send(HttpRequest.newBuilder(URI.create(base + path)).build(), BodyHandlers.ofString());
    }

    private HttpResponse<String> form(String path, String... fields) throws Exception {
        var body = new StringBuilder();
        for (int i = 0; i < fields.length; i += 2) {
            body.append(fields[i]).append('=').append(URLEncoder.encode(fields[i + 1], StandardCharsets.UTF_8)).append('&');
        }
        return browser.send(HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(BodyPublishers.ofString(body.toString())).build(), BodyHandlers.ofString());
    }

    private static String event(String invoice, String total) {
        return """
                {"deliveryId":"d-1","type":"invoice.finalized","invoiceId":"%s","currency":"INR","total":"%s"}"""
                .formatted(invoice, total);
    }

    private int webhook(String body, String secret) throws Exception {
        String time = Long.toString(Instant.now().getEpochSecond());
        return browser.send(HttpRequest.newBuilder(URI.create(base + "/webhooks/metermind"))
                .header("X-MeterMind-Timestamp", time)
                .header("X-MeterMind-Signature", Signature.sign(secret, time, body.getBytes(StandardCharsets.UTF_8)))
                .POST(BodyPublishers.ofString(body)).build(), BodyHandlers.discarding()).statusCode();
    }
}
