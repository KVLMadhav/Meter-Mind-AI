package ai.metermind.finance;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/** What the web pages need from the ledger. */
public interface Ledger {
    int PAGE_SIZE = 25;

    /** @return POSTED, DUPLICATE or NOTHING_TO_POST */
    String post(String deliveryId, String invoiceId, String currency, BigDecimal total);

    /** @return the ID of the new reversing entry */
    long reverse(long entryId, String reason, String user);

    /** Newest first. Page numbers start at 1. Lines are left empty. */
    List<Entry> entries(int page);

    Optional<Entry> entry(long id);

    List<Entry.Line> trialBalance();

    /** The ledger refused the request. The message is safe to show to the user. */
    class Refused extends RuntimeException {
        public Refused(String message) { super(message); }
    }
}
