package com.mfs.wallet.identity;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class IdentityService {
    private static final String WALLET_ID_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final SecureRandom WALLET_ID_RANDOM = new SecureRandom();
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final IdentityTokens tokens;
    private final IdentityRateLimit limits;
    private final Argon2PasswordEncoder encoder = Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    private final String dummyHash = encoder.encode("unused-entry");

    public IdentityService(JdbcTemplate jdbc, PlatformTransactionManager manager, Clock clock,
            IdentityTokens tokens, IdentityRateLimit limits) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.clock = clock;
        this.tokens = tokens;
        this.limits = limits;
    }

    Registration register(String rawPhone, String name, String pin, String peer) {
        boolean generated = rawPhone == null;
        String phone = generated ? newWalletId() : phone(rawPhone);
        validatePin(pin);
        if (name == null || name.isBlank() || name.length() > 100) {
            throw new Rejected(400, "INVALID_NAME");
        }
        limits.check("registration", peer, phone);
        String hash = encoder.encode(pin);
        UUID challenge = UUID.randomUUID();
        String otp = tokens.newOtp();
        for (int attempt = 0; attempt < 5; attempt++) {
            if (createChallenge(phone, name.strip(), hash, challenge, otp, generated)) {
                return new Registration(challenge, otp, phone);
            }
            phone = newWalletId();
        }
        throw new Rejected(503, "ENROLLMENT_UNAVAILABLE");
    }

    private boolean createChallenge(String phone, String name, String hash, UUID challenge, String otp, boolean generated) {
        return inTransaction(() -> {
            int inserted = jdbc.update("""
                    INSERT INTO wallet.users (phone, name, pin_hash) VALUES (?, ?, ?)
                    ON CONFLICT (phone) DO NOTHING
                    """, phone, name, hash);
            if (generated && inserted == 0) {
                return false;
            }
            User user = lockUser(phone);
            Instant now = clock.instant();
            if (inserted == 0) {
                if (!"PENDING".equals(user.status()) || Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM wallet.otp_codes
                        WHERE user_id = ? AND consumed_at IS NULL AND attempts < 3 AND expires_at > ?)
                        """, Boolean.class, user.id(), timestamp(now)))) {
                    throw new Rejected(409, "PHONE_ALREADY_REGISTERED");
                }
                jdbc.update("UPDATE wallet.users SET name = ?, pin_hash = ? WHERE id = ?",
                        name, hash, user.id());
                jdbc.update("UPDATE wallet.otp_codes SET consumed_at = ? WHERE user_id = ? AND consumed_at IS NULL",
                        timestamp(now), user.id());
            }
            jdbc.update("""
                    INSERT INTO wallet.otp_codes (id, user_id, code_hash, expires_at) VALUES (?, ?, ?, ?)
                    """, challenge, user.id(), tokens.otpHash(challenge, otp), timestamp(now.plusSeconds(300)));
            audit(user.id(), "REGISTRATION_STARTED");
            return true;
        });
    }

    void verify(UUID challenge, String otp, String peer) {
        if (challenge == null || otp == null || !otp.matches("[0-9]{6}")) {
            throw new Rejected(400, "INVALID_OTP");
        }
        limits.check("otp", peer, challenge.toString());
        int result = inTransaction(() -> {
            Long user = jdbc.query("SELECT user_id FROM wallet.otp_codes WHERE id = ?",
                    rows -> rows.next() ? rows.getLong(1) : null, challenge);
            if (user == null) {
                return 400;
            }
            User locked = jdbc.queryForObject("""
                    SELECT id, pin_hash, status, failed_attempts, locked_until FROM wallet.users
                    WHERE id = ? FOR NO KEY UPDATE
                    """, IdentityService::readUser, user);
            Instant now = clock.instant();
            boolean verified = jdbc.query("""
                    SELECT code_hash, expires_at, attempts, consumed_at FROM wallet.otp_codes WHERE id = ?
                    """, rows -> {
                        if (!rows.next() || locked == null || !"PENDING".equals(locked.status())
                                || rows.getTimestamp("consumed_at") != null
                                || !rows.getTimestamp("expires_at").toInstant().isAfter(now)
                                || rows.getInt("attempts") >= 3) {
                            return false;
                        }
                        if (!MessageDigest.isEqual(rows.getBytes("code_hash"), tokens.otpHash(challenge, otp))) {
                            jdbc.update("UPDATE wallet.otp_codes SET attempts = attempts + 1 WHERE id = ?", challenge);
                            audit(user, "OTP_FAILED");
                            return false;
                        }
                        return true;
                    }, challenge);
            if (!verified) {
                return 400;
            }
            jdbc.update("UPDATE wallet.otp_codes SET consumed_at = ? WHERE id = ?", timestamp(now), challenge);
            jdbc.update("UPDATE wallet.users SET status = 'ACTIVE' WHERE id = ?", user);
            jdbc.update("INSERT INTO wallet.accounts (user_id, type) VALUES (?, 'USER')", user);
            audit(user, "REGISTRATION_VERIFIED");
            return 204;
        });
        if (result != 204) {
            throw new Rejected(result, "OTP_INVALID_OR_EXPIRED");
        }
    }

    Session login(String rawPhone, String pin, String peer) {
        String phone = phone(rawPhone);
        validatePin(pin);
        limits.check("login", peer, phone);
        Result result = inTransaction(() -> {
            User user = lockUser(phone);
            Instant now = clock.instant();
            if (user == null || !"ACTIVE".equals(user.status())) {
                encoder.matches(pin, dummyHash);
                return Result.failed(401, "INVALID_CREDENTIALS");
            }
            if (user.lockedUntil() != null && user.lockedUntil().isAfter(now)) {
                audit(user.id(), "PIN_LOCKED");
                return Result.failed(429, "PIN_LOCKED");
            }
            if (!encoder.matches(pin, user.pinHash())) {
                recordPinFailure(user, now);
                return Result.failed(401, "INVALID_CREDENTIALS");
            }
            jdbc.update("UPDATE wallet.users SET failed_attempts = 0, locked_until = NULL WHERE id = ?", user.id());
            UUID root = UUID.randomUUID();
            Instant expiry = now.plusSeconds(IdentityTokens.REFRESH_SECONDS);
            Session session = issue(user.id(), root, root, expiry);
            audit(user.id(), "LOGIN_SUCCEEDED");
            return Result.ok(session);
        });
        return result.unwrap();
    }

    Session refresh(String raw, String peer) {
        limits.check("refresh", peer, peer);
        Result result = inTransaction(() -> {
            Refresh supplied = lockFamily(raw);
            Instant now = clock.instant();
            if (supplied == null || supplied.revoked() || !supplied.expiry().isAfter(now)) {
                return Result.failed(401, "REFRESH_INVALID");
            }
            if (supplied.replaced()) {
                revoke(supplied.family(), now);
                audit(supplied.user(), "REFRESH_REUSE");
                return Result.failed(401, "REFRESH_REUSED");
            }
            UUID replacement = UUID.randomUUID();
            Session session = issue(supplied.user(), supplied.family(), replacement, supplied.expiry());
            jdbc.update("UPDATE wallet.refresh_tokens SET replaced_by = ? WHERE id = ?", replacement, supplied.id());
            audit(supplied.user(), "REFRESH_ROTATED");
            return Result.ok(session);
        });
        return result.unwrap();
    }

    void logout(String raw) {
        tx.executeWithoutResult(status -> {
            Refresh supplied = lockFamily(raw);
            if (supplied != null && !supplied.revoked()) {
                revoke(supplied.family(), clock.instant());
                audit(supplied.user(), "LOGOUT");
            }
        });
    }

    public long spendingSubject(String authorization) {
        var access = tokens.verified(authorization);
        Boolean active = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM wallet.refresh_tokens root
                    WHERE root.id = ? AND root.family_id = root.id AND root.user_id = ?
                      AND root.revoked_at IS NULL AND root.expires_at > ?
                )
                """, Boolean.class, access.family(), access.user(), timestamp(clock.instant()));
        if (!Boolean.TRUE.equals(active)) {
            throw new Rejected(401, "ACCESS_INVALID");
        }
        return access.user();
    }

    public long recipientId(String rawPhone) {
        Long id = jdbc.query("SELECT id FROM wallet.users WHERE phone = ? AND status = 'ACTIVE'",
                rows -> rows.next() ? rows.getLong(1) : null, phone(rawPhone));
        if (id == null) {
            throw new Rejected(404, "WALLET_UNAVAILABLE");
        }
        return id;
    }

    public Profile profile(long userId) {
        Profile profile = jdbc.query("SELECT name, phone FROM wallet.users WHERE id = ? AND status = 'ACTIVE'",
                rows -> rows.next() ? new Profile(rows.getString("name"), rows.getString("phone")) : null, userId);
        if (profile == null) {
            throw new Rejected(404, "WALLET_UNAVAILABLE");
        }
        return profile;
    }

    public String recipientLabel(String rawPhone) {
        String name = profile(recipientId(rawPhone)).name();
        return name.isBlank() ? "Verified wallet"
                : new String(Character.toChars(name.codePointAt(0))) + "…";
    }

    public void confirmPin(long userId, String pin, String peer) {
        validatePin(pin);
        limits.check("confirmation", peer, Long.toString(userId));
        int status = inTransaction(() -> {
            var user = jdbc.queryForObject("""
                    SELECT id, pin_hash, status, failed_attempts, locked_until
                    FROM wallet.users WHERE id = ? FOR NO KEY UPDATE
                    """, IdentityService::readUser, userId);
            Instant now = clock.instant();
            if (user == null || !"ACTIVE".equals(user.status())) {
                return 401;
            }
            if (user.lockedUntil() != null && user.lockedUntil().isAfter(now)) {
                return 429;
            }
            if (!encoder.matches(pin, user.pinHash())) {
                recordPinFailure(user, now);
                return 401;
            }
            jdbc.update("UPDATE wallet.users SET failed_attempts = 0, locked_until = NULL WHERE id = ?", userId);
            return 204;
        });
        if (status != 204) {
            throw new Rejected(status, status == 429 ? "PIN_LOCKED" : "INVALID_CONFIRMATION_PIN");
        }
    }

    private void recordPinFailure(User user, Instant now) {
        int failures = Math.min(user.failures(), 20) + 1;
        Instant until = failures >= 5 ? now.plusSeconds(30L << Math.min(failures - 5, 5)) : null;
        jdbc.update("UPDATE wallet.users SET failed_attempts = ?, locked_until = ? WHERE id = ?",
                failures, until == null ? null : timestamp(until), user.id());
        audit(user.id(), "PIN_FAILED");
    }

    private Refresh lockFamily(String raw) {
        if (raw == null || !raw.matches("[A-Za-z0-9_-]{43}")) {
            return null;
        }
        UUID family = jdbc.query("SELECT family_id FROM wallet.refresh_tokens WHERE token_hash = ?",
                rows -> rows.next() ? rows.getObject(1, UUID.class) : null, tokens.refreshHash(raw));
        if (family == null) {
            return null;
        }
        jdbc.queryForObject("SELECT id FROM wallet.refresh_tokens WHERE id = ? FOR NO KEY UPDATE",
                UUID.class, family);
        return jdbc.query("""
                SELECT token.id, token.user_id, token.replaced_by, root.expires_at, root.revoked_at
                FROM wallet.refresh_tokens token JOIN wallet.refresh_tokens root ON root.id = token.family_id
                WHERE token.token_hash = ?
                """, rows -> rows.next() ? new Refresh(rows.getObject("id", UUID.class), rows.getLong("user_id"),
                        family, rows.getTimestamp("expires_at").toInstant(), rows.getTimestamp("revoked_at") != null,
                        rows.getObject("replaced_by") != null) : null, tokens.refreshHash(raw));
    }

    private void revoke(UUID family, Instant now) {
        jdbc.update("UPDATE wallet.refresh_tokens SET revoked_at = ? WHERE id = ?", timestamp(now), family);
    }

    private Session issue(long user, UUID family, UUID id, Instant expiry) {
        String raw = tokens.newRefreshToken();
        jdbc.update("""
                INSERT INTO wallet.refresh_tokens (id, user_id, family_id, token_hash, expires_at)
                VALUES (?, ?, ?, ?, ?)
                """, id, user, family, tokens.refreshHash(raw), timestamp(expiry));
        return new Session(tokens.access(user, family), raw, Math.max(0, expiry.getEpochSecond() - clock.instant().getEpochSecond()));
    }

    private User lockUser(String phone) {
        return jdbc.query("""
                SELECT id, pin_hash, status, failed_attempts, locked_until
                FROM wallet.users WHERE phone = ? FOR NO KEY UPDATE
                """, rows -> rows.next() ? readUser(rows, 0) : null, phone);
    }

    private static User readUser(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        Timestamp until = row.getTimestamp("locked_until");
        return new User(row.getLong("id"), row.getString("pin_hash"), row.getString("status"),
                row.getInt("failed_attempts"), until == null ? null : until.toInstant());
    }

    private void audit(long actor, String action) {
        jdbc.update("INSERT INTO wallet.audit_log (actor_id, action, metadata) VALUES (?, ?, '{}'::jsonb)", actor, action);
    }

    private <T> T inTransaction(Supplier<T> operation) {
        return Objects.requireNonNull(tx.execute(status -> operation.get()));
    }

    private static Timestamp timestamp(Instant value) {
        return Timestamp.from(value);
    }

    private static String phone(String raw) {
        if (raw != null && raw.matches("(?i)RW-[2-9A-HJ-NP-Z]{8}")) {
            return raw.toUpperCase(Locale.ROOT);
        }
        if (raw != null && raw.matches("(?i)DEMO-[0-9a-f]{32}")) {
            return "DEMO-" + raw.substring(5).toLowerCase(Locale.ROOT);
        }
        if (raw == null || !raw.matches("(?:\\+880|0)1[3-9][0-9]{8}")) {
            throw new Rejected(400, "INVALID_PHONE");
        }
        return raw.startsWith("+") ? raw : "+880" + raw.substring(1);
    }

    private static String newWalletId() {
        StringBuilder id = new StringBuilder("RW-");
        for (int i = 0; i < 8; i++) {
            id.append(WALLET_ID_ALPHABET.charAt(WALLET_ID_RANDOM.nextInt(WALLET_ID_ALPHABET.length())));
        }
        return id.toString();
    }

    private static void validatePin(String pin) {
        if (pin == null || !pin.matches("[0-9]{5,6}")) {
            throw new Rejected(400, "INVALID_PIN");
        }
    }

    public static final class Rejected extends RuntimeException {
        private final int status;

        public Rejected(int status, String code) {
            super(code);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    record Registration(UUID challengeId, String mockOtp, String walletId) {}
    public record Profile(String name, String phone) {}
    record Session(String access, String refresh, long maxAge) {}
    private record User(long id, String pinHash, String status, int failures, Instant lockedUntil) {}
    private record Refresh(UUID id, long user, UUID family, Instant expiry, boolean revoked, boolean replaced) {}
    private record Result(Session session, int status, String code) {
        static Result ok(Session session) {
            return new Result(session, 200, null);
        }

        static Result failed(int status, String code) {
            return new Result(null, status, code);
        }

        Session unwrap() {
            if (session == null) {
                throw new Rejected(status, code);
            }
            return session;
        }
    }
}
