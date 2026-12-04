package com.mfs.wallet.identity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

public final class IdentityIntegration {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final String PIN = "761204";

    public static void main(String[] args) throws Exception {
        require(args.length == 1 && "--disposable-database".equals(args[0]), "Use a disposable database");
        var tests = new IdentityIntegration();
        tests.awaitHealth();
        tests.checkRegistrationAndLogin();
        tests.checkOtpBoundaries();
        tests.checkRefreshRace();
        tests.checkAccessExpiry();
        tests.checkRateLimits();
        tests.checkWalletRoutes();
        System.out.println("Identity HTTP and PostgreSQL checks passed.");
    }

    private final JdbcTemplate owner = new JdbcTemplate(new DriverManagerDataSource(
            System.getenv("WALLET_DB_URL"), "wallet_migrator", System.getenv("WALLET_MIGRATION_PASSWORD")));
    private final String base = System.getenv("WALLET_TEST_HTTP");

    private void awaitHealth() throws Exception {
        for (int attempt = 0; attempt < 30; attempt++) {
            try {
                var request = HttpRequest.newBuilder(URI.create(base + "/actuator/health"))
                        .timeout(java.time.Duration.ofSeconds(2)).build();
                if (CLIENT.send(request, HttpResponse.BodyHandlers.ofString()).statusCode() == 200) {
                    return;
                }
            } catch (java.io.IOException notReady) {
                // Wait for Spring Boot and Flyway to finish starting.
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("Application did not become healthy");
    }

    private void checkRegistrationAndLogin() throws Exception {
        String phone = phone();
        var registration = call("register", Map.of("phone", phone, "name", "Test User", "pin", PIN), null);
        require(registration.statusCode() == 201, "Registration failed");
        JsonNode challenge = JSON.readTree(registration.body());
        String code = challenge.get("mockOtp").asText();
        String id = challenge.get("challengeId").asText();
        long user = owner.queryForObject("SELECT id FROM wallet.users WHERE phone = ?", Long.class, canonical(phone));
        require(owner.queryForObject("SELECT pin_hash FROM wallet.users WHERE id = ?", String.class, user)
                .startsWith("$argon2id"), "PIN is not Argon2id");
        require(owner.queryForObject("SELECT octet_length(code_hash) FROM wallet.otp_codes WHERE id = ?",
                Integer.class, UUID.fromString(id)) == 32, "OTP is not hashed");
        require(call("register", Map.of("phone", phone, "name", "Test User", "pin", PIN), null).statusCode() == 409,
                "Duplicate registration accepted");
        String wrongCode = code.equals("000000") ? "000001" : "000000";
        require(call("otp/verify", Map.of("challengeId", id, "otp", wrongCode), null).statusCode() == 400, "Wrong OTP");
        require(call("otp/verify", Map.of("challengeId", id, "otp", code), null).statusCode() == 204, "Correct OTP");
        require(call("otp/verify", Map.of("challengeId", id, "otp", code), null).statusCode() == 400, "OTP replay");
        require(owner.queryForObject("SELECT count(*) FROM wallet.accounts WHERE user_id = ?", Long.class, user) == 1,
                "Activation must create one wallet");
        for (int i = 0; i < 5; i++) {
            requireCode(call("login", Map.of("phone", phone, "pin", "111111"), null), 401, "INVALID_CREDENTIALS");
        }
        requireCode(call("login", Map.of("phone", phone, "pin", PIN), null), 429, "PIN_LOCKED");
        owner.update("UPDATE wallet.users SET locked_until = now() - interval '1 second' WHERE id = ?", user);
        var login = call("login", Map.of("phone", phone, "pin", PIN), null);
        String cookie = cookie(login);
        require(owner.queryForObject("SELECT failed_attempts FROM wallet.users WHERE id = ?", Integer.class, user) == 0,
                "Login must reset counter");
        var rotated = call("refresh", null, cookie);
        String replacement = cookie(rotated);
        require(!replacement.equals(cookie), "Refresh must rotate");
        requireCode(call("refresh", null, cookie), 401, "REFRESH_REUSED");
        requireCode(call("refresh", null, replacement), 401, "REFRESH_INVALID");
        var fresh = call("login", Map.of("phone", phone, "pin", PIN), null);
        String another = cookie(fresh);
        String access = JSON.readTree(fresh.body()).path("accessToken").asText();
        var logout = call("logout", null, another);
        require(logout.statusCode() == 204 && logout.headers().firstValue("Set-Cookie").orElse("").contains("Max-Age=0"),
                "Logout must clear the cookie");
        requireCode(call("refresh", null, another), 401, "REFRESH_INVALID");
        requireCode(wallet("POST", "/dev/faucet", access, UUID.randomUUID(), "{\"amountMinorUnits\":100}"),
                401, "ACCESS_INVALID");
        require(owner.queryForObject("""
                SELECT count(*) FROM wallet.audit_log
                WHERE actor_id = ? AND action IN ('REGISTRATION_VERIFIED','PIN_LOCKED','REFRESH_REUSE','LOGOUT')
                """, Long.class, user) == 4, "Identity audit coverage");
    }

    private void checkRefreshRace() throws Exception {
        String phone = phone();
        JsonNode challenge = JSON.readTree(call("register", Map.of("phone", phone, "name", "Race", "pin", PIN), null).body());
        require(call("otp/verify", Map.of("challengeId", challenge.get("challengeId").asText(),
                "otp", challenge.get("mockOtp").asText()), null).statusCode() == 204, "Race fixture activation");
        String root = cookie(call("login", Map.of("phone", phone, "pin", PIN), null));
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> call("refresh", null, root));
            var second = workers.submit(() -> call("refresh", null, root));
            var a = first.get();
            var b = second.get();
            require(a.statusCode() != b.statusCode(), "Expected one refresh rotation");
            var success = a.statusCode() == 200 ? a : b;
            requireCode(a.statusCode() == 200 ? b : a, 401, "REFRESH_REUSED");
            requireCode(call("refresh", null, cookie(success)), 401, "REFRESH_INVALID");
        }
    }

