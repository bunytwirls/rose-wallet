package com.mfs.wallet.wallet;

import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.flywaydb.core.Flyway;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Integration checks against a disposable PostgreSQL database migrated through V2. */
public final class WalletTransfersIntegration {
    public static void main(String[] args) throws Exception {
        require((args.length == 1 || args.length == 2) && "--disposable-database".equals(args[0]),
                "Pass --disposable-database to acknowledge that fixtures will be written");
        String url = System.getenv("WALLET_DB_URL");
        var ownerSource = new DriverManagerDataSource(url, "wallet_migrator",
                System.getenv("WALLET_MIGRATION_PASSWORD"));
        Flyway.configure().dataSource(ownerSource).defaultSchema("wallet").createSchemas(false).load().migrate();
        var owner = new JdbcTemplate(ownerSource);
        var runtimeSource = new DriverManagerDataSource(
                url, "wallet_runtime", System.getenv("WALLET_RUNTIME_PASSWORD"));
        var runtime = new JdbcTemplate(runtimeSource);
        var manager = new DataSourceTransactionManager(runtimeSource);
        int runs = args.length == 2 ? Integer.parseInt(args[1]) : 1;
        require(runs > 0, "Expected a positive run count");
        require(reconciles(runtime), "Opening balances should reconcile");
        verifyMoneyAndProfile(runtime, manager);
        verifyDatabaseConstraints(owner, runtime);
        verifyMidnight(owner, runtime, manager);
        for (int i = 0; i < runs; i++) {
            verifyTransfers(owner, runtime, manager);
            verifyFaucet(owner, runtime, manager);
            System.out.printf("Ledger integration run %d/%d passed.%n", i + 1, runs);
        }
        verifyReconciliation(owner, runtime, manager);
        verifyLockTimeout(owner, runtime, manager);
        System.out.println("Ledger reconciliation, generated sequences, and lock timeout checks passed.");
    }

