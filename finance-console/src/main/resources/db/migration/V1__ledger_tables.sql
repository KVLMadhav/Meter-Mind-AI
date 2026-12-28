-- A small double-entry ledger. Rows are only ever added: a mistake is fixed with a reversing entry.
CREATE TABLE accounts (
    code VARCHAR2(10) PRIMARY KEY,
    name VARCHAR2(60) NOT NULL
);
INSERT INTO accounts (code, name) VALUES ('1100', 'Accounts receivable');
INSERT INTO accounts (code, name) VALUES ('4000', 'Usage revenue');

CREATE TABLE journal_entries (
    id                NUMBER GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kind              VARCHAR2(10) NOT NULL CHECK (kind IN ('INVOICE', 'REVERSAL')),
    invoice_id        VARCHAR2(36) NOT NULL,
    delivery_id       VARCHAR2(36),
    currency          VARCHAR2(3) NOT NULL CHECK (LENGTH(currency) = 3),
    reverses_entry_id NUMBER REFERENCES journal_entries,
    reason            VARCHAR2(200 CHAR),
    posted_by         VARCHAR2(60 CHAR) NOT NULL,
    posted_at         TIMESTAMP WITH TIME ZONE DEFAULT SYSTIMESTAMP NOT NULL,
    CHECK ((kind = 'REVERSAL' AND reverses_entry_id IS NOT NULL AND reason IS NOT NULL)
        OR (kind = 'INVOICE' AND reverses_entry_id IS NULL)),
    -- An entry can be reversed once.
    CONSTRAINT one_reversal_per_entry UNIQUE (reverses_entry_id)
);
-- An invoice can be posted once. Reversals give NULL here, and Oracle does not index NULL.
CREATE UNIQUE INDEX one_posting_per_invoice
    ON journal_entries (CASE WHEN kind = 'INVOICE' THEN invoice_id END);

CREATE TABLE journal_lines (
    entry_id     NUMBER NOT NULL REFERENCES journal_entries,
    line_no      NUMBER(2) NOT NULL,
    account_code VARCHAR2(10) NOT NULL REFERENCES accounts,
    debit        NUMBER(19,2) DEFAULT 0 NOT NULL,
    credit       NUMBER(19,2) DEFAULT 0 NOT NULL,
    PRIMARY KEY (entry_id, line_no),
    CHECK ((debit > 0 AND credit = 0) OR (credit > 0 AND debit = 0))
);
