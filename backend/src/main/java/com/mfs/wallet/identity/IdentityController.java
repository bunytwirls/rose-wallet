package com.mfs.wallet.identity;

import java.time.Duration;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
class IdentityController {
    private static final String COOKIE = "__Host-wallet-refresh";
    private final IdentityService identity;
    private final Environment environment;
    private final boolean generatedOnly;

    IdentityController(IdentityService identity, Environment environment,
            @Value("${wallet.identity.generated-only:false}") boolean generatedOnly) {
        this.identity = identity;
        this.environment = environment;
        this.generatedOnly = generatedOnly;
    }

    @PostMapping(value = "/register", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<IdentityService.Registration> register(@RequestBody RegistrationRequest body,
            HttpServletRequest request) {
        requireDemoEnrollment();
        if (generatedOnly && body.phone() != null) {
            throw new IdentityService.Rejected(400, "GENERATED_WALLET_ID_REQUIRED");
        }
        return ResponseEntity.status(201).body(
                identity.register(body.phone(), body.name(), body.pin(), request.getRemoteAddr()));
    }

    @PostMapping(value = "/otp/verify", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> verify(@RequestBody VerifyRequest body, HttpServletRequest request) {
        requireDemoEnrollment();
        identity.verify(body.challengeId(), body.otp(), request.getRemoteAddr());
        return ResponseEntity.noContent().build();
    }

    private void requireDemoEnrollment() {
        if (!environment.acceptsProfiles(Profiles.of("demo"))) {
            throw new IdentityService.Rejected(404, "ENROLLMENT_UNAVAILABLE");
        }
    }

    @PostMapping(value = "/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Access> login(@RequestBody LoginRequest body, HttpServletRequest request) {
        return session(identity.login(body.phone(), body.pin(), request.getRemoteAddr()));
    }

    @PostMapping("/refresh")
    ResponseEntity<Access> refresh(@CookieValue(name = COOKIE, required = false) String refresh,
            HttpServletRequest request) {
        return session(identity.refresh(refresh, request.getRemoteAddr()));
    }

    @PostMapping("/logout")
    ResponseEntity<Void> logout(@CookieValue(name = COOKIE, required = false) String refresh) {
        identity.logout(refresh);
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", 0)).build();
    }

    private static ResponseEntity<Access> session(IdentityService.Session session) {
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie(session.refresh(), session.maxAge()))
                .body(new Access(session.access(), IdentityTokens.ACCESS_SECONDS));
    }

    private static String cookie(String value, long maxAge) {
        return ResponseCookie.from(COOKIE, value).path("/").httpOnly(true).secure(true).sameSite("Strict")
                .maxAge(Duration.ofSeconds(maxAge)).build().toString();
    }

    record RegistrationRequest(String phone, String name, String pin) {}
    record VerifyRequest(UUID challengeId, String otp) {}
    record LoginRequest(String phone, String pin) {}
    record Access(String accessToken, int expiresIn) {}
}
