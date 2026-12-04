package com.mfs.wallet.shared;

/** A signed credit amount stored as whole minor units. */
public record Money(long minorUnits) {
    public Money plus(Money other) {
        return new Money(Math.addExact(minorUnits, other.minorUnits));
    }

    public Money minus(Money other) {
        return new Money(Math.subtractExact(minorUnits, other.minorUnits));
    }
}
