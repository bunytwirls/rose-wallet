package com.mfs.wallet.wallet;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import com.mfs.wallet.shared.Money;
import com.mfs.wallet.wallet.LedgerWriter.Posting;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LoanLedger {
    private final JdbcTemplate jdbc;
    private final LedgerWriter journal;

    LoanLedger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.journal = new LedgerWriter(jdbc);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void postDisbursement(long user, UUID loan, UUID transaction, long principal, long cap, Instant now) {
        var accounts = lock(user);
        if (accounts.receivable().balance().minorUnits() < principal - cap) {
            throw new WalletTransfers.Rejected("LOAN_PORTFOLIO_LIMIT");
        }
        move(transaction, loan, "LOAN_DISBURSEMENT", user, accounts.receivable(), accounts.wallet(),
                accounts.income(), principal, 0, now);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void postRepayment(long user, UUID loan, UUID transaction, long principal, long interest, Instant now) {
        var accounts = lock(user);
        move(transaction, loan, "LOAN_REPAYMENT", user, accounts.wallet(), accounts.receivable(),
                accounts.income(), principal, interest, now);
    }

    private Accounts lock(long user) {
        var accounts = jdbc.query("""
                SELECT id, type, balance FROM wallet.accounts
                WHERE (user_id = ? OR type IN ('LOAN_RECEIVABLE', 'INTEREST_INCOME')) AND status = 'ACTIVE'
                ORDER BY id FOR NO KEY UPDATE
                """, (row, index) -> new Account(row.getLong("id"), row.getString("type"),
                new Money(row.getLong("balance"))), user);
        if (accounts.size() != 3) {
            throw new WalletTransfers.Rejected("WALLET_UNAVAILABLE");
        }
        return new Accounts(find(accounts, "USER"), find(accounts, "LOAN_RECEIVABLE"), find(accounts, "INTEREST_INCOME"));
    }

    private static Account find(java.util.List<Account> accounts, String type) {
        return accounts.stream().filter(account -> type.equals(account.type())).findFirst().orElseThrow();
    }

    private void move(UUID transaction, UUID loan, String type, long user, Account from, Account to,
            Account income, long principal, long interest, Instant now) {
        long total = Math.addExact(principal, interest);
        if ("USER".equals(from.type()) && from.balance().minorUnits() < total) {
            throw new WalletTransfers.Rejected("INSUFFICIENT_FUNDS");
        }
        Timestamp at = Timestamp.from(now);
        jdbc.update("""
                INSERT INTO wallet.transactions
                    (id, type, from_account_id, to_account_id, amount, created_at, loan_id, principal_amount, interest_amount)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, transaction, type, from.id(), to.id(), total, at, loan, principal, interest);
        var postings = new java.util.ArrayList<Posting>();
        postings.add(new Posting(from.id(), from.balance(), total, true));
        if (principal > 0) {
            postings.add(new Posting(to.id(), to.balance(), principal, false));
        }
        if (interest > 0) {
            postings.add(new Posting(income.id(), income.balance(), interest, false));
        }
        journal.post(transaction, at, postings);
        String event = type + "_COMMITTED";
        jdbc.update("""
                INSERT INTO wallet.outbox_events (event_id, event_type, payload)
                VALUES (?, ?, jsonb_build_object('transactionId', ?::uuid, 'recipientUserId', ?::bigint))
                """, transaction, event, transaction, user);
        jdbc.update("""
                INSERT INTO wallet.audit_log (actor_id, action, metadata)
                VALUES (?, ?, jsonb_build_object('transactionId', ?::uuid))
                """, user, event, transaction);
    }

    private record Account(long id, String type, Money balance) {}
    private record Accounts(Account wallet, Account receivable, Account income) {}
}
