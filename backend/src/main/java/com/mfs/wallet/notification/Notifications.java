package com.mfs.wallet.notification;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class Notifications {
    private static final int BATCH_SIZE = 100;
    private static final int BATCH_BUDGET = 10;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    Notifications(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
    }

    @Scheduled(fixedDelay = 1000)
    void relay() {
        for (int batch = 0; batch < BATCH_BUDGET; batch++) {
            Integer count = tx.execute(status -> jdbc.update("""
                WITH pending AS (
                    SELECT id, event_id, event_type, payload
                    FROM wallet.outbox_events
                    WHERE published_at IS NULL
                    ORDER BY id
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                ), delivered AS (
                    INSERT INTO wallet.notifications (user_id, event_id, type, body)
                    SELECT (payload ->> 'recipientUserId')::bigint, event_id, event_type, payload
                    FROM pending
                    ON CONFLICT (event_id) DO NOTHING
                )
                UPDATE wallet.outbox_events e SET published_at = clock_timestamp()
                FROM pending p WHERE e.id = p.id
                """, BATCH_SIZE));
            if (count == null || count < BATCH_SIZE) {
                break;
            }
        }
    }

    List<Notification> feed(long user) {
        return jdbc.query("""
                SELECT event_id, type, body ->> 'transactionId' AS transaction_id, created_at
                FROM wallet.notifications WHERE user_id = ?
                ORDER BY created_at DESC, id DESC LIMIT 30
                """, (row, index) -> new Notification(row.getObject("event_id", UUID.class),
                row.getString("type"), row.getString("transaction_id"), row.getTimestamp("created_at").toInstant()), user);
    }

    record Notification(UUID id, String type, String transactionId, Instant createdAt) {}
}