    private static void verifyMoneyAndProfile(JdbcTemplate runtime, DataSourceTransactionManager manager) {
        var treasury = new com.mfs.wallet.shared.Money(-100);
        require(treasury.minus(new com.mfs.wallet.shared.Money(50)).minorUnits() == -150, "Signed money");
        try {
            new com.mfs.wallet.shared.Money(Long.MAX_VALUE).plus(new com.mfs.wallet.shared.Money(1));
            throw new AssertionError("Money overflow went undetected");
        } catch (ArithmeticException expected) {
            // Exact arithmetic rejects values outside the database representation.
        }
        for (String profile : new String[] {"default", "demo"}) {
            try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
                context.getEnvironment().setActiveProfiles(profile);
                context.registerBean(WalletTransfers.class,
                        () -> new WalletTransfers(runtime, manager, 150, java.time.Clock.systemUTC()));
                context.register(WalletFaucet.class);
                context.refresh();
                boolean available = !context.getBeansOfType(WalletFaucet.class).isEmpty();
                require(available == "demo".equals(profile),
                        "Faucet must only be available in the demo profile");
            }
        }
    }

    private static void verifyTransfers(JdbcTemplate owner, JdbcTemplate runtime, DataSourceTransactionManager manager)
            throws Exception {
        var transfers = new WalletTransfers(runtime, manager, 150, java.time.Clock.systemUTC());
        long sender = createWallet(owner);
        long recipient = createWallet(owner);
        fund(owner, sender, 500);
        UUID rollbackKey = UUID.randomUUID();
        owner.execute("ALTER TABLE wallet.outbox_events ADD CONSTRAINT test_reject_outbox CHECK (false) NOT VALID");
        try {
            try {
                transfers.send(sender, recipient, 100, rollbackKey);
                throw new AssertionError("Transfer unexpectedly passed the fault injection");
            } catch (DataAccessException expected) {
                require(expected.getMostSpecificCause().getMessage().contains("test_reject_outbox"),
                        "Expected outbox failure");
            }
            require(balance(owner, sender) == 500 && balance(owner, recipient) == 0, "Rollback balances");
            require(owner.queryForObject("SELECT count(*) FROM wallet.idempotency_keys WHERE idem_key = ?",
                    Long.class, rollbackKey) == 0, "Rollback idempotency claim");
        } finally {
            owner.execute("ALTER TABLE wallet.outbox_events DROP CONSTRAINT test_reject_outbox");
        }

        var receipts = new ArrayList<java.util.concurrent.Future<WalletTransfers.Receipt>>();
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 50; i++) {
                receipts.add(executor.submit(() -> {
                    start.await();
                    return transfers.send(sender, recipient, 100, rollbackKey);
                }));
            }
            start.countDown();
            var receipt = receipts.getFirst().get(30, TimeUnit.SECONDS);
            for (var result : receipts) {
                require(receipt.equals(result.get(30, TimeUnit.SECONDS)), "Replay receipt differs");
            }
            UUID id = receipt.transactionId();
            require(id.version() == 7, "Expected UUIDv7 transaction ID");
            require(owner.queryForObject("SELECT count(*) FROM wallet.ledger_entries WHERE transaction_id = ?",
                    Long.class, id) == 2, "Expected exactly two postings");
            require(owner.queryForObject("SELECT count(*) FROM wallet.outbox_events WHERE event_id = ?",
                    Long.class, id) == 1, "Expected one outbox event");
            require(owner.queryForObject("SELECT count(*) FROM wallet.audit_log WHERE actor_id = ?",
                    Long.class, sender) == 1, "Expected one audit record");
        }
        require(balance(owner, sender) == 400 && balance(owner, recipient) == 100, "Committed balances");
        reject(() -> transfers.send(sender, recipient, 99, rollbackKey), "IDEMPOTENCY_KEY_REUSED");
        reject(() -> transfers.send(sender, recipient, 51, UUID.randomUUID()), "DAILY_LIMIT");
        var competing = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> spendRemainingAllowance(transfers, sender, recipient, competing));
            var second = executor.submit(() -> spendRemainingAllowance(transfers, sender, recipient, competing));
            competing.countDown();
            require(first.get(30, TimeUnit.SECONDS) != second.get(30, TimeUnit.SECONDS),
                    "Exactly one competing debit should fit within the daily limit");
        }
        require(balance(owner, sender) == 360 && balance(owner, recipient) == 140, "Competing debit balances");
        owner.update("UPDATE wallet.idempotency_keys SET completed_at = clock_timestamp() - interval '73 hours'"
                + " WHERE user_id = ? AND idem_key = ?", sender, rollbackKey);
        reject(() -> transfers.send(sender, recipient, 100, rollbackKey), "IDEMPOTENCY_RESULT_EXPIRED");
        reject(() -> transfers.send(sender, recipient, 0, UUID.randomUUID()), "INVALID_TRANSFER");
        reject(() -> transfers.send(sender, recipient, -1, UUID.randomUUID()), "INVALID_TRANSFER");
        reject(() -> transfers.send(sender, sender, 1, UUID.randomUUID()), "INVALID_TRANSFER");
        reject(() -> transfers.send(sender, Long.MAX_VALUE, 1, UUID.randomUUID()), "WALLET_UNAVAILABLE");
        reject(() -> transfers.send(recipient, sender, 141, UUID.randomUUID()), "INSUFFICIENT_FUNDS");
        UUID reactivated = UUID.randomUUID();
        owner.update("UPDATE wallet.accounts SET status = 'INACTIVE' WHERE user_id = ?", recipient);
        reject(() -> transfers.send(sender, recipient, 10, reactivated), "WALLET_UNAVAILABLE");
        owner.update("UPDATE wallet.accounts SET status = 'ACTIVE' WHERE user_id = ?", recipient);
        var oppositeStart = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var forward = executor.submit(() -> {
                oppositeStart.await();
                return transfers.send(sender, recipient, 10, reactivated);
            });
            var reverse = executor.submit(() -> {
                oppositeStart.await();
                return transfers.send(recipient, sender, 10, UUID.randomUUID());
            });
            oppositeStart.countDown();
            forward.get(30, TimeUnit.SECONDS);
            reverse.get(30, TimeUnit.SECONDS);
        }
        require(balance(owner, sender) == 360 && balance(owner, recipient) == 140, "Opposite transfer balances");
        require(reconciles(runtime), "Committed transfers must reconcile");
    }

    private static void verifyDatabaseConstraints(JdbcTemplate owner, JdbcTemplate runtime) {
        long user = createWallet(owner);
        expectSqlState(() -> owner.update("INSERT INTO wallet.accounts (user_id, type) VALUES (?, 'USER')", user),
                "23505");
        expectSqlState(() -> owner.update("INSERT INTO wallet.accounts (type) VALUES ('TREASURY')"), "23505");
        expectSqlState(() -> owner.update("UPDATE wallet.accounts SET balance = -1 WHERE user_id = ?", user),
                "23514");
        expectSqlState(() -> runtime.update("UPDATE wallet.ledger_entries SET amount = 1 WHERE false"), "42501");
        expectSqlState(() -> runtime.update("DELETE FROM wallet.ledger_entries WHERE false"), "42501");
    }

    private static void expectSqlState(Runnable operation, String expected) {
        try {
            operation.run();
            throw new AssertionError("Expected SQL state " + expected);
        } catch (DataAccessException failure) {
            require(failure.getMostSpecificCause() instanceof java.sql.SQLException sql
                    && expected.equals(sql.getSQLState()), "Unexpected SQL failure " + failure);
        }
    }

    private static void verifyMidnight(JdbcTemplate owner, JdbcTemplate runtime, DataSourceTransactionManager manager) {
        long sender = createWallet(owner);
        long recipient = createWallet(owner);
        fund(owner, sender, 10);
        var before = java.time.Clock.fixed(java.time.Instant.parse("2026-12-01T17:59:59Z"), java.time.ZoneOffset.UTC);
        var after = java.time.Clock.offset(before, java.time.Duration.ofSeconds(1));
        new WalletTransfers(runtime, manager, 5, before).send(sender, recipient, 5, UUID.randomUUID());
        new WalletTransfers(runtime, manager, 5, after).send(sender, recipient, 5, UUID.randomUUID());
        require(owner.queryForList("""
                SELECT d.day::text FROM wallet.daily_usage d JOIN wallet.accounts a ON a.id = d.account_id
                WHERE a.user_id = ? ORDER BY d.day
                """, String.class, sender).equals(java.util.List.of("2026-12-01", "2026-12-02")),
                "Midnight in the business time zone must start a new allowance");
    }

    private static void verifyFaucet(JdbcTemplate owner, JdbcTemplate runtime, DataSourceTransactionManager manager)
            throws Exception {
        long existing = owner.queryForObject(
                "SELECT COALESCE(sum(amount), 0) FROM wallet.transactions WHERE type = 'FAUCET'", Long.class);
        var ledger = new WalletTransfers(runtime, manager, 150, java.time.Clock.systemUTC());
        var faucet = new WalletFaucet(ledger, 40, existing + 50);
        long first = createWallet(owner);
        long second = createWallet(owner);
        long third = createWallet(owner);
        UUID key = UUID.randomUUID();
        require(faucet.claim(first, 40, key).equals(faucet.claim(first, 40, key)), "Faucet replay differs");
        reject(() -> ledger.send(first, second, 40, key), "IDEMPOTENCY_KEY_REUSED");
        reject(() -> faucet.claim(first, 1, UUID.randomUUID()), "FAUCET_LIMIT");
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> claimFaucet(faucet, second, key, start));
            var b = executor.submit(() -> claimFaucet(faucet, third, key, start));
            start.countDown();
            require(a.get(30, TimeUnit.SECONDS) != b.get(30, TimeUnit.SECONDS), "Global cap overrun");
        }
        require(balance(owner, first) == 40 && balance(owner, second) + balance(owner, third) == 10,
                "Unexpected faucet balances");
        require(reconciles(runtime), "Faucet postings must reconcile");
    }

    private static boolean claimFaucet(WalletFaucet faucet, long user, UUID key, CountDownLatch start)
            throws InterruptedException {
        start.await();
        try {
            faucet.claim(user, 10, key);
            return true;
        } catch (WalletTransfers.Rejected rejected) {
            require("FAUCET_LIMIT".equals(rejected.getMessage()), "Unexpected faucet rejection");
            return false;
        }
    }

    private static void verifyReconciliation(JdbcTemplate owner, JdbcTemplate runtime,
            DataSourceTransactionManager manager) {
        long[] users = {createWallet(owner), createWallet(owner), createWallet(owner)};
        long[] expected = {100, 100, 100};
        for (long user : users) {
            fund(owner, user, 100);
        }
        var random = new java.util.Random(74167);
        var ledger = new WalletTransfers(runtime, manager, Long.MAX_VALUE, java.time.Clock.systemUTC());
        UUID latest = null;
        for (int i = 0; i < 80; i++) {
            int from = random.nextInt(users.length);
            int to = (from + random.nextInt(1, users.length)) % users.length;
            long amount = random.nextLong(1, 21);
            UUID key = UUID.randomUUID();
            if (expected[from] >= amount) {
                latest = ledger.send(users[from], users[to], amount, key).transactionId();
                expected[from] -= amount;
                expected[to] += amount;
            } else {
                reject(() -> ledger.send(users[from], users[to], amount, key), "INSUFFICIENT_FUNDS");
            }
        }
        for (int i = 0; i < users.length; i++) {
            require(balance(owner, users[i]) == expected[i], "Generated sequence differs from balance model");
        }
        require(latest != null && reconciles(runtime), "Generated postings must reconcile");
        var ownerTransaction = new org.springframework.transaction.support.TransactionTemplate(
                new DataSourceTransactionManager(owner.getDataSource()));
        UUID transaction = latest;
        for (String corruption : new String[] {
                "DELETE FROM wallet.ledger_entries WHERE transaction_id = ? AND direction = 'C'",
                "UPDATE wallet.ledger_entries SET amount = amount + 1 WHERE transaction_id = ? AND direction = 'C'",
                "UPDATE wallet.ledger_entries SET account_id = (SELECT id FROM wallet.accounts WHERE type = 'TREASURY')"
                        + " WHERE transaction_id = ? AND direction = 'C'",
                "UPDATE wallet.accounts SET balance = balance + 1 WHERE id ="
                        + " (SELECT to_account_id FROM wallet.transactions WHERE id = ?)"
        }) {
            ownerTransaction.executeWithoutResult(status -> {
                require(owner.update(corruption, transaction) == 1, "Corruption fixture did not change one row");
                require(!reconciles(owner), "Reconciliation missed corruption");
                status.setRollbackOnly();
            });
        }
        require(reconciles(runtime), "Corruption rollback must restore reconciliation");
    }

    private static void verifyLockTimeout(JdbcTemplate owner, JdbcTemplate runtime,
            DataSourceTransactionManager manager) {
        long sender = createWallet(owner);
        long receiver = createWallet(owner);
        fund(owner, sender, 10);
        var ledger = new WalletTransfers(runtime, manager, 100, java.time.Clock.systemUTC());
        var ownerTransaction = new org.springframework.transaction.support.TransactionTemplate(
                new DataSourceTransactionManager(owner.getDataSource()));
        UUID key = UUID.randomUUID();
        ownerTransaction.executeWithoutResult(status -> {
            owner.queryForObject("SELECT id FROM wallet.accounts WHERE user_id = ? FOR UPDATE", Long.class, sender);
            reject(() -> ledger.send(sender, receiver, 10, key), "TRANSFER_BUSY");
        });
        ledger.send(sender, receiver, 10, key);
        require(balance(owner, sender) == 0 && balance(owner, receiver) == 10, "Exact-balance retry failed");
    }

    private static boolean reconciles(JdbcTemplate jdbc) {
        return jdbc.queryForObject("SELECT count(*) FROM wallet.ledger_mismatches", Long.class) == 0;
    }

    private static long createWallet(JdbcTemplate owner) {
        long user = owner.queryForObject("""
                INSERT INTO wallet.users (phone, pin_hash, status) VALUES (?, 'fixture', 'ACTIVE') RETURNING id
                """, Long.class, UUID.randomUUID().toString());
        owner.update("INSERT INTO wallet.accounts (user_id, type) VALUES (?, 'USER')", user);
        return user;
    }

    private static void fund(JdbcTemplate owner, long user, long amount) {
        long treasury = owner.queryForObject("SELECT id FROM wallet.accounts WHERE type = 'TREASURY'", Long.class);
        long wallet = owner.queryForObject("SELECT id FROM wallet.accounts WHERE user_id = ?", Long.class, user);
        UUID id = UUID.randomUUID();
        owner.update("""
                INSERT INTO wallet.transactions (id, type, from_account_id, to_account_id, amount, created_at)
                VALUES (?, 'FAUCET', ?, ?, ?, now())
                """, id, treasury, wallet, amount);
        owner.update("""
                INSERT INTO wallet.ledger_entries (transaction_id, account_id, direction, amount, created_at)
                VALUES (?, ?, 'D', ?, now()), (?, ?, 'C', ?, now())
                """, id, treasury, amount, id, wallet, amount);
        owner.update("UPDATE wallet.accounts SET balance = balance - ? WHERE id = ?", amount, treasury);
        owner.update("UPDATE wallet.accounts SET balance = balance + ? WHERE id = ?", amount, wallet);
    }

    private static long balance(JdbcTemplate owner, long user) {
        return owner.queryForObject("SELECT balance FROM wallet.accounts WHERE user_id = ?", Long.class, user);
    }

    private static boolean spendRemainingAllowance(WalletTransfers transfers, long sender,
            long recipient, CountDownLatch start) throws InterruptedException {
        start.await();
        try {
            transfers.send(sender, recipient, 40, UUID.randomUUID());
            return true;
        } catch (WalletTransfers.Rejected rejected) {
            require("DAILY_LIMIT".equals(rejected.getMessage()), "Unexpected rejection " + rejected.getMessage());
            return false;
        }
    }

    private static void reject(Runnable transfer, String code) {
        try {
            transfer.run();
            throw new AssertionError("Expected rejection " + code);
        } catch (WalletTransfers.Rejected rejected) {
            require(code.equals(rejected.getMessage()), "Unexpected rejection " + rejected.getMessage());
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
