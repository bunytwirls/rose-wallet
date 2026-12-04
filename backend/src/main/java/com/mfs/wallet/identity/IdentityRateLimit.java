package com.mfs.wallet.identity;

import java.time.Clock;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class IdentityRateLimit {
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final int transferIpLimit;
    private final int transferUserLimit;

    IdentityRateLimit(JdbcTemplate jdbc, Clock clock,
            @Value("${wallet.transfer.requests-per-ip:240}") int transferIpLimit,
            @Value("${wallet.transfer.requests-per-user:60}") int transferUserLimit) {
        if (transferIpLimit <= 0 || transferUserLimit <= 0) {
            throw new IllegalArgumentException("Transfer rate limits must be positive");
        }
        this.jdbc = jdbc;
        this.clock = clock;
        this.transferIpLimit = transferIpLimit;
        this.transferUserLimit = transferUserLimit;
    }

    void check(String operation, String peer, String subject) {
        check(operation, peer, subject, 30, 10);
    }

    public void checkWallet(boolean faucet, String peer, long actor) {
        check(faucet ? "faucet" : "transfer", peer, Long.toString(actor),
                faucet ? 240 : transferIpLimit, faucet ? 10 : transferUserLimit);
    }

    public void checkRecipient(String peer, long actor) {
        check("recipient", peer, Long.toString(actor), transferIpLimit, transferUserLimit);
    }

    private void check(String operation, String peer, String subject, int ipLimit, int subjectLimit) {
        long current = minute();
        increment(current, operation + ":ip:" + peer, ipLimit);
        increment(current, operation + ":subject:" + subject, subjectLimit);
    }

    private void increment(long minute, String key, int limit) {
        String bucket = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
        int updated = jdbc.update("""
                INSERT INTO wallet.rate_limits (minute, bucket, attempts) VALUES (?, ?, 1)
                ON CONFLICT (minute, bucket)
                DO UPDATE SET attempts = wallet.rate_limits.attempts + 1
                WHERE wallet.rate_limits.attempts < ?
                """, minute, bucket, limit);
        if (updated == 0) {
            throw new IdentityService.Rejected(429, "RATE_LIMITED");
        }
    }

    @Scheduled(fixedDelay = 60_000)
    void removeExpiredBuckets() {
        jdbc.update("DELETE FROM wallet.rate_limits WHERE minute < ?", minute() - 2);
    }

    private long minute() {
        return Math.floorDiv(clock.instant().getEpochSecond(), 60);
    }
}
