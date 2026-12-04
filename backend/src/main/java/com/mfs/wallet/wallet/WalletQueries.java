package com.mfs.wallet.wallet;

import java.nio.ByteBuffer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import com.mfs.wallet.identity.IdentityService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
class WalletQueries {
    private static final ZoneId BUSINESS_ZONE = ZoneOffset.ofHours(6);
    private static final int PAGE_SIZE = 20;
    private static final String SUMMARY = """
            SELECT t.id, t.type, t.amount, t.created_at, t.from_account_id, t.to_account_id
            FROM wallet.transactions t
            """;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final long dailyLimit;

    WalletQueries(JdbcTemplate jdbc, Clock clock,
            @Value("${wallet.transfer.daily-limit-minor-units:5000000}") long dailyLimit) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.dailyLimit = dailyLimit;
    }

    Balance balance(long user) {
        LocalDate today = LocalDate.ofInstant(clock.instant(), BUSINESS_ZONE);
        var result = jdbc.query("""
                SELECT a.balance, COALESCE(d.amount, 0) AS used
                FROM wallet.accounts a LEFT JOIN wallet.daily_usage d ON d.account_id = a.id AND d.day = ?
                WHERE a.user_id = ?
                """, rows -> rows.next() ? new Balance(rows.getLong("balance"), rows.getLong("used"),
                        Math.max(0, dailyLimit - rows.getLong("used"))) : null, today, user);
        if (result == null) {
            throw new WalletTransfers.Rejected("WALLET_UNAVAILABLE");
        }
        return result;
    }

    Transaction detail(long user, UUID id) {
        long account = account(user);
        return jdbc.query(SUMMARY + " WHERE t.id = ?", rows -> {
            if (!rows.next()) {
                throw new IdentityService.Rejected(404, "TRANSACTION_NOT_FOUND");
            }
            return transaction(rows, account);
        }, id);
    }

    Page history(long user, String encoded, String type, LocalDate from, LocalDate to) {
        if (type != null && !List.of("TRANSFER", "FAUCET", "LOAN_DISBURSEMENT", "LOAN_REPAYMENT").contains(type)
                || from != null && to != null && from.isAfter(to)
                || from != null && (from.getYear() < 1 || from.getYear() > 9999)
                || to != null && (to.getYear() < 1 || to.getYear() > 9999)) {
            throw new IdentityService.Rejected(400, "INVALID_FILTER");
        }
        Cursor cursor = encoded == null ? null : decode(encoded);
        long account = account(user);
        var parameters = new ArrayList<Object>();
        parameters.add(account);
        parameters.add(account);
        var sql = new StringBuilder(SUMMARY).append(" WHERE (t.from_account_id = ? OR t.to_account_id = ?)");
        if (type != null) {
            sql.append(" AND t.type = ?");
            parameters.add(type);
        }
        if (from != null) {
            sql.append(" AND t.created_at >= ?");
            parameters.add(Timestamp.from(from.atStartOfDay(BUSINESS_ZONE).toInstant()));
        }
        if (to != null) {
            sql.append(" AND t.created_at < ?");
            parameters.add(Timestamp.from(to.plusDays(1).atStartOfDay(BUSINESS_ZONE).toInstant()));
        }
        if (cursor != null) {
            sql.append(" AND (t.created_at, t.id) < (?, ?)");
            parameters.add(Timestamp.from(cursor.time()));
            parameters.add(cursor.id());
        }
        sql.append(" ORDER BY t.created_at DESC, t.id DESC LIMIT ").append(PAGE_SIZE + 1);
        var items = jdbc.query(sql.toString(), (rows, index) -> transaction(rows, account), parameters.toArray());
        if (items.size() <= PAGE_SIZE) {
            return new Page(items, null);
        }
        List<Transaction> visible = List.copyOf(items.subList(0, PAGE_SIZE));
        return new Page(visible, encode(visible.getLast()));
    }

    private long account(long user) {
        Long result = jdbc.query("SELECT id FROM wallet.accounts WHERE user_id = ?",
                rows -> rows.next() ? rows.getLong(1) : null, user);
        if (result == null) {
            throw new WalletTransfers.Rejected("WALLET_UNAVAILABLE");
        }
        return result;
    }

    private static Transaction transaction(ResultSet row, long account) throws SQLException {
        long from = row.getLong("from_account_id");
        if (from != account && row.getLong("to_account_id") != account) {
            throw new IdentityService.Rejected(403, "TRANSACTION_FORBIDDEN");
        }
        return new Transaction(row.getObject("id", UUID.class), row.getString("type"), row.getLong("amount"),
                row.getTimestamp("created_at").toInstant(), from == account ? "OUT" : "IN");
    }

    private static String encode(Transaction entry) {
        var buffer = ByteBuffer.allocate(28);
        buffer.putLong(entry.createdAt().getEpochSecond()).putInt(entry.createdAt().getNano())
                .putLong(entry.transactionId().getMostSignificantBits()).putLong(entry.transactionId().getLeastSignificantBits());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buffer.array());
    }

    private static Cursor decode(String encoded) {
        if (encoded.length() == 38) {
            try {
                byte[] bytes = Base64.getUrlDecoder().decode(encoded);
                if (bytes.length == 28) {
                    var buffer = ByteBuffer.wrap(bytes);
                    long seconds = buffer.getLong();
                    int nanos = buffer.getInt();
                    if (nanos >= 0 && nanos < 1_000_000_000 && seconds >= -62_135_596_800L
                            && seconds <= 253_402_300_799L) {
                        return new Cursor(Instant.ofEpochSecond(seconds, nanos), new UUID(buffer.getLong(), buffer.getLong()));
                    }
                }
            } catch (IllegalArgumentException malformed) {
                // Malformed cursor is reported below.
            }
        }
        throw new IdentityService.Rejected(400, "INVALID_CURSOR");
    }

    record Balance(long balanceMinorUnits, long dailyUsedMinorUnits, long dailyRemainingMinorUnits) {}
    record Transaction(UUID transactionId, String type, long amountMinorUnits, Instant createdAt, String direction) {}
    record Page(List<Transaction> items, String nextCursor) {}
    private record Cursor(Instant time, UUID id) {}
}