    private void checkOtpBoundaries() throws Exception {
        String number = phone();
        var form = Map.of("phone", number, "name", "OTP Test", "pin", PIN);
        JsonNode challenge;
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> call("register", form, null));
            var second = workers.submit(() -> call("register", form, null));
            var a = first.get();
            var b = second.get();
            require(a.statusCode() != b.statusCode(), "Duplicate registration race must have one winner");
            var success = a.statusCode() == 201 ? a : b;
            requireCode(a.statusCode() == 201 ? b : a, 409, "PHONE_ALREADY_REGISTERED");
            challenge = JSON.readTree(success.body());
        }
        String challengeId = challenge.path("challengeId").asText();
        String otp = challenge.path("mockOtp").asText();
        String wrong = otp.equals("000000") ? "000001" : "000000";
        for (int i = 0; i < 3; i++) {
            requireCode(call("otp/verify", Map.of("challengeId", challengeId, "otp", wrong), null),
                    400, "OTP_INVALID_OR_EXPIRED");
        }
        requireCode(call("otp/verify", Map.of("challengeId", challengeId, "otp", otp), null),
                400, "OTP_INVALID_OR_EXPIRED");
        challenge = JSON.readTree(call("register", form, null).body());
        UUID expired = UUID.fromString(challenge.path("challengeId").asText());
        owner.update("UPDATE wallet.otp_codes SET expires_at = now() - interval '1 second' WHERE id = ?", expired);
        requireCode(call("otp/verify", Map.of("challengeId", expired.toString(),
                "otp", challenge.path("mockOtp").asText()), null), 400, "OTP_INVALID_OR_EXPIRED");
        challenge = JSON.readTree(call("register", form, null).body());
        var verification = Map.of("challengeId", challenge.path("challengeId").asText(),
                "otp", challenge.path("mockOtp").asText());
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> call("otp/verify", verification, null));
            var second = workers.submit(() -> call("otp/verify", verification, null));
            require(java.util.Set.of(first.get().statusCode(), second.get().statusCode())
                    .equals(java.util.Set.of(204, 400)), "OTP race must activate once");
        }
    }

    private void checkRateLimits() {
        var limiter = new IdentityRateLimit(owner, Clock.systemUTC(), 240, 60);
        var secondInstance = new IdentityRateLimit(owner, Clock.systemUTC(), 240, 60);
        String run = UUID.randomUUID().toString();
        for (int i = 0; i < 10; i++) {
            limiter.check("login", run + "-peer-" + i, run + "-same-phone");
        }
        expectRateLimit(() -> secondInstance.check("login", run + "-another-peer", run + "-same-phone"));
        for (int i = 0; i < 30; i++) {
            limiter.check("otp", run + "-same-peer", run + "-challenge-" + i);
        }
        expectRateLimit(() -> secondInstance.check("otp", run + "-same-peer", run + "-fresh-challenge"));
    }

    private static void expectRateLimit(Runnable operation) {
        try {
            operation.run();
            throw new AssertionError("Expected rate limit");
        } catch (IdentityService.Rejected rejected) {
            require(rejected.status() == 429 && "RATE_LIMITED".equals(rejected.getMessage()), "Wrong limit outcome");
        }
    }

    private void checkAccessExpiry() {
        String key = Base64.getEncoder().encodeToString(new byte[32]);
        Clock issue = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        var sender = new IdentityTokens(JSON, issue, key);
        String bearer = "Bearer " + sender.access(17, UUID.randomUUID());
        require(sender.subject(bearer) == 17, "Valid JWT subject");
        var verifier = new IdentityTokens(JSON, Clock.offset(issue, java.time.Duration.ofMinutes(15)), key);
        try {
            verifier.subject(bearer);
            throw new AssertionError("Expired JWT accepted");
        } catch (IdentityService.Rejected rejected) {
            require(rejected.status() == 401, "Expected access rejection");
        }
    }

    private void checkWalletRoutes() throws Exception {
        String fromPhone = phone();
        String toPhone = phone();
        String sender = provision(fromPhone);
        String recipient = provision(toPhone);
        String other = provision(phone());
        requireCode(wallet("GET", "/me", null, null, null), 401, "ACCESS_REQUIRED");
        UUID fundingKey = UUID.randomUUID();
        var funding = wallet("POST", "/dev/faucet", sender, fundingKey, "{\"amountMinorUnits\":50000}");
        require(funding.statusCode() == 201, "Demo funding failed");
        require(funding.body().equals(wallet("POST", "/dev/faucet", sender, fundingKey,
                "{\"amountMinorUnits\":50000}").body()), "Funding replay differs");
        requireCode(wallet("POST", "/transfers", sender, UUID.randomUUID(),
                "{\"recipientPhone\":\"" + toPhone + "\",\"amountMinorUnits\":1.25}"), 400, "INVALID_AMOUNT");
        requireCode(wallet("POST", "/transfers", sender, UUID.randomUUID(),
                "{\"recipientPhone\":\"" + toPhone + "\",\"amountMinorUnits\":9223372036854775808}"),
                400, "INVALID_AMOUNT");
        String request = "{\"recipientPhone\":\"" + toPhone + "\",\"amountMinorUnits\":100}";
        UUID firstOperation = UUID.randomUUID();
        require(wallet("GET", "/operations/" + firstOperation, sender, null, null).statusCode() == 204,
                "Uncommitted operation unexpectedly has a receipt");
        requireCode(wallet("POST", "/transfers", sender, UUID.randomUUID(),
                "{\"recipientPhone\":\"" + toPhone + "\",\"amountMinorUnits\":1000000,\"pin\":\"000000\"}"),
                401, "INVALID_CONFIRMATION_PIN");
        String first = null;
        for (int i = 0; i < 22; i++) {
            var transfer = wallet("POST", "/transfers", sender, i == 0 ? firstOperation : UUID.randomUUID(), request);
            require(transfer.statusCode() == 201, "Transfer failed, status " + transfer.statusCode());
            if (i == 0) {
                first = JSON.readTree(transfer.body()).path("transactionId").asText();
            }
        }
        var result = wallet("GET", "/operations/" + firstOperation, sender, null, null);
        require(result.statusCode() == 200 && first.equals(JSON.readTree(result.body()).path("transactionId").asText()),
                "Recorded operation receipt differs");
        require(wallet("GET", "/operations/" + firstOperation, other, null, null).statusCode() == 204,
                "Operation receipt is visible to another account");
        require(wallet("GET", "/transactions/" + first, recipient, null, null).statusCode() == 200,
                "Recipient cannot read their transfer");
        requireCode(wallet("GET", "/transactions/" + first, other, null, null), 403, "TRANSACTION_FORBIDDEN");
        requireCode(wallet("GET", "/transactions/" + UUID.randomUUID(), sender, null, null),
                404, "TRANSACTION_NOT_FOUND");
        requireCode(wallet("GET", "/transactions?cursor=invalid", sender, null, null), 400, "INVALID_CURSOR");
        long senderAccount = owner.queryForObject("""
                SELECT a.id FROM wallet.accounts a JOIN wallet.users u ON u.id = a.user_id WHERE u.phone = ?
                """, Long.class, canonical(fromPhone));
        owner.update("UPDATE wallet.transactions SET created_at = now() - interval '1 minute' WHERE from_account_id = ?",
                senderAccount);
        JsonNode page = JSON.readTree(wallet("GET", "/transactions?type=TRANSFER", sender, null, null).body());
        require(page.path("items").size() == 20 && page.path("nextCursor").isTextual(), "Expected first page");
        require(wallet("POST", "/transfers", sender, UUID.randomUUID(), request).statusCode() == 201,
                "New transfer fixture");
        JsonNode next = JSON.readTree(wallet("GET", "/transactions?type=TRANSFER&cursor="
                + page.path("nextCursor").asText(), sender, null, null).body());
        require(next.path("items").size() == 2 && next.path("nextCursor").isNull(), "Expected stable second page");
        var ids = new java.util.HashSet<String>();
        page.path("items").forEach(item -> ids.add(item.path("transactionId").asText()));
        next.path("items").forEach(item -> ids.add(item.path("transactionId").asText()));
        require(ids.size() == 22, "History contains duplicate records");
        JsonNode profile = JSON.readTree(wallet("GET", "/me", sender, null, null).body());
        require(profile.path("balanceMinorUnits").asLong() == 47700 && profile.path("dailyUsedMinorUnits").asLong() == 2300,
                "Profile balance and allowance differ from committed transfers");
        checkNotifications(first, recipient, other);
        var quoteResult = wallet("POST", "/loans/quote", sender, null, "{\"amountMinorUnits\":100000,\"months\":3}");
        require(quoteResult.statusCode() == 200, "Loan quote failed");
        var quote = JSON.readTree(quoteResult.body());
        require(quote.path("regularPaymentMinorUnits").asLong() == 34675
                && quote.path("interestMinorUnits").asLong() == 4027
                && quote.path("instalments").get(2).path("paymentMinorUnits").asLong() == 34677,
                "Loan quote differs from the reference amortization");
        var clamped = com.mfs.wallet.lending.LoanSchedule.calculate(100001, 0, 3,
                java.time.LocalDate.parse("2028-01-31"));
        require(clamped.instalments().get(0).dueDate().toString().equals("2028-02-29")
                && clamped.instalments().get(1).dueDate().toString().equals("2028-03-31")
                && clamped.totalMinorUnits() == 100001, "Zero-rate leap-year schedule differs");
        checkLoan(sender, other);
        var spec = HttpRequest.newBuilder(URI.create(base + "/api/openapi")).build();
        var routes = JSON.readTree(CLIENT.send(spec, HttpResponse.BodyHandlers.ofString()).body()).path("paths");
        require(routes.has("/api/v1/transfers") && routes.has("/api/v1/auth/login")
                && routes.has("/api/v1/notifications"), "Generated OpenAPI is missing shipped routes");
    }

    private void checkLoan(String borrower, String other) throws Exception {
        var eligibility = JSON.readTree(wallet("GET", "/loans/eligibility", borrower, null, null).body());
        require(eligibility.path("eligible").asBoolean(), "Demo wallet should qualify");
        UUID key = UUID.randomUUID();
        String application = "{\"amountMinorUnits\":100000,\"months\":3,\"pin\":\"" + PIN + "\"}";
        var response = wallet("POST", "/loans", borrower, key, application);
        require(response.statusCode() == 201, "Loan disbursement failed, status " + response.statusCode());
        require(response.body().equals(wallet("POST", "/loans", borrower, key, application).body()),
                "Loan replay differs");
        String id = JSON.readTree(response.body()).path("loanId").asText();
        requireCode(wallet("GET", "/loans/" + id, other, null, null), 403, "LOAN_FORBIDDEN");
        requireCode(wallet("POST", "/loans", borrower, UUID.randomUUID(), application), 422, "LOAN_NOT_ELIGIBLE");
        owner.update("""
                UPDATE wallet.loan_installments SET due_date = (now() AT TIME ZONE INTERVAL '+06:00')::date - 1
                WHERE loan_id = ? AND sequence = 1
                """, UUID.fromString(id));
        var before = JSON.readTree(wallet("GET", "/loans/" + id, borrower, null, null).body());
        require(before.path("instalments").get(0).path("overdue").asBoolean(), "Unpaid past due loan should be overdue");
        require(wallet("POST", "/loans/" + id + "/payments", borrower, UUID.randomUUID(),
                "{\"amountMinorUnits\":1000,\"pin\":\"" + PIN + "\"}").statusCode() == 201,
                "Interest-only payment failed");
        var partial = JSON.readTree(wallet("GET", "/loans/" + id, borrower, null, null).body());
        require(partial.path("outstandingMinorUnits").asLong() == 100000
                && partial.path("instalments").get(0).path("interestMinorUnits").asLong() == 1000
                && partial.path("payoffMinorUnits").asLong() == 102347, "Interest-first calculation differs");
        requireCode(wallet("POST", "/loans/" + id + "/payments", borrower, UUID.randomUUID(),
                "{\"mode\":\"PAYOFF\",\"maximumMinorUnits\":102346,\"pin\":\"" + PIN + "\"}"),
                422, "PAYOFF_RECONFIRMATION_REQUIRED");
        require(wallet("POST", "/loans/" + id + "/payments", borrower, UUID.randomUUID(),
                "{\"mode\":\"PAYOFF\",\"maximumMinorUnits\":102347,\"pin\":\"" + PIN + "\"}").statusCode() == 201,
                "Loan payoff failed");
        var closed = JSON.readTree(wallet("GET", "/loans/" + id, borrower, null, null).body());
        require("CLOSED".equals(closed.path("status").asText())
                && closed.path("payoffMinorUnits").asLong() == 0, "Loan did not close at zero");
        require(owner.queryForObject("SELECT count(*) FROM wallet.ledger_mismatches", Long.class) == 0,
                "Loan ledger did not reconcile");
    }

    private void checkNotifications(String transactionId, String recipient, String other) throws Exception {
        Long count = 0L;
        for (int attempt = 0; attempt < 30 && count == 0; attempt++) {
            Thread.sleep(200);
            count = owner.queryForObject("SELECT count(*) FROM wallet.notifications WHERE event_id = ?",
                    Long.class, UUID.fromString(transactionId));
        }
        require(count == 1, "Expected one durable notification");
        JsonNode incoming = JSON.readTree(wallet("GET", "/notifications", recipient, null, null).body());
        require(incoming.isArray() && incoming.size() > 0, "Recipient has no feed entries");
        require(JSON.readTree(wallet("GET", "/notifications", other, null, null).body()).isEmpty(),
                "Notification feed leaked another wallet's updates");
    }

    private String provision(String phone) throws Exception {
        JsonNode challenge = JSON.readTree(call("register", Map.of("phone", phone, "name", "Wallet Test", "pin", PIN),
                null).body());
        require(call("otp/verify", Map.of("challengeId", challenge.get("challengeId").asText(),
                "otp", challenge.get("mockOtp").asText()), null).statusCode() == 204, "Wallet activation failed");
        var session = call("login", Map.of("phone", phone, "pin", PIN), null);
        require(session.statusCode() == 200, "Wallet sign-in failed");
        return JSON.readTree(session.body()).get("accessToken").asText();
    }

    private HttpResponse<String> wallet(String method, String route, String access, UUID key, String json)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + "/api/v1" + route))
                .timeout(java.time.Duration.ofSeconds(10)).header("Content-Type", "application/json");
        if (access != null) {
            request.header("Authorization", "Bearer " + access);
        }
        if (key != null) {
            request.header("Idempotency-Key", key.toString());
        }
        return CLIENT.send(request.method(method, json == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> call(String route, Map<String, String> body, String cookie) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + "/api/v1/auth/" + route))
                .timeout(java.time.Duration.ofSeconds(10));
        if (cookie != null) {
            request.header("Cookie", cookie);
        }
        var publisher = body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
        return CLIENT.send(request.header("Content-Type", "application/json").POST(publisher).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String cookie(HttpResponse<String> response) {
        require(response.statusCode() == 200, "Expected session, status " + response.statusCode());
        String header = response.headers().firstValue("Set-Cookie").orElseThrow();
        require(header.startsWith("__Host-wallet-refresh=") && header.contains("HttpOnly")
                && header.contains("Secure") && header.contains("SameSite=Strict"), "Required cookie protections");
        require("no-store".equals(response.headers().firstValue("Cache-Control").orElse("")), "Sensitive cache control");
        require(!response.body().contains("refresh"), "Refresh token must be cookie-only");
        return header.substring(0, header.indexOf(';'));
    }

    private static void requireCode(HttpResponse<String> response, int status, String code) throws Exception {
        require(response.statusCode() == status && code.equals(JSON.readTree(response.body()).path("code").asText()),
                "Expected " + code + ", status " + response.statusCode());
    }

    private static String phone() {
        return "017" + String.format(java.util.Locale.ROOT, "%08d",
                java.util.concurrent.ThreadLocalRandom.current().nextInt(100_000_000));
    }

    private static String canonical(String phone) {
        return "+880" + phone.substring(1);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
