package com.mfs.wallet.wallet;

import java.time.LocalDate;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import com.fasterxml.jackson.databind.JsonNode;
import com.mfs.wallet.identity.IdentityRateLimit;
import com.mfs.wallet.identity.IdentityService;
import com.mfs.wallet.identity.IdentityTokens;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
class WalletController {
    private static final long TRANSFER_PIN_THRESHOLD_MINOR_UNITS = 1_000_000;
    private final IdentityTokens tokens;
    private final IdentityService identity;
    private final WalletTransfers transfers;
    private final WalletQueries queries;
    private final ObjectProvider<WalletFaucet> faucet;
    private final IdentityRateLimit limits;

    WalletController(IdentityTokens tokens, IdentityService identity, WalletTransfers transfers,
            WalletQueries queries, ObjectProvider<WalletFaucet> faucet, IdentityRateLimit limits) {
        this.tokens = tokens;
        this.identity = identity;
        this.transfers = transfers;
        this.queries = queries;
        this.faucet = faucet;
        this.limits = limits;
    }

    @GetMapping("/me")
    Me me(@RequestHeader(name = "Authorization", required = false) String bearer) {
        long user = tokens.subject(bearer);
        var details = identity.profile(user);
        var balance = queries.balance(user);
        return new Me(details.name(), details.phone(), balance.balanceMinorUnits(),
                balance.dailyUsedMinorUnits(), balance.dailyRemainingMinorUnits());
    }

    @PostMapping("/transfers")
    ResponseEntity<WalletTransfers.Receipt> transfer(
            @RequestHeader(name = "Authorization", required = false) String bearer,
            @RequestHeader(name = "Idempotency-Key", required = false) String key,
            @RequestBody TransferRequest request, HttpServletRequest http) {
        long sender = identity.spendingSubject(bearer);
        limits.checkWallet(false, http.getRemoteAddr(), sender);
        UUID requestKey = requestKey(key);
        long amount = amount(request.amountMinorUnits());
        if (amount >= TRANSFER_PIN_THRESHOLD_MINOR_UNITS) {
            identity.confirmPin(sender, request.pin(), http.getRemoteAddr());
        }
        long recipient = identity.recipientId(request.recipientPhone());
        return ResponseEntity.status(201).body(transfers.send(sender, recipient, amount, requestKey));
    }

    @GetMapping("/operations/{key}")
    ResponseEntity<WalletTransfers.Receipt> operation(
            @RequestHeader(name = "Authorization", required = false) String bearer, @PathVariable UUID key) {
        var receipt = transfers.operationReceipt(tokens.subject(bearer), key);
        return receipt == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(receipt);
    }

    @PostMapping("/transfers/recipient")
    Recipient recipient(@RequestHeader(name = "Authorization", required = false) String bearer,
            @RequestBody RecipientRequest request, HttpServletRequest http) {
        limits.checkRecipient(http.getRemoteAddr(), tokens.subject(bearer));
        return new Recipient(identity.recipientLabel(request.recipientPhone()));
    }

    @PostMapping("/dev/faucet")
    ResponseEntity<WalletTransfers.Receipt> fund(
            @RequestHeader(name = "Authorization", required = false) String bearer,
            @RequestHeader(name = "Idempotency-Key", required = false) String key,
            @RequestBody FundingRequest request, HttpServletRequest http) {
        WalletFaucet demo = faucet.getIfAvailable();
        if (demo == null) {
            throw new IdentityService.Rejected(404, "FAUCET_UNAVAILABLE");
        }
        long user = identity.spendingSubject(bearer);
        limits.checkWallet(true, http.getRemoteAddr(), user);
        return ResponseEntity.status(201).body(demo.claim(user, amount(request.amountMinorUnits()), requestKey(key)));
    }

    @GetMapping("/transactions")
    WalletQueries.Page history(@RequestHeader(name = "Authorization", required = false) String bearer,
            @RequestParam(required = false) String cursor, @RequestParam(required = false) String type,
            @RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to) {
        return queries.history(tokens.subject(bearer), cursor, type, from, to);
    }

    @GetMapping("/transactions/{id}")
    WalletQueries.Transaction detail(@RequestHeader(name = "Authorization", required = false) String bearer,
            @PathVariable UUID id) {
        return queries.detail(tokens.subject(bearer), id);
    }

    private static long amount(JsonNode value) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0) {
            throw new IdentityService.Rejected(400, "INVALID_AMOUNT");
        }
        return value.longValue();
    }

    private static UUID requestKey(String value) {
        if (value != null && value.length() == 36) {
            try {
                return UUID.fromString(value);
            } catch (IllegalArgumentException malformed) {
                // Missing and malformed keys use the same contract.
            }
        }
        throw new IdentityService.Rejected(400, "INVALID_IDEMPOTENCY_KEY");
    }

    record TransferRequest(String recipientPhone, JsonNode amountMinorUnits, String pin) {}
    record RecipientRequest(String recipientPhone) {}
    record Recipient(String label) {}
    record FundingRequest(JsonNode amountMinorUnits) {}
    record Me(String name, String phone, long balanceMinorUnits, long dailyUsedMinorUnits, long dailyRemainingMinorUnits) {}
}
