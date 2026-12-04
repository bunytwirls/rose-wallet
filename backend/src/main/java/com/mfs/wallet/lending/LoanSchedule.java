package com.mfs.wallet.lending;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

public final class LoanSchedule {
    private static final MathContext CALCULATION = MathContext.DECIMAL128;

    private LoanSchedule() {}

    public static Quote calculate(long principalMinorUnits, int annualRateBps, int months, LocalDate disbursed) {
        if (principalMinorUnits <= 0 || annualRateBps < 0 || months != 3 && months != 6 && months != 12) {
            throw new IllegalArgumentException("Invalid loan schedule terms");
        }
        BigDecimal principal = BigDecimal.valueOf(principalMinorUnits);
        BigDecimal rate = BigDecimal.valueOf(annualRateBps).divide(BigDecimal.valueOf(120_000), CALCULATION);
        BigDecimal emi;
        if (annualRateBps == 0) {
            emi = principal.divide(BigDecimal.valueOf(months), CALCULATION);
        } else {
            BigDecimal factor = BigDecimal.ONE.add(rate).pow(months, CALCULATION);
            emi = principal.multiply(rate).multiply(factor).divide(factor.subtract(BigDecimal.ONE), CALCULATION);
        }
        long regularPayment = round(emi);
        long outstanding = principalMinorUnits;
        long totalInterest = 0;
        var instalments = new ArrayList<Instalment>(months);
        for (int seq = 1; seq <= months; seq++) {
            long interest = round(BigDecimal.valueOf(outstanding).multiply(rate));
            long applied = seq == months ? outstanding : Math.max(0, Math.min(outstanding, regularPayment - interest));
            outstanding -= applied;
            totalInterest = Math.addExact(totalInterest, interest);
            instalments.add(new Instalment(seq, disbursed.plusMonths(seq), applied, interest,
                    Math.addExact(applied, interest)));
        }
        return new Quote(principalMinorUnits, annualRateBps, months, regularPayment, totalInterest,
                Math.addExact(principalMinorUnits, totalInterest), List.copyOf(instalments));
    }

    private static long round(BigDecimal value) {
        return value.setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    public record Quote(long principalMinorUnits, int annualRateBps, int months, long regularPaymentMinorUnits,
            long interestMinorUnits, long totalMinorUnits, List<Instalment> instalments) {}

    public record Instalment(int sequence, LocalDate dueDate, long principalMinorUnits, long interestMinorUnits,
            long paymentMinorUnits) {}
}
