CREATE TABLE wallet.loans (
    id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES wallet.users(id),
    principal BIGINT NOT NULL CHECK (principal > 0),
    outstanding_principal BIGINT NOT NULL CHECK (outstanding_principal BETWEEN 0 AND principal),
    annual_rate_bps INTEGER NOT NULL CHECK (annual_rate_bps BETWEEN 0 AND 10000),
    term_months INTEGER NOT NULL CHECK (term_months IN (3, 6, 12)),
    status TEXT NOT NULL CHECK (status IN ('ACTIVE', 'CLOSED')),
    disbursed_at TIMESTAMPTZ NOT NULL,
    closed_at TIMESTAMPTZ,
    CHECK ((status = 'CLOSED') = (closed_at IS NOT NULL)),
    CHECK (status <> 'CLOSED' OR outstanding_principal = 0)
);
CREATE UNIQUE INDEX one_active_loan ON wallet.loans (user_id) WHERE status = 'ACTIVE';

CREATE TABLE wallet.loan_installments (
    loan_id UUID NOT NULL REFERENCES wallet.loans(id),
    sequence INTEGER NOT NULL CHECK (sequence > 0),
    due_date DATE NOT NULL,
    principal_due BIGINT NOT NULL CHECK (principal_due >= 0),
    interest_due BIGINT NOT NULL CHECK (interest_due >= 0),
    principal_paid BIGINT NOT NULL DEFAULT 0 CHECK (principal_paid BETWEEN 0 AND principal_due),
    interest_paid BIGINT NOT NULL DEFAULT 0 CHECK (interest_paid BETWEEN 0 AND interest_due),
    interest_waived BIGINT NOT NULL DEFAULT 0 CHECK (interest_waived BETWEEN 0 AND interest_due - interest_paid),
    PRIMARY KEY (loan_id, sequence)
);

ALTER TABLE wallet.transactions
    DROP CONSTRAINT transactions_type_check,
    ADD COLUMN loan_id UUID REFERENCES wallet.loans(id),
    ADD COLUMN principal_amount BIGINT NOT NULL DEFAULT 0 CHECK (principal_amount >= 0),
    ADD COLUMN interest_amount BIGINT NOT NULL DEFAULT 0 CHECK (interest_amount >= 0),
    ADD CONSTRAINT transactions_loan_shape CHECK (
        (type IN ('TRANSFER', 'FAUCET') AND loan_id IS NULL AND principal_amount = 0 AND interest_amount = 0)
        OR (type = 'LOAN_DISBURSEMENT' AND loan_id IS NOT NULL AND principal_amount = amount AND interest_amount = 0)
        OR (type = 'LOAN_REPAYMENT' AND loan_id IS NOT NULL AND principal_amount = amount - interest_amount)
    );
CREATE INDEX transactions_loan ON wallet.transactions (loan_id) WHERE loan_id IS NOT NULL;

GRANT SELECT, INSERT ON wallet.loans, wallet.loan_installments TO wallet_runtime;
GRANT UPDATE (outstanding_principal, status, closed_at) ON wallet.loans TO wallet_runtime;
GRANT UPDATE (principal_paid, interest_paid, interest_waived) ON wallet.loan_installments TO wallet_runtime;

CREATE OR REPLACE VIEW wallet.ledger_mismatches AS
WITH expected AS (
    SELECT id, from_account_id AS account_id, 'D'::char(1) AS direction, amount FROM wallet.transactions
    UNION ALL
    SELECT id, to_account_id, 'C'::char(1),
           CASE WHEN type = 'LOAN_REPAYMENT' THEN principal_amount ELSE amount END
    FROM wallet.transactions WHERE type <> 'LOAN_REPAYMENT' OR principal_amount > 0
    UNION ALL
    SELECT t.id, a.id, 'C'::char(1), t.interest_amount
    FROM wallet.transactions t CROSS JOIN wallet.accounts a
    WHERE t.type = 'LOAN_REPAYMENT' AND t.interest_amount > 0 AND a.type = 'INTEREST_INCOME'
), postings AS (
    SELECT transaction_id AS id, account_id, direction, amount FROM wallet.ledger_entries
), differences AS (
    (SELECT * FROM expected EXCEPT ALL SELECT * FROM postings)
    UNION ALL
    (SELECT * FROM postings EXCEPT ALL SELECT * FROM expected)
), account_totals AS (
    SELECT a.id, a.balance, COALESCE(sum(CASE e.direction WHEN 'C' THEN e.amount ELSE -e.amount END), 0) AS posted
    FROM wallet.accounts a LEFT JOIN wallet.ledger_entries e ON e.account_id = a.id GROUP BY a.id
), loan_totals AS (
    SELECT l.id, l.outstanding_principal, l.status,
           COALESCE(sum(i.principal_due - i.principal_paid), 0) AS scheduled,
           COALESCE(sum(i.interest_due - i.interest_paid - i.interest_waived), 0) AS interest,
           COALESCE((SELECT sum(CASE t.type WHEN 'LOAN_DISBURSEMENT' THEN t.principal_amount
                    ELSE -t.principal_amount END) FROM wallet.transactions t WHERE t.loan_id = l.id), 0) AS posted
    FROM wallet.loans l LEFT JOIN wallet.loan_installments i ON i.loan_id = l.id GROUP BY l.id
)
SELECT 'TRANSACTION'::text AS scope, id::text AS reference FROM differences GROUP BY id
UNION ALL
SELECT 'TRANSACTION', t.id::text FROM wallet.transactions t
JOIN wallet.accounts a ON a.id=t.from_account_id JOIN wallet.accounts b ON b.id=t.to_account_id
WHERE NOT (
    (t.type = 'TRANSFER' AND a.type = 'USER' AND b.type = 'USER')
    OR (t.type = 'FAUCET' AND a.type = 'TREASURY' AND b.type = 'USER')
    OR (t.type = 'LOAN_DISBURSEMENT' AND a.type = 'LOAN_RECEIVABLE' AND b.type = 'USER')
    OR (t.type = 'LOAN_REPAYMENT' AND a.type = 'USER' AND b.type = 'LOAN_RECEIVABLE')
)
UNION ALL
SELECT 'ACCOUNT', id::text FROM account_totals WHERE balance <> posted
UNION ALL
SELECT 'GLOBAL', 'wallet' FROM account_totals HAVING COALESCE(sum(balance), 0) <> 0
UNION ALL
SELECT 'LOAN', id::text FROM loan_totals
WHERE scheduled <> outstanding_principal OR posted <> outstanding_principal
   OR (status = 'CLOSED' AND (scheduled <> 0 OR interest <> 0))
UNION ALL
SELECT 'PORTFOLIO', 'wallet' FROM wallet.accounts
WHERE type = 'LOAN_RECEIVABLE'
  AND -balance::numeric <> (SELECT COALESCE(sum(outstanding_principal), 0) FROM wallet.loans);
