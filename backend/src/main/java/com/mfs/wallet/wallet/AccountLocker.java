package com.mfs.wallet.wallet;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import com.mfs.wallet.shared.Money;
import org.springframework.jdbc.core.JdbcTemplate;

final class AccountLocker {
    private final JdbcTemplate jdbc;

    AccountLocker(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<Account> wallets(long first, long second) {
        return requireActivePair(jdbc.query("""
                SELECT id, user_id, balance, status FROM wallet.accounts
                WHERE type = 'USER' AND user_id IN (?, ?) ORDER BY id FOR NO KEY UPDATE
                """, AccountLocker::read, first, second));
    }

    List<Account> treasuryAndWallet(long user) {
        return requireActivePair(jdbc.query("""
                SELECT id, user_id, balance, status FROM wallet.accounts
                WHERE type = 'TREASURY' OR (type = 'USER' AND user_id = ?)
                ORDER BY id FOR NO KEY UPDATE
                """, AccountLocker::read, user));
    }

    private static List<Account> requireActivePair(List<Account> accounts) {
        if (accounts.size() != 2 || accounts.stream().anyMatch(account -> !account.status().equals("ACTIVE"))) {
            throw new WalletTransfers.Rejected("WALLET_UNAVAILABLE");
        }
        return accounts;
    }

    private static Account read(ResultSet row, int index) throws SQLException {
        return new Account(row.getLong("id"), row.getLong("user_id"),
                new Money(row.getLong("balance")), row.getString("status"));
    }

    record Account(long id, long userId, Money balance, String status) {}
}
