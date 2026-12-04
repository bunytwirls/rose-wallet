package com.mfs.wallet.wallet;

import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

import com.mfs.wallet.shared.Money;
import org.springframework.jdbc.core.JdbcTemplate;

/** Appends balanced lines and updates the projections for accounts already locked by the caller. */
final class LedgerWriter {
    private final JdbcTemplate jdbc;

    LedgerWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void post(UUID transaction, Timestamp timestamp, List<Posting> postings) {
        long debit = 0;
        long credit = 0;
        var lines = new java.util.ArrayList<Object[]>(postings.size());
        var updates = new java.util.ArrayList<Object[]>(postings.size());
        try {
            for (Posting posting : postings) {
                if (posting.amount() <= 0) {
                    throw new IllegalArgumentException("A posting must be positive");
                }
                Money amount = new Money(posting.amount());
                Money projected;
                if (posting.debit()) {
                    debit = Math.addExact(debit, amount.minorUnits());
                    projected = posting.openingBalance().minus(amount);
                } else {
                    credit = Math.addExact(credit, amount.minorUnits());
                    projected = posting.openingBalance().plus(amount);
                }
                lines.add(new Object[] {transaction, posting.accountId(), posting.debit() ? "D" : "C",
                        amount.minorUnits(), timestamp});
                updates.add(new Object[] {projected.minorUnits(), posting.accountId()});
            }
        } catch (ArithmeticException overflow) {
            throw new WalletTransfers.Rejected("BALANCE_OVERFLOW");
        }
        if (debit <= 0 || debit != credit) {
            throw new IllegalArgumentException("Journal lines must balance");
        }
        jdbc.batchUpdate("""
                INSERT INTO wallet.ledger_entries (transaction_id, account_id, direction, amount, created_at)
                VALUES (?, ?, ?, ?, ?)
                """, lines);
        jdbc.batchUpdate("UPDATE wallet.accounts SET balance = ? WHERE id = ?", updates);
    }

    record Posting(long accountId, Money openingBalance, long amount, boolean debit) {}
}
