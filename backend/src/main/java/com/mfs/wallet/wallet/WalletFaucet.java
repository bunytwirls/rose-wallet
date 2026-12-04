package com.mfs.wallet.wallet;

import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Service
@Profile("demo")
public class WalletFaucet {
    private final WalletTransfers ledger;
    private final long accountCap;
    private final long globalCap;

    public WalletFaucet(WalletTransfers ledger,
            @Value("${wallet.faucet.account-cap-minor-units:1000000}") long accountCap,
            @Value("${wallet.faucet.global-cap-minor-units:1000000000}") long globalCap) {
        if (accountCap <= 0 || globalCap < accountCap) {
            throw new IllegalArgumentException("Faucet caps must be positive and ordered");
        }
        this.ledger = ledger;
        this.accountCap = accountCap;
        this.globalCap = globalCap;
    }

    public WalletTransfers.Receipt claim(long userId, long amountMinorUnits, UUID key) {
        return ledger.fund(userId, amountMinorUnits, key, accountCap, globalCap);
    }
}
