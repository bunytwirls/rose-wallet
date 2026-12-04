package com.mfs.wallet.notification;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.flywaydb.core.Flyway;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

public final class NotificationIntegration {
    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !"--disposable-database".equals(args[0])) {
            throw new IllegalArgumentException("Use a disposable database");
        }
        String url = System.getenv("WALLET_DB_URL");
        var ownerSource = new DriverManagerDataSource(url, "wallet_migrator",
                System.getenv("WALLET_MIGRATION_PASSWORD"));
        Flyway.configure().dataSource(ownerSource).defaultSchema("wallet").createSchemas(false).load().migrate();
        var owner = new JdbcTemplate(ownerSource);
        var source = new DriverManagerDataSource(url, "wallet_runtime", System.getenv("WALLET_RUNTIME_PASSWORD"));
        var relay = new Notifications(new JdbcTemplate(source), new DataSourceTransactionManager(source));
        UUID event = UUID.randomUUID();
        long user = owner.queryForObject("""
                INSERT INTO wallet.users (phone, pin_hash) VALUES (?, 'fixture') RETURNING id
                """, Long.class, event.toString());
        owner.update("""
                INSERT INTO wallet.outbox_events (event_id, event_type, payload)
                VALUES (?, 'TRANSFER_COMMITTED', jsonb_build_object('recipientUserId', ?::bigint, 'transactionId', ?::uuid))
                """, event, user, event);
        owner.execute("""
                ALTER TABLE wallet.outbox_events ADD CONSTRAINT relay_failure
                CHECK (published_at IS NULL) NOT VALID
                """);
        try {
            try {
                relay.relay();
                throw new AssertionError("The relay unexpectedly passed the injected failure");
            } catch (DataAccessException expected) {
                require(expected.getMostSpecificCause().getMessage().contains("relay_failure"), "Wrong relay error");
            }
            require(relay.feed(user).isEmpty(), "A failed publication exposed a notification");
            require(owner.queryForObject("""
                    SELECT published_at IS NULL FROM wallet.outbox_events WHERE event_id = ?
                    """, Boolean.class, event), "A failed publication marked the outbox row delivered");
        } finally {
            owner.execute("ALTER TABLE wallet.outbox_events DROP CONSTRAINT relay_failure");
        }
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(relay::relay);
            var second = workers.submit(relay::relay);
            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);
        }
        relay.relay();
        require(relay.feed(user).size() == 1 && relay.feed(user).getFirst().id().equals(event),
                "Concurrent delivery or retry duplicated the notification");
        require(relay.feed(user + 1).stream().noneMatch(item -> item.id().equals(event)), "Feed isolation failed");
        System.out.println("Notification rollback, competing relay, retry, and feed isolation passed.");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
