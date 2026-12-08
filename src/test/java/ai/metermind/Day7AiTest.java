package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class Day7AiTest extends ApiTest {
    @Test
    void foreignInvoiceIsHiddenAndAiIsOffByDefault() throws Exception {
        var f = fixture();
        String id = call("POST", "/api/invoices", f.token(), "{\"customerId\":\"" + f.customerId() + "\",\"metricId\":\""
                + f.metricId() + "\",\"periodStart\":\"" + f.period().toLocalDate() + "\"}").body().path("id").asString();
        String ask = "{\"topic\":\"INVOICE\",\"invoiceId\":\"" + id + "\"}";
        assertThat(call("POST", "/api/ai/explain", token("globex", "admin@globex.test"), ask).status()).isEqualTo(404);
        var own = call("POST", "/api/ai/explain", f.token(), ask);
        assertThat(own.status()).isEqualTo(503);
        assertThat(own.body().path("code").asString()).isEqualTo("AI_DISABLED");
        assertThat(call("POST", "/api/ai/explain", f.token(),
                "{\"topic\":\"DELETE\",\"invoiceId\":\"" + UUID.randomUUID() + "\"}").status()).isEqualTo(400);
    }
}
