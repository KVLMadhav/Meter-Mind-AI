package ai.metermind.finance;

import java.math.BigDecimal;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/** Calls the PL/SQL package ledger_pkg. Writes only go through its procedures. */
public class OracleLedger implements Ledger {
    private static final String ENTRY = """
            SELECT e.id, e.kind, e.invoice_id, e.currency, l.debit - l.credit AS amount, r.id AS reversed_by,
                   e.reason, e.posted_by, e.posted_at
            FROM journal_entries e
            JOIN journal_lines l ON l.entry_id = e.id AND l.account_code = '1100'
            LEFT JOIN journal_entries r ON r.reverses_entry_id = e.id
            """;

    private final DataSource db;

    public OracleLedger(DataSource db) {
        this.db = db;
    }

    @Override
    public String post(String deliveryId, String invoiceId, String currency, BigDecimal total) {
        return inTransaction("{call ledger_pkg.post_invoice(?, ?, ?, ?, ?, ?)}", call -> {
            call.setString(1, deliveryId);
            call.setString(2, invoiceId);
            call.setString(3, currency);
            call.setBigDecimal(4, total);
            call.registerOutParameter(5, Types.NUMERIC);
            call.registerOutParameter(6, Types.VARCHAR);
            call.execute();
            return call.getString(6);
        });
    }

    @Override
    public long reverse(long entryId, String reason, String user) {
        return inTransaction("{call ledger_pkg.reverse_entry(?, ?, ?, ?)}", call -> {
            call.setLong(1, entryId);
            call.setString(2, reason);
            call.setString(3, user);
            call.registerOutParameter(4, Types.NUMERIC);
            call.execute();
            return call.getLong(4);
        });
    }

    @Override
    public List<Entry.Line> trialBalance() {
        return inTransaction("{call ledger_pkg.trial_balance(?)}", call -> {
            call.registerOutParameter(1, Types.REF_CURSOR);
            call.execute();
            try (ResultSet rows = call.getObject(1, ResultSet.class)) {
                return lines(rows);
            }
        });
    }

    @Override
    public List<Entry> entries(int page) {
        String sql = ENTRY + "ORDER BY e.id DESC OFFSET ? ROWS FETCH NEXT ? ROWS ONLY";
        try (Connection c = db.getConnection(); PreparedStatement query = c.prepareStatement(sql)) {
            query.setInt(1, (page - 1) * PAGE_SIZE);
            query.setInt(2, PAGE_SIZE);
            List<Entry> result = new ArrayList<>();
            try (ResultSet row = query.executeQuery()) {
                while (row.next()) result.add(entry(row, List.of()));
            }
            return result;
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    @Override
    public Optional<Entry> entry(long id) {
        try (Connection c = db.getConnection();
                PreparedStatement query = c.prepareStatement(ENTRY + "WHERE e.id = ?");
                PreparedStatement lineQuery = c.prepareStatement("""
                        SELECT e.currency, a.code, a.name, l.debit, l.credit
                        FROM journal_lines l
                        JOIN journal_entries e ON e.id = l.entry_id
                        JOIN accounts a ON a.code = l.account_code
                        WHERE l.entry_id = ? ORDER BY l.line_no""")) {
            query.setLong(1, id);
            lineQuery.setLong(1, id);
            try (ResultSet row = query.executeQuery(); ResultSet lineRows = lineQuery.executeQuery()) {
                return row.next() ? Optional.of(entry(row, lines(lineRows))) : Optional.empty();
            }
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    private static Entry entry(ResultSet row, List<Entry.Line> lines) throws SQLException {
        long reversedBy = row.getLong("reversed_by");
        Long reversedByOrNull = row.wasNull() ? null : reversedBy;
        return new Entry(row.getLong("id"), row.getString("kind"), row.getString("invoice_id"),
                row.getString("currency"), row.getBigDecimal("amount"), reversedByOrNull, row.getString("reason"),
                row.getString("posted_by"), row.getObject("posted_at", OffsetDateTime.class).toInstant(), lines);
    }

    private static List<Entry.Line> lines(ResultSet rows) throws SQLException {
        List<Entry.Line> result = new ArrayList<>();
        while (rows.next()) {
            result.add(new Entry.Line(rows.getString(1), rows.getString(2), rows.getString(3),
                    rows.getBigDecimal(4), rows.getBigDecimal(5)));
        }
        return result;
    }

    private interface Work<T> {
        T run(CallableStatement call) throws SQLException;
    }

    /** The PL/SQL package never commits, so the commit or rollback happens here. */
    private <T> T inTransaction(String sql, Work<T> work) {
        try (Connection c = db.getConnection()) {
            c.setAutoCommit(false);
            try (CallableStatement call = c.prepareCall(sql)) {
                T result = work.run(call);
                c.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    /** RAISE_APPLICATION_ERROR uses codes 20000 to 20999. Those are our own messages, anything else is a fault. */
    private static RuntimeException failure(SQLException e) {
        if (e.getErrorCode() >= 20000 && e.getErrorCode() <= 20999) {
            String firstLine = e.getMessage().lines().findFirst().orElse("");
            return new Refused(firstLine.replaceFirst("^ORA-\\d+: ", ""));
        }
        return new IllegalStateException("Database error", e);
    }
}
