CREATE TABLE account (
    id          UUID        PRIMARY KEY,
    code        TEXT        NOT NULL UNIQUE,
    type        TEXT        NOT NULL,
    normal_side TEXT        NOT NULL,
    currency    CHAR(3)     NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_account_type CHECK (type IN (
        'ASSET', 'LIABILITY', 'EQUITY', 'INCOME', 'EXPENSE'
    )),
    CONSTRAINT chk_account_normal_side CHECK (normal_side IN ('DEBIT', 'CREDIT')),
    CONSTRAINT chk_account_normal_side_by_type CHECK (
        (type IN ('ASSET', 'EXPENSE') AND normal_side = 'DEBIT')
        OR (type IN ('LIABILITY', 'EQUITY', 'INCOME') AND normal_side = 'CREDIT')
    ),
    CONSTRAINT chk_account_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_account_code CHECK (code ~ '^[A-Z_]+(:[A-Za-z0-9_.-]+)+$')
);

CREATE TABLE ledger_entry (
    id                UUID        PRIMARY KEY,
    idempotency_key   TEXT        NOT NULL UNIQUE,
    content_hash      TEXT        NOT NULL,
    intent_id         UUID        NOT NULL REFERENCES payment_intent (id) ON DELETE RESTRICT,
    entry_type        TEXT        NOT NULL,
    currency          CHAR(3)     NOT NULL,
    line_count        INT         NOT NULL,
    effective_at      TIMESTAMPTZ NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    reverses_entry_id UUID        NULL UNIQUE REFERENCES ledger_entry (id) ON DELETE RESTRICT,
    reason            TEXT        NULL,
    CONSTRAINT chk_ledger_entry_type CHECK (entry_type IN ('CAPTURE', 'REVERSAL')),
    CONSTRAINT chk_ledger_entry_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_ledger_entry_line_count CHECK (line_count >= 2),
    CONSTRAINT chk_ledger_entry_reversal_reference CHECK (
        (entry_type = 'REVERSAL') = (reverses_entry_id IS NOT NULL)
    )
);

CREATE UNIQUE INDEX uq_one_capture_ledger_entry_per_intent
    ON ledger_entry (intent_id)
    WHERE entry_type = 'CAPTURE';
CREATE INDEX idx_ledger_entry_intent ON ledger_entry (intent_id);
CREATE INDEX idx_ledger_entry_effective_at ON ledger_entry (effective_at);

CREATE TABLE posting (
    id          UUID   PRIMARY KEY,
    entry_id    UUID   NOT NULL REFERENCES ledger_entry (id) ON DELETE RESTRICT,
    line_no     INT    NOT NULL,
    account_id  UUID   NOT NULL REFERENCES account (id) ON DELETE RESTRICT,
    debit_minor BIGINT NOT NULL DEFAULT 0,
    credit_minor BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_posting_entry_line UNIQUE (entry_id, line_no),
    CONSTRAINT chk_posting_line_no CHECK (line_no >= 1),
    CONSTRAINT chk_posting_one_positive_side CHECK (
        debit_minor >= 0
        AND credit_minor >= 0
        AND ((debit_minor > 0) <> (credit_minor > 0))
    )
);

CREATE INDEX idx_posting_account ON posting (account_id);
CREATE INDEX idx_posting_entry ON posting (entry_id);

CREATE OR REPLACE FUNCTION fn_assert_ledger_entry_balanced(target_entry_id UUID)
RETURNS VOID AS $$
DECLARE
    expected_line_count INT;
    actual_line_count BIGINT;
    minimum_line_no INT;
    maximum_line_no INT;
    total_debit NUMERIC;
    total_credit NUMERIC;
BEGIN
    SELECT line_count
    INTO expected_line_count
    FROM ledger_entry
    WHERE id = target_entry_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'ledger entry % is missing while validating postings', target_entry_id
            USING ERRCODE = '23514';
    END IF;

    SELECT COUNT(id),
           MIN(line_no),
           MAX(line_no),
           COALESCE(SUM(debit_minor), 0),
           COALESCE(SUM(credit_minor), 0)
    INTO actual_line_count, minimum_line_no, maximum_line_no, total_debit, total_credit
    FROM posting
    WHERE entry_id = target_entry_id;

    IF actual_line_count <> expected_line_count
       OR minimum_line_no <> 1
       OR maximum_line_no <> expected_line_count
       OR total_debit <> total_credit THEN
        RAISE EXCEPTION
            'ledger entry % violates balanced and complete postings: expected_lines=%, actual_lines=%, min_line=%, max_line=%, debit=%, credit=%',
            target_entry_id, expected_line_count, actual_line_count, minimum_line_no,
            maximum_line_no, total_debit, total_credit
            USING ERRCODE = '23514';
    END IF;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION fn_check_ledger_entry_balance_after_entry_insert()
