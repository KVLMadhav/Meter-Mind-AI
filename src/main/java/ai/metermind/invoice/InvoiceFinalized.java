package ai.metermind.invoice;

import java.math.BigDecimal;
import java.util.UUID;

/** Raised inside the finalizing transaction. */
public record InvoiceFinalized(UUID tenantId, UUID invoiceId, String kind, String currency, BigDecimal total) {}
