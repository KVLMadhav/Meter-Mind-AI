package ai.metermind.finance;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** One journal entry. A class with getters, not a record, because JSP expressions in Tomcat 10.1 need getters. */
public class Entry {
    private final long id;
    private final String kind;
    private final String invoiceId;
    private final String currency;
    private final BigDecimal amount;
    private final Long reversedBy;
    private final String reason;
    private final String postedBy;
    private final Instant postedAt;
    private final List<Line> lines;

    public Entry(long id, String kind, String invoiceId, String currency, BigDecimal amount, Long reversedBy,
            String reason, String postedBy, Instant postedAt, List<Line> lines) {
        this.id = id;
        this.kind = kind;
        this.invoiceId = invoiceId;
        this.currency = currency;
        this.amount = amount;
        this.reversedBy = reversedBy;
        this.reason = reason;
        this.postedBy = postedBy;
        this.postedAt = postedAt;
        this.lines = lines;
    }

    public long getId() { return id; }
    public String getKind() { return kind; }
    public String getInvoiceId() { return invoiceId; }
    public String getCurrency() { return currency; }
    /** Effect on receivables: positive for an invoice, negative for a credit note or a reversed invoice. */
    public BigDecimal getAmount() { return amount; }
    /** The ID of the entry that reversed this one, or null. */
    public Long getReversedBy() { return reversedBy; }
    public String getReason() { return reason; }
    public String getPostedBy() { return postedBy; }
    public Instant getPostedAt() { return postedAt; }
    public List<Line> getLines() { return lines; }
    public boolean isReversible() { return kind.equals("INVOICE") && reversedBy == null; }

    /** One account with its debit and credit. Used for entry lines and for the trial balance. */
    public static class Line {
        private final String currency;
        private final String account;
        private final String name;
        private final BigDecimal debit;
        private final BigDecimal credit;

        public Line(String currency, String account, String name, BigDecimal debit, BigDecimal credit) {
            this.currency = currency;
            this.account = account;
            this.name = name;
            this.debit = debit;
            this.credit = credit;
        }

        public String getCurrency() { return currency; }
        public String getAccount() { return account; }
        public String getName() { return name; }
        public BigDecimal getDebit() { return debit; }
        public BigDecimal getCredit() { return credit; }
    }
}
