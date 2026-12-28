package ai.metermind.finance;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Set;

/** Receives signed MeterMind webhooks and posts finalized invoices to the ledger. */
@WebServlet("/webhooks/metermind")
public class WebhookServlet extends HttpServlet {
    private static final int MAX_BODY = 64 * 1024;
    private static final Set<String> INVOICE_EVENTS = Set.of("invoice.finalized", "invoice.adjusted");
    private final ObjectMapper json = new ObjectMapper();

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) {
            response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            return;
        }
        var settings = (Settings) getServletContext().getAttribute(Startup.SETTINGS);
        // The signature is checked on the raw bytes, before the JSON is read.
        if (!Signature.valid(settings.webhookSecret(), request.getHeader("X-MeterMind-Timestamp"), body,
                request.getHeader("X-MeterMind-Signature"), Instant.now())) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        try {
            JsonNode event = json.readTree(body);
            if (INVOICE_EVENTS.contains(event.path("type").asText())) {
                var ledger = (Ledger) getServletContext().getAttribute(Startup.LEDGER);
                String result = ledger.post(text(event, "deliveryId"), text(event, "invoiceId"),
                        text(event, "currency"), new BigDecimal(text(event, "total")));
                log("Invoice " + text(event, "invoiceId") + ": " + result);
            }
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
        } catch (Ledger.Refused e) {
            log("Webhook refused: " + e.getMessage());
            response.setStatus(HttpServletResponse.SC_CONFLICT);
        }
    }

    private static String text(JsonNode event, String field) {
        String value = event.path(field).asText();
        if (value.isBlank()) throw new IllegalArgumentException(field + " is missing");
        return value;
    }
}
