CREATE VIEW wallet.ledger_mismatches AS
WITH transaction_lines AS (
    SELECT t.id, t.type, sender.type AS sender_type, recipient.type AS recipient_type,
           count(e.id) AS entries,
           count(e.id) FILTER (WHERE e.direction = 'D' AND e.account_id = t.from_account_id
                               AND e.amount = t.amount) AS matching_debits,
           count(e.id) FILTER (WHERE e.direction = 'C' AND e.account_id = t.to_account_id
                               AND e.amount = t.amount) AS matching_credits
    FROM wallet.transactions t
    JOIN wallet.accounts sender ON sender.id = t.from_account_id
    JOIN wallet.accounts recipient ON recipient.id = t.to_account_id
    LEFT JOIN wallet.ledger_entries e ON e.transaction_id = t.id
    GROUP BY t.id, sender.type, recipient.type
), account_totals AS (
    SELECT a.id, a.balance,
           COALESCE(sum(CASE e.direction WHEN 'C' THEN e.amount ELSE -e.amount END), 0) AS posted
    FROM wallet.accounts a
    LEFT JOIN wallet.ledger_entries e ON e.account_id = a.id
    GROUP BY a.id
)
SELECT 'TRANSACTION'::text AS scope, id::text AS reference
FROM transaction_lines
WHERE entries <> 2 OR matching_debits <> 1 OR matching_credits <> 1
   OR recipient_type <> 'USER'
   OR (type = 'TRANSFER' AND sender_type <> 'USER')
   OR (type = 'FAUCET' AND sender_type <> 'TREASURY')
UNION ALL
SELECT 'ACCOUNT', id::text FROM account_totals WHERE balance <> posted
UNION ALL
SELECT 'GLOBAL', 'wallet' FROM account_totals HAVING COALESCE(sum(balance), 0) <> 0;

GRANT SELECT ON wallet.ledger_mismatches TO wallet_runtime;