RETURNS TRIGGER AS $$
BEGIN
    PERFORM fn_assert_ledger_entry_balanced(NEW.id);
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION fn_check_ledger_entry_balance_after_posting_insert()
RETURNS TRIGGER AS $$
BEGIN
    PERFORM fn_assert_ledger_entry_balanced(NEW.entry_id);
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER trg_ledger_entry_balanced_after_entry_insert
    AFTER INSERT ON ledger_entry
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION fn_check_ledger_entry_balance_after_entry_insert();

CREATE CONSTRAINT TRIGGER trg_ledger_entry_balanced_after_posting_insert
    AFTER INSERT ON posting
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION fn_check_ledger_entry_balance_after_posting_insert();

CREATE OR REPLACE FUNCTION fn_reject_ledger_append_only_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'Table % is append-only; % is not permitted', TG_TABLE_NAME, TG_OP;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_account_append_only_mutation
    BEFORE UPDATE OR DELETE ON account
    FOR EACH ROW
    EXECUTE FUNCTION fn_reject_ledger_append_only_mutation();
CREATE TRIGGER trg_account_append_only_truncate
    BEFORE TRUNCATE ON account
    FOR EACH STATEMENT
    EXECUTE FUNCTION fn_reject_ledger_append_only_mutation();

CREATE TRIGGER trg_ledger_entry_append_only_mutation
    BEFORE UPDATE OR DELETE ON ledger_entry
    FOR EACH ROW
    EXECUTE FUNCTION fn_reject_ledger_append_only_mutation();
CREATE TRIGGER trg_ledger_entry_append_only_truncate
    BEFORE TRUNCATE ON ledger_entry
    FOR EACH STATEMENT
    EXECUTE FUNCTION fn_reject_ledger_append_only_mutation();

CREATE TRIGGER trg_posting_append_only_mutation
    BEFORE UPDATE OR DELETE ON posting
    FOR EACH ROW
    EXECUTE FUNCTION fn_reject_ledger_append_only_mutation();
CREATE TRIGGER trg_posting_append_only_truncate
    BEFORE TRUNCATE ON posting
    FOR EACH STATEMENT
    EXECUTE FUNCTION fn_reject_ledger_append_only_mutation();

CREATE OR REPLACE FUNCTION fn_check_posting_currency()
RETURNS TRIGGER AS $$
DECLARE
    entry_currency CHAR(3);
    account_currency CHAR(3);
BEGIN
    SELECT ledger.currency, account.currency
    INTO entry_currency, account_currency
    FROM ledger_entry ledger
    JOIN account ON account.id = NEW.account_id
    WHERE ledger.id = NEW.entry_id;

    IF FOUND AND entry_currency <> account_currency THEN
        RAISE EXCEPTION
            'posting currency % does not match ledger entry currency % for entry %',
            account_currency, entry_currency, NEW.entry_id
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_posting_currency_consistency
    BEFORE INSERT ON posting
    FOR EACH ROW
    EXECUTE FUNCTION fn_check_posting_currency();

CREATE OR REPLACE FUNCTION fn_check_ledger_reversal()
RETURNS TRIGGER AS $$
DECLARE
    original_type TEXT;
    original_intent_id UUID;
    original_currency CHAR(3);
BEGIN
    IF NEW.entry_type <> 'REVERSAL' THEN
        RETURN NEW;
    END IF;

    SELECT entry_type, intent_id, currency
    INTO original_type, original_intent_id, original_currency
    FROM ledger_entry
    WHERE id = NEW.reverses_entry_id;

    IF NOT FOUND
       OR original_type = 'REVERSAL'
       OR original_intent_id <> NEW.intent_id
       OR original_currency <> NEW.currency THEN
        RAISE EXCEPTION
            'ledger reversal must reference an existing non-reversal entry with matching intent and currency'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_ledger_reversal_rules
    BEFORE INSERT ON ledger_entry
    FOR EACH ROW
    EXECUTE FUNCTION fn_check_ledger_reversal();

CREATE VIEW account_balance AS
SELECT account.id AS account_id,
       account.code,
       account.currency,
       account.normal_side,
       COALESCE(SUM(posting.debit_minor), 0) AS total_debit,
       COALESCE(SUM(posting.credit_minor), 0) AS total_credit,
       CASE account.normal_side
           WHEN 'DEBIT' THEN COALESCE(SUM(posting.debit_minor), 0)
                            - COALESCE(SUM(posting.credit_minor), 0)
           ELSE COALESCE(SUM(posting.credit_minor), 0)
                - COALESCE(SUM(posting.debit_minor), 0)
       END AS balance
FROM account
LEFT JOIN posting ON posting.account_id = account.id
GROUP BY account.id, account.code, account.currency, account.normal_side;
