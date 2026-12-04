package com.mfs.wallet.lending;

import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import com.fasterxml.jackson.databind.JsonNode;
import com.mfs.wallet.identity.IdentityService;
import com.mfs.wallet.identity.IdentityTokens;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class LoanQuoteController {
    private final IdentityTokens tokens;
    private final IdentityService identity;
    private final LendingService lending;

    LoanQuoteController(IdentityTokens tokens, IdentityService identity, LendingService lending) {
        this.tokens = tokens;
        this.identity = identity;
        this.lending = lending;
    }

    @GetMapping("/api/v1/loans/eligibility")
    LendingService.Eligibility eligibility(@RequestHeader(name = "Authorization", required = false) String bearer) {
        return lending.eligibility(tokens.subject(bearer));
    }

    @PostMapping("/api/v1/loans/quote")
    LoanSchedule.Quote quote(@RequestHeader(name = "Authorization", required = false) String bearer,
            @RequestBody QuoteRequest request) {
        tokens.subject(bearer);
        return lending.quote(positive(request.amountMinorUnits()), months(request.months()));
    }

    @PostMapping("/api/v1/loans")
    ResponseEntity<LendingService.Receipt> disburse(
            @RequestHeader(name = "Authorization", required = false) String bearer,
            @RequestHeader(name = "Idempotency-Key", required = false) UUID key,
            @RequestBody LoanRequest request, HttpServletRequest http) {
        long user = identity.spendingSubject(bearer);
        requireKey(key);
        identity.confirmPin(user, request.pin(), http.getRemoteAddr());
        return ResponseEntity.status(201).body(lending.disburse(user, positive(request.amountMinorUnits()),
                months(request.months()), key));
    }

    @GetMapping("/api/v1/loans/{id}")
    LendingService.Status status(@RequestHeader(name = "Authorization", required = false) String bearer,
            @PathVariable UUID id) {
        return lending.status(tokens.subject(bearer), id);
    }

    @PostMapping("/api/v1/loans/{id}/payments")
    ResponseEntity<LendingService.Receipt> repay(
            @RequestHeader(name = "Authorization", required = false) String bearer,
            @RequestHeader(name = "Idempotency-Key", required = false) UUID key,
            @PathVariable UUID id, @RequestBody PaymentRequest request, HttpServletRequest http) {
        long user = identity.spendingSubject(bearer);
        requireKey(key);
        if (request.mode() != null && !"PAYOFF".equals(request.mode())) {
            throw new IdentityService.Rejected(400, "INVALID_PAYMENT_MODE");
        }
        boolean payoff = "PAYOFF".equals(request.mode());
        if (payoff ? request.amountMinorUnits() != null : request.maximumMinorUnits() != null) {
            throw new IdentityService.Rejected(400, "INVALID_PAYMENT_MODE");
        }
        long amount = positive(payoff ? request.maximumMinorUnits() : request.amountMinorUnits());
        identity.confirmPin(user, request.pin(), http.getRemoteAddr());
        return ResponseEntity.status(201).body(lending.repay(user, id, payoff, amount, key));
    }

    private static long positive(JsonNode value) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0) {
            throw new IdentityService.Rejected(400, "INVALID_AMOUNT");
        }
        return value.longValue();
    }

    private static int months(JsonNode term) {
        if (term == null || !term.isIntegralNumber() || !term.canConvertToInt()) {
            throw new IdentityService.Rejected(400, "INVALID_LOAN_TERMS");
        }
        return term.intValue();
    }

    private static void requireKey(UUID key) {
        if (key == null) {
            throw new IdentityService.Rejected(400, "INVALID_IDEMPOTENCY_KEY");
        }
    }

    record QuoteRequest(JsonNode amountMinorUnits, JsonNode months) {}
    record LoanRequest(JsonNode amountMinorUnits, JsonNode months, String pin) {}
    record PaymentRequest(String mode, JsonNode amountMinorUnits, JsonNode maximumMinorUnits, String pin) {}
}
