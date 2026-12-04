package com.mfs.wallet.wallet;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import com.mfs.wallet.wallet.AccountLocker.Account;
import com.mfs.wallet.wallet.LedgerWriter.Posting;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class WalletTransfers {
    private static final ZoneId BUSINESS_ZONE = ZoneOffset.ofHours(6);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final long dailyLimit;
    private final Clock clock;
    private final AccountLocker accountLocker;
    private final LedgerWriter journal;

    public WalletTransfers(JdbcTemplate jdbc, PlatformTransactionManager manager,
            @Value("${wallet.transfer.daily-limit-minor-units:5000000}") long dailyLimit, Clock clock) {
        if (dailyLimit <= 0) {
            throw new IllegalArgumentException("Transfer daily limit must be positive");
        }
        this.jdbc = jdbc;
        this.accountLocker = new AccountLocker(jdbc);
        this.journal = new LedgerWriter(jdbc);
        this.transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.dailyLimit = dailyLimit;
        this.clock = clock;
    }

    public Receipt send(long senderUserId, long recipientUserId, long amountMinorUnits, UUID key) {
        if (senderUserId <= 0 || recipientUserId <= 0 || senderUserId == recipientUserId
                || amountMinorUnits <= 0 || key == null) {
            throw new Rejected("INVALID_TRANSFER");
        }
        return withRetries(() -> post(senderUserId, recipientUserId, amountMinorUnits, key));
    }

    Receipt fund(long user, long amount, UUID key, long accountCap, long globalCap) {
        if (user <= 0 || amount <= 0 || key == null) {
            throw new Rejected("INVALID_FAUCET_CLAIM");
        }
        return withRetries(() -> {
            Receipt prior = claim(user, key, fingerprint((byte) 2, user, amount));
            if (prior != null) {
                return prior;
            }
            lockUsers(user, user);
            var accounts = accountLocker.treasuryAndWallet(user);
            Account treasury = accounts.getFirst().userId() == 0 ? accounts.getFirst() : accounts.getLast();
            Account wallet = accounts.getFirst().userId() == user ? accounts.getFirst() : accounts.getLast();
            boolean fits = jdbc.queryForObject("""
                    SELECT COALESCE(sum(amount) FILTER (WHERE to_account_id = ?), 0) + ? <= ?
                       AND COALESCE(sum(amount), 0) + ? <= ?
                    FROM wallet.transactions WHERE from_account_id = ? AND type = 'FAUCET'
                    """, Boolean.class, wallet.id(), amount, accountCap, amount, globalCap, treasury.id());
            if (!fits) {
                throw new Rejected("FAUCET_LIMIT");
            }
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            return write("FAUCET", user, user, treasury, wallet, amount, key, now);
        });
    }

    private Receipt withRetries(Supplier<Receipt> work) {
        for (int attempt = 0; ; attempt++) {
            try {
                return Objects.requireNonNull(transaction.execute(status -> {
                    jdbc.execute("SET LOCAL lock_timeout = '2s'");
                    return work.get();
                }));
            } catch (DataAccessException failure) {
                if (!isLockFailure(failure)) {
                    throw failure;
                }
                if (attempt == 2) {
                    throw new Rejected("TRANSFER_BUSY");
                }
                try {
                    Thread.sleep(ThreadLocalRandom.current().nextLong(10, 51));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new Rejected("TRANSFER_BUSY");
                }
            }
        }
    }

    private Receipt claim(long sender, UUID key, byte[] fingerprint) {
        int claimed = jdbc.update("""
                INSERT INTO wallet.idempotency_keys (user_id, idem_key, request_hash)
                SELECT id, ?, ? FROM wallet.users WHERE id = ?
                ON CONFLICT (user_id, idem_key) DO NOTHING
                """, key, fingerprint, sender);
        return claimed == 0 ? replay(sender, key, fingerprint) : null;
    }

    private void lockUsers(long sender, long recipient) {
        var users = jdbc.queryForList("""
                SELECT status FROM wallet.users WHERE id IN (?, ?)
                ORDER BY id FOR NO KEY UPDATE
                """, String.class, sender, recipient);
        if (users.size() != (sender == recipient ? 1 : 2)
                || users.stream().anyMatch(status -> !status.equals("ACTIVE"))) {
            throw new Rejected("WALLET_UNAVAILABLE");
        }
    }

    private Receipt post(long sender, long recipient, long amount, UUID key) {
        Receipt prior = claim(sender, key, fingerprint((byte) 1, recipient, amount));
        if (prior != null) {
            return prior;
        }
        lockUsers(sender, recipient);
        var accounts = accountLocker.wallets(sender, recipient);
        Account from = accounts.get(0).userId() == sender ? accounts.get(0) : accounts.get(1);
        Account to = accounts.get(0).userId() == sender ? accounts.get(1) : accounts.get(0);

        if (from.balance().minorUnits() < amount) {
            throw new Rejected("INSUFFICIENT_FUNDS");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        LocalDate day = LocalDate.ofInstant(now, BUSINESS_ZONE);
        long used = jdbc.queryForObject("""
                SELECT COALESCE((SELECT amount FROM wallet.daily_usage WHERE account_id = ? AND day = ?), 0)
                """, Long.class, from.id(), day);
        if (used > dailyLimit || amount > dailyLimit - used) {
            throw new Rejected("DAILY_LIMIT");
        }

        jdbc.update("""
                INSERT INTO wallet.daily_usage (account_id, day, amount) VALUES (?, ?, ?)
                ON CONFLICT (account_id, day) DO UPDATE SET amount = EXCLUDED.amount
                """, from.id(), day, used + amount);
        return write("TRANSFER", sender, recipient, from, to, amount, key, now);
    }

    private Receipt write(String type, long actor, long recipient, Account from, Account to,
            long amount, UUID key, Instant now) {
        UUID id = transactionId(now);
        Timestamp created = Timestamp.from(now);
        jdbc.update("""
                INSERT INTO wallet.transactions (id, type, from_account_id, to_account_id, amount, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, id, type, from.id(), to.id(), amount, created);
        journal.post(id, created, java.util.List.of(
                new Posting(from.id(), from.balance(), amount, true),
                new Posting(to.id(), to.balance(), amount, false)));
        String event = type + "_COMMITTED";
        jdbc.update("""
                INSERT INTO wallet.outbox_events (event_id, event_type, payload)
                VALUES (?, ?, jsonb_build_object('transactionId', ?::uuid, 'recipientUserId', ?::bigint))
                """, id, event, id, recipient);
        jdbc.update("""
                INSERT INTO wallet.audit_log (actor_id, action, metadata)
                VALUES (?, ?, jsonb_build_object('transactionId', ?::uuid))
                """, actor, event, id);
        jdbc.update("""
                UPDATE wallet.idempotency_keys SET transaction_id = ?, completed_at = clock_timestamp()
                WHERE user_id = ? AND idem_key = ?
                """, id, actor, key);
        return new Receipt(id, amount, now);
    }

    Receipt operationReceipt(long actor, UUID key) {
        return jdbc.query("""
                SELECT t.id, t.amount, t.created_at
                FROM wallet.idempotency_keys k JOIN wallet.transactions t ON t.id = k.transaction_id
                WHERE k.user_id = ? AND k.idem_key = ?
                """, rows -> rows.next() ? new Receipt(rows.getObject("id", UUID.class),
                        rows.getLong("amount"), rows.getTimestamp("created_at").toInstant()) : null, actor, key);
    }

    private Receipt replay(long sender, UUID key, byte[] fingerprint) {
        return jdbc.query("""
                SELECT k.request_hash, k.completed_at > clock_timestamp() - interval '72 hours' AS replayable,
                       t.id, t.amount, t.created_at
                FROM wallet.idempotency_keys k JOIN wallet.transactions t ON t.id = k.transaction_id
                WHERE k.user_id = ? AND k.idem_key = ?
                """, rows -> {
                    if (!rows.next()) {
                        throw new Rejected("WALLET_UNAVAILABLE");
                    }
                    if (!MessageDigest.isEqual(fingerprint, rows.getBytes("request_hash"))) {
                        throw new Rejected("IDEMPOTENCY_KEY_REUSED");
                    }
                    if (!rows.getBoolean("replayable")) {
                        throw new Rejected("IDEMPOTENCY_RESULT_EXPIRED");
                    }
                    return new Receipt(rows.getObject("id", UUID.class), rows.getLong("amount"),
                            rows.getTimestamp("created_at").toInstant());
                }, sender, key);
    }

    private static byte[] fingerprint(byte operation, long recipient, long amount) {
        byte[] payload = ByteBuffer.allocate(17).put(operation).putLong(recipient).putLong(amount).array();
        try {
            return MessageDigest.getInstance("SHA-256").digest(payload);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    private static UUID transactionId(Instant now) {
        UUID random = UUID.randomUUID();
        long high = (now.toEpochMilli() << 16) | 0x7000L | (random.getMostSignificantBits() & 0xfffL);
        return new UUID(high, random.getLeastSignificantBits());
    }

    private static boolean isLockFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.sql.SQLException sql
                    && ("40P01".equals(sql.getSQLState()) || "55P03".equals(sql.getSQLState()))) {
                return true;
            }
        }
        return false;
    }

    public record Receipt(UUID transactionId, long amountMinorUnits, Instant createdAt) {}

    public static final class Rejected extends RuntimeException {
        public Rejected(String code) {
            super(code);
        }
    }
}
