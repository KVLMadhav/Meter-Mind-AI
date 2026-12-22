package ai.metermind.ai;

import ai.metermind.invoice.InvoiceService;
import ai.metermind.security.Caller;
import ai.metermind.security.Roles;
import ai.metermind.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

/**
 * Java authenticates, authorizes and gathers evidence with read-only, tenant-scoped queries.
 * The Python service receives only that evidence: no tenant ID, no database, no write path.
 */
@RestController
class AiController {
    record Ask(@NotNull @Pattern(regexp = "INVOICE|FINDING|USAGE_CHANGE") String topic, @NotNull UUID invoiceId) {}
    record Evidence(String id, String tool, Object data) {}

    private final InvoiceService invoices;
    private final JdbcClient db;
    private final ObjectMapper json;
    private final boolean enabled;
    private final String url;
    private final String serviceToken;
    // HTTP/1.1 because the Python server does not support the h2c upgrade.
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2)).build();

    AiController(InvoiceService invoices, JdbcClient db, ObjectMapper json,
            @Value("${metermind.ai.enabled}") boolean enabled, @Value("${metermind.ai.url}") String url,
            @Value("${metermind.ai.service-token}") String serviceToken) {
        this.invoices = invoices;
        this.db = db;
        this.json = json;
        this.enabled = enabled;
        this.url = url;
        this.serviceToken = serviceToken;
    }

    @PostMapping("/api/ai/explain")
    @PreAuthorize(Roles.READ)
    Object explain(@AuthenticationPrincipal Caller c, @Valid @RequestBody Ask ask) {
        var evidence = gather(c.tenantId(), ask);
        if (!enabled) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "AI_DISABLED", "AI explanations are turned off");
        try {
            var request = HttpRequest.newBuilder(URI.create(url + "/explain")).timeout(Duration.ofSeconds(35))
                    .header("Content-Type", "application/json").header("X-Service-Token", serviceToken)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            json.writeValueAsString(Map.of("topic", ask.topic(), "evidence", evidence))))
                    .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) return json.readTree(response.body());
        } catch (java.io.IOException e) {
            // reported below
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE", "The AI service could not answer");
    }

    /**
     * The allowlist of read-only tools: get_invoice_breakdown, get_reconciliation_findings, compare_periods and
     * get_usage_summary. Each runs a tenant-scoped SELECT and returns only the fields an explanation needs.
     * The tenant-scoped invoice lookup below returns 404 for another tenant's invoice, before anything is sent.
     */
    private List<Evidence> gather(UUID tenantId, Ask ask) {
        var detail = invoices.detail(tenantId, ask.invoiceId());
        var invoice = (InvoiceService.Invoice) detail.get("invoice");
        var evidence = new ArrayList<Evidence>();
        evidence.add(new Evidence("E1", "get_invoice_breakdown", Map.of("state", invoice.state(),
                "currency", invoice.currency(), "total", invoice.total().toPlainString(), "quantity", invoice.quantity(),
                "periodStart", invoice.periodStart().toString(), "lines", detail.get("lines"))));
        if (ask.topic().equals("FINDING")) {
            evidence.add(new Evidence("E2", "get_reconciliation_findings",
                    Map.of("findings", detail.get("findings"), "comparison", detail.get("comparison"))));
        }
        if (ask.topic().equals("USAGE_CHANGE")) {
            // get_usage_summary: one month only, a handful of numbers, no metadata and no event IDs.
            var summary = db.sql("""
                    SELECT count(*) AS events, coalesce(sum(quantity), 0) AS quantity,
                           count(*) FILTER (WHERE late) AS "lateEvents",
                           min(occurred_at)::text AS "firstOccurredAt", max(occurred_at)::text AS "lastOccurredAt"
                    FROM usage_events WHERE tenant_id = ? AND customer_id = ? AND metric_id = ? AND period_start = ?""")
                    .params(tenantId, invoice.customerId(), invoice.metricId(), invoice.periodStart())
                    .query().singleRow();
            var usageSummary = new java.util.LinkedHashMap<String, Object>(summary);
            usageSummary.put("periodStart", invoice.periodStart().toString());
            evidence.add(new Evidence("E3", "get_usage_summary", usageSummary));
            String sql = """
                    SELECT coalesce(sum(quantity), 0) FROM usage_events
                    WHERE tenant_id = ? AND customer_id = ? AND metric_id = ? AND period_start = ?""";
            long now = db.sql(sql).params(tenantId, invoice.customerId(), invoice.metricId(), invoice.periodStart())
                    .query(Long.class).single();
            long before = db.sql(sql).params(tenantId, invoice.customerId(), invoice.metricId(),
                    invoice.periodStart().minusMonths(1)).query(Long.class).single();
            evidence.add(new Evidence("E2", "compare_periods",
                    Map.of("thisMonth", now, "previousMonth", before, "change", now - before)));
        }
        return evidence;
    }
}
