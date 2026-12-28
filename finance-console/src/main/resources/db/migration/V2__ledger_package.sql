-- All writes to the ledger go through this package. It never commits: the caller owns the transaction.
CREATE OR REPLACE PACKAGE ledger_pkg AS
    -- p_result is POSTED, DUPLICATE or NOTHING_TO_POST.
    PROCEDURE post_invoice (
        p_delivery_id IN  VARCHAR2,
        p_invoice_id  IN  VARCHAR2,
        p_currency    IN  VARCHAR2,
        p_total       IN  NUMBER,
        p_entry_id    OUT NUMBER,
        p_result      OUT VARCHAR2
    );

    PROCEDURE reverse_entry (
        p_entry_id     IN  NUMBER,
        p_reason       IN  VARCHAR2,
        p_user         IN  VARCHAR2,
        p_new_entry_id OUT NUMBER
    );

    PROCEDURE trial_balance (p_rows OUT SYS_REFCURSOR);
END ledger_pkg;
/

CREATE OR REPLACE PACKAGE BODY ledger_pkg AS
    c_receivable CONSTANT VARCHAR2(10) := '1100';
    c_revenue    CONSTANT VARCHAR2(10) := '4000';

    -- A normal invoice debits receivables and credits revenue. A credit note (negative total) does the opposite.
    PROCEDURE add_lines (p_entry_id IN NUMBER, p_total IN NUMBER) IS
        v_debit  VARCHAR2(10) := CASE WHEN p_total > 0 THEN c_receivable ELSE c_revenue END;
        v_credit VARCHAR2(10) := CASE WHEN p_total > 0 THEN c_revenue ELSE c_receivable END;
    BEGIN
        INSERT INTO journal_lines (entry_id, line_no, account_code, debit) VALUES (p_entry_id, 1, v_debit, ABS(p_total));
        INSERT INTO journal_lines (entry_id, line_no, account_code, credit) VALUES (p_entry_id, 2, v_credit, ABS(p_total));
    END add_lines;

    PROCEDURE post_invoice (
        p_delivery_id IN  VARCHAR2,
        p_invoice_id  IN  VARCHAR2,
        p_currency    IN  VARCHAR2,
        p_total       IN  NUMBER,
        p_entry_id    OUT NUMBER,
        p_result      OUT VARCHAR2
    ) IS
        v_currency journal_entries.currency%TYPE;
        v_total    NUMBER;
    BEGIN
        IF p_invoice_id IS NULL OR p_total IS NULL OR p_total <> ROUND(p_total, 2) THEN
            RAISE_APPLICATION_ERROR(-20001, 'An invoice ID and a total with at most 2 decimals are required');
        END IF;
        IF p_total = 0 THEN
            p_result := 'NOTHING_TO_POST';
            RETURN;
        END IF;

        BEGIN
            INSERT INTO journal_entries (kind, invoice_id, delivery_id, currency, posted_by)
            VALUES ('INVOICE', p_invoice_id, p_delivery_id, p_currency, 'webhook')
            RETURNING id INTO p_entry_id;
        EXCEPTION
            -- The unique index decides, not a SELECT before the INSERT. Two deliveries at the same moment cannot both win.
            WHEN DUP_VAL_ON_INDEX THEN
                SELECT e.id, e.currency, SUM(l.debit - l.credit)
                INTO p_entry_id, v_currency, v_total
                FROM journal_entries e
                JOIN journal_lines l ON l.entry_id = e.id AND l.account_code = c_receivable
                WHERE e.kind = 'INVOICE' AND e.invoice_id = p_invoice_id
                GROUP BY e.id, e.currency;

                IF v_currency <> p_currency OR v_total <> p_total THEN
                    RAISE_APPLICATION_ERROR(-20002, 'This invoice is already posted with a different amount');
                END IF;
                p_result := 'DUPLICATE';
                RETURN;
        END;

        add_lines(p_entry_id, p_total);
        p_result := 'POSTED';
    END post_invoice;

    PROCEDURE reverse_entry (
        p_entry_id     IN  NUMBER,
        p_reason       IN  VARCHAR2,
        p_user         IN  VARCHAR2,
        p_new_entry_id OUT NUMBER
    ) IS
        v_entry journal_entries%ROWTYPE;
    BEGIN
        IF TRIM(p_reason) IS NULL THEN
            RAISE_APPLICATION_ERROR(-20003, 'A reason is required');
        END IF;

        BEGIN
            SELECT * INTO v_entry FROM journal_entries WHERE id = p_entry_id;
        EXCEPTION
            WHEN NO_DATA_FOUND THEN
                RAISE_APPLICATION_ERROR(-20004, 'Entry not found');
        END;
        IF v_entry.kind = 'REVERSAL' THEN
            RAISE_APPLICATION_ERROR(-20005, 'A reversal cannot be reversed');
        END IF;

        BEGIN
            INSERT INTO journal_entries (kind, invoice_id, currency, reverses_entry_id, reason, posted_by)
            VALUES ('REVERSAL', v_entry.invoice_id, v_entry.currency, p_entry_id, TRIM(p_reason), p_user)
            RETURNING id INTO p_new_entry_id;
        EXCEPTION
            WHEN DUP_VAL_ON_INDEX THEN
                RAISE_APPLICATION_ERROR(-20006, 'This entry is already reversed');
        END;

        -- Same accounts, with debit and credit swapped.
        INSERT INTO journal_lines (entry_id, line_no, account_code, debit, credit)
        SELECT p_new_entry_id, line_no, account_code, credit, debit
        FROM journal_lines
        WHERE entry_id = p_entry_id;
    END reverse_entry;

    PROCEDURE trial_balance (p_rows OUT SYS_REFCURSOR) IS
    BEGIN
        OPEN p_rows FOR
            SELECT e.currency, a.code, a.name, SUM(l.debit) AS debit, SUM(l.credit) AS credit
            FROM journal_lines l
            JOIN journal_entries e ON e.id = l.entry_id
            JOIN accounts a ON a.code = l.account_code
            GROUP BY e.currency, a.code, a.name
            ORDER BY e.currency, a.code;
    END trial_balance;
END ledger_pkg;
/

-- Posted entries never change, not even through a direct UPDATE or DELETE.
CREATE OR REPLACE TRIGGER journal_entries_locked
BEFORE UPDATE OR DELETE ON journal_entries
BEGIN
    RAISE_APPLICATION_ERROR(-20010, 'Journal entries cannot be changed. Post a reversal');
END;
/

CREATE OR REPLACE TRIGGER journal_lines_locked
BEFORE UPDATE OR DELETE ON journal_lines
BEGIN
    RAISE_APPLICATION_ERROR(-20010, 'Journal lines cannot be changed. Post a reversal');
END;
/
