package ai.metermind.finance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Runs the PL/SQL package on a real Oracle database. Needs LEDGER_DB_URL, LEDGER_DB_USER and LEDGER_DB_PASSWORD. */
@EnabledIfEnvironmentVariable(named = "LEDGER_DB_URL", matches = ".+")
class OracleLedgerTest {
    private static HikariDataSource db;
    private static OracleLedger ledger;

    @BeforeAll
    static void connect() {
        db = Startup.connect(System.getenv());
        ledger = new OracleLedger(db);
    }

    @AfterAll
    static void close() {
        db.close();
    }

    @Test
    void allPlSqlCompiled() throws SQLException {
        // Oracle creates a package even when its code has errors, so a finished migration alone proves nothing.
        assertEquals(0, number("SELECT COUNT(*) FROM user_errors"));
        assertEquals(0, number("SELECT COUNT(*) FROM user_objects WHERE status <> 'VALID'"));
    }

    @Test
    void invoiceDebitsReceivablesAndCreditsRevenue() {
        Entry entry = post(invoice(), "1040.00");
        assertMoney("1040.00", entry.getAmount());
        assertEquals("1100", entry.getLines().get(0).getAccount());
        assertMoney("1040.00", entry.getLines().get(0).getDebit());
        assertEquals("4000", entry.getLines().get(1).getAccount());
        assertMoney("1040.00", entry.getLines().get(1).getCredit());
        assertBooksBalance();
    }

    @Test
    void creditNoteIsPostedTheOtherWayRound() {
        Entry entry = post(invoice(), "-25.50");
        assertMoney("-25.50", entry.getAmount());
        assertEquals("4000", entry.getLines().get(0).getAccount());
        assertMoney("25.50", entry.getLines().get(0).getDebit());
        assertBooksBalance();
    }

    @Test
    void sameInvoiceIsPostedOnce() throws SQLException {
        String invoice = invoice();
        assertEquals("POSTED", ledger.post("delivery-1", invoice, "INR", new BigDecimal("10.00")));
        assertEquals("DUPLICATE", ledger.post("delivery-1", invoice, "INR", new BigDecimal("10.00")));
        assertEquals("DUPLICATE", ledger.post("delivery-2", invoice, "INR", new BigDecimal("10")));
        assertEquals(1, postings(invoice));
        assertRefused("different amount", () -> ledger.post("delivery-3", invoice, "INR", new BigDecimal("11.00")));
        assertRefused("different amount", () -> ledger.post("delivery-3", invoice, "USD", new BigDecimal("10.00")));
    }

    @Test
    void twentyDeliveriesAtTheSameMomentPostOneEntry() throws Exception {
        String invoice = invoice();
        Callable<String> delivery = () -> ledger.post(UUID.randomUUID().toString(), invoice, "INR", BigDecimal.ONE);
        var results = new ArrayList<String>();
        try (var threads = Executors.newFixedThreadPool(5)) {
            for (var result : threads.invokeAll(Collections.nCopies(20, delivery))) results.add(result.get());
        }
        assertEquals(1, Collections.frequency(results, "POSTED"), results.toString());
        assertEquals(19, Collections.frequency(results, "DUPLICATE"), results.toString());
        assertEquals(1, postings(invoice));
    }

    @Test
    void zeroIsSkippedAndExtraDecimalsAreRefused() throws SQLException {
        String invoice = invoice();
        assertEquals("NOTHING_TO_POST", ledger.post("d", invoice, "INR", new BigDecimal("0.00")));
        assertRefused("at most 2 decimals", () -> ledger.post("d", invoice, "INR", new BigDecimal("1.005")));
        assertEquals(0, postings(invoice));
    }

    @Test
    void reversalCancelsTheEntryOnce() {
        Entry entry = post(invoice(), "99.90");
        long reversal = ledger.reverse(entry.getId(), " wrong customer ", "asha");

        Entry reversed = ledger.entry(reversal).orElseThrow();
        assertEquals("REVERSAL", reversed.getKind());
        assertEquals("wrong customer", reversed.getReason());
        assertEquals("asha", reversed.getPostedBy());
        assertMoney("-99.90", reversed.getAmount());
        Entry original = ledger.entry(entry.getId()).orElseThrow();
        assertEquals(reversal, original.getReversedBy());
        assertFalse(original.isReversible());

        assertRefused("already reversed", () -> ledger.reverse(entry.getId(), "again", "asha"));
        assertRefused("cannot be reversed", () -> ledger.reverse(reversal, "undo", "asha"));
        assertBooksBalance();
    }

    @Test
    void reversalNeedsAReasonAndAnExistingEntry() {
        Entry entry = post(invoice(), "5.00");
        assertRefused("reason is required", () -> ledger.reverse(entry.getId(), "  ", "asha"));
        assertRefused("not found", () -> ledger.reverse(-1, "x", "asha"));
        assertTrue(ledger.entry(entry.getId()).orElseThrow().isReversible());
    }

    @Test
    void postedRowsCannotBeChangedDirectly() {
        long id = post(invoice(), "7.00").getId();
        for (String sql : new String[] {
                "UPDATE journal_lines SET debit = 1 WHERE entry_id = " + id + " AND line_no = 1",
                "DELETE FROM journal_lines WHERE entry_id = " + id,
                "UPDATE journal_entries SET invoice_id = 'x' WHERE id = " + id}) {
            var error = assertThrows(SQLException.class, () -> {
                try (var c = db.getConnection(); var s = c.createStatement()) {
                    s.executeUpdate(sql);
                }
            });
            assertEquals(20010, error.getErrorCode(), sql);
        }
    }

    @Test
    void newestEntryIsListedFirst() {
        Entry newest = post(invoice(), "3.00");
        assertEquals(newest.getId(), ledger.entries(1).get(0).getId());
    }

    private static String invoice() {
        return UUID.randomUUID().toString();
    }

    private static Entry post(String invoice, String total) {
        assertEquals("POSTED", ledger.post("delivery", invoice, "INR", new BigDecimal(total)));
        return Stream.iterate(1, page -> page + 1).limit(20).flatMap(page -> ledger.entries(page).stream())
                .filter(e -> e.getInvoiceId().equals(invoice)).findFirst()
                .flatMap(e -> ledger.entry(e.getId())).orElseThrow();
    }

    private static long postings(String invoice) throws SQLException {
        return number("SELECT COUNT(*) FROM journal_entries WHERE invoice_id = '" + invoice + "'");
    }

    private static long number(String sql) throws SQLException {
        try (var c = db.getConnection(); var s = c.createStatement(); var row = s.executeQuery(sql)) {
            row.next();
            return row.getLong(1);
        }
    }

    private static void assertBooksBalance() {
        BigDecimal difference = BigDecimal.ZERO;
        for (var line : ledger.trialBalance()) difference = difference.add(line.getDebit()).subtract(line.getCredit());
        assertMoney("0", difference);
    }

    private static void assertMoney(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual);
    }

    private static void assertRefused(String message, Runnable action) {
        var error = assertThrows(Ledger.Refused.class, action::run);
        assertTrue(error.getMessage().contains(message), error.getMessage());
    }
}
