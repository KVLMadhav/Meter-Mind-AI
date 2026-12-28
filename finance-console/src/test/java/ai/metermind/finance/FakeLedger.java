package ai.metermind.finance;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Keeps entries in memory, so the web pages can be tested without a database. */
class FakeLedger implements Ledger {
    final List<Entry> entries = new ArrayList<>();

    @Override
    public synchronized String post(String deliveryId, String invoiceId, String currency, BigDecimal total) {
        for (Entry e : entries) {
            if (!e.getInvoiceId().equals(invoiceId)) continue;
            if (e.getAmount().compareTo(total) != 0) throw new Refused("This invoice is already posted with a different amount");
            return "DUPLICATE";
        }
        entries.add(entry(entries.size() + 1, "INVOICE", invoiceId, total, null, null));
        return "POSTED";
    }

    @Override
    public synchronized long reverse(long id, String reason, String user) {
        Entry old = entry(id).orElseThrow(() -> new Refused("Entry not found"));
        if (old.getReversedBy() != null) throw new Refused("This entry is already reversed");
        long next = entries.size() + 1;
        entries.set((int) id - 1, entry(id, "INVOICE", old.getInvoiceId(), old.getAmount(), next, null));
        entries.add(entry(next, "REVERSAL", old.getInvoiceId(), old.getAmount().negate(), null, reason));
        return next;
    }

    @Override
    public synchronized List<Entry> entries(int page) {
        return entries.reversed().stream().skip((page - 1L) * PAGE_SIZE).limit(PAGE_SIZE).toList();
    }

    @Override
    public synchronized Optional<Entry> entry(long id) {
        return entries.stream().filter(e -> e.getId() == id).findFirst();
    }

    @Override
    public synchronized List<Entry.Line> trialBalance() {
        return entries.stream().flatMap(e -> e.getLines().stream()).toList();
    }

    private static Entry entry(long id, String kind, String invoice, BigDecimal amount, Long reversedBy, String reason) {
        BigDecimal up = amount.max(BigDecimal.ZERO), down = amount.negate().max(BigDecimal.ZERO);
        return new Entry(id, kind, invoice, "INR", amount, reversedBy, reason, "test", Instant.EPOCH,
                List.of(new Entry.Line("INR", "1100", "Accounts receivable", up, down),
                        new Entry.Line("INR", "4000", "Usage revenue", down, up)));
    }
}
