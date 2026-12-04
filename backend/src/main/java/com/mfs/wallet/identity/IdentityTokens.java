package com.mfs.wallet.identity;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class IdentityTokens {
    static final int ACCESS_SECONDS = 900;
    static final int REFRESH_SECONDS = 30 * 24 * 60 * 60;
    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();
    private static final String JWT_HEADER = URL.encodeToString(
            "{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));

    private final ObjectMapper json;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final byte[] signingKey;

    public IdentityTokens(ObjectMapper json, Clock clock, @Value("${wallet.identity.signing-key:}") String key) {
        this.json = json;
        this.clock = clock;
        signingKey = key.isBlank() ? random.generateSeed(32) : Base64.getDecoder().decode(key);
        if (signingKey.length < 32) {
            throw new IllegalArgumentException("Identity signing key must decode to at least 32 bytes");
        }
    }

    String newRefreshToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return URL.encodeToString(bytes);
    }

    String newOtp() {
        return String.format(java.util.Locale.ROOT, "%06d", random.nextInt(1_000_000));
    }

    byte[] otpHash(java.util.UUID challenge, String otp) {
        return mac("otp:" + challenge + ":" + otp);
    }

    byte[] refreshHash(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    String access(long user, java.util.UUID family) {
        try {
            long now = clock.instant().getEpochSecond();
            String payload = URL.encodeToString(json.writeValueAsBytes(
                    new Claims("wallet", "wallet-api", Long.toString(user), now, now + ACCESS_SECONDS, family)));
            String message = JWT_HEADER + "." + payload;
            return message + "." + URL.encodeToString(mac(message));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("Cannot encode access token", ex);
        }
    }

    public long subject(String authorization) {
        return verified(authorization).user();
    }

    Access verified(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 1024) {
            throw new IdentityService.Rejected(401, "ACCESS_REQUIRED");
        }
        String token = authorization.substring(7);
        String[] parts = token.split("\\.", -1);
        if (parts.length == 3 && JWT_HEADER.equals(parts[0])) {
            try {
                var decoder = Base64.getUrlDecoder();
                if (MessageDigest.isEqual(mac(parts[0] + "." + parts[1]), decoder.decode(parts[2]))) {
                    Claims claims = json.readValue(decoder.decode(parts[1]), Claims.class);
                    long user = Long.parseLong(claims.sub());
                    long now = clock.instant().getEpochSecond();
                    if ("wallet".equals(claims.iss()) && "wallet-api".equals(claims.aud()) && user > 0
                            && claims.iat() <= now && claims.exp() > now
                            && claims.exp() - claims.iat() == ACCESS_SECONDS && claims.family() != null) {
                        return new Access(user, claims.family());
                    }
                }
            } catch (java.io.IOException | IllegalArgumentException malformed) {
                // Return the same response for malformed credentials.
            }
        }
        throw new IdentityService.Rejected(401, "ACCESS_INVALID");
    }

    private byte[] mac(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingKey, "HmacSHA256"));
            return mac.doFinal(value.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC unavailable", ex);
        }
    }

    record Access(long user, java.util.UUID family) {}
    private record Claims(String iss, String aud, String sub, long iat, long exp, java.util.UUID family) {}
}
