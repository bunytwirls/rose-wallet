package com.mfs.wallet.lending;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import com.mfs.wallet.identity.IdentityService.Rejected;
import com.mfs.wallet.wallet.LoanLedger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class LendingService {
    private static final ZoneId BUSINESS_ZONE = ZoneOffset.ofHours(6);
    private static final String LOAN = """
            SELECT id, user_id, principal, outstanding_principal, status, disbursed_at, annual_rate_bps FROM wallet.loans
            """;

    private final JdbcTemplate jdbc;
    private final LoanLedger ledger;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final int rate;
    private final long cap;
    private final int minAgeDays;

    LendingService(JdbcTemplate jdbc, LoanLedger ledger, PlatformTransactionManager manager, Clock clock,
            @Value("${wallet.lending.annual-rate-bps:2400}") int rate,
            @Value("${wallet.lending.portfolio-cap-minor-units:100000000}") long cap,
            @Value("${wallet.lending.minimum-age-days:7}") int minAgeDays) {
        if (rate < 0 || rate > 10000 || cap <= 0 || minAgeDays < 0 || minAgeDays > 3650) {
            throw new IllegalArgumentException("Invalid lending configuration");
        }
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.tx = new TransactionTemplate(manager);
        this.clock = clock;
        this.rate = rate;
        this.cap = cap;
        this.minAgeDays = minAgeDays;
    }

    LoanSchedule.Quote quote(long amount, int term) {
        validateTerms(amount, term);
        return LoanSchedule.calculate(amount, rate, term, today());
    }

    Eligibility eligibility(long user) {
        return eligibility(user, false);
    }

    private Eligibility eligibility(long user, boolean lock) {
        var borrower = jdbc.query("""
                SELECT status, created_at, locked_until FROM wallet.users WHERE id = ?
                """ + (lock ? " FOR NO KEY UPDATE" : ""), rows -> {
            if (!rows.next()) {
                throw new Rejected(404, "WALLET_UNAVAILABLE");
            }
            Timestamp until = rows.getTimestamp("locked_until");
            return new Borrower("ACTIVE".equals(rows.getString("status")),
                    rows.getTimestamp("created_at").toInstant(), until == null ? null : until.toInstant());
        }, user);
        var reasons = new ArrayList<String>();
        Instant now = clock.instant();
        if (!borrower.active() || borrower.lockedUntil() != null && borrower.lockedUntil().isAfter(now)) {
            reasons.add("ACCOUNT_LOCKED");
        }
        if (borrower.createdAt().plusSeconds(minAgeDays * 86400L).isAfter(now)) {
            reasons.add("ACCOUNT_TOO_NEW");
        }
        UUID active = jdbc.query("""
                SELECT id FROM wallet.loans WHERE user_id = ? AND status = 'ACTIVE'
                """, rows -> rows.next() ? rows.getObject("id", UUID.class) : null, user);
        if (active != null) {
            reasons.add("ACTIVE_LOAN");
        }
        long projected = jdbc.queryForObject("SELECT balance FROM wallet.accounts WHERE type = 'LOAN_RECEIVABLE'",
                Long.class);
        long maximum = Math.max(0, Math.min(1_000_000, cap + projected));
        if (maximum < 100_000) {
            reasons.add("PORTFOLIO_LIMIT");
        }
        return new Eligibility(reasons.isEmpty(), reasons.isEmpty() ? maximum : 0, List.copyOf(reasons), active, rate);
    }

    Receipt disburse(long user, long amount, int term, UUID key) {
        validateTerms(amount, term);
        return inTransaction(() -> {
            Receipt prior = claim(user, key, "loan:" + amount + ":" + term);
            if (prior != null) {
                return prior;
            }
            Eligibility eligibility = eligibility(user, true);
            if (!eligibility.eligible() || amount > eligibility.maximumMinorUnits()) {
                throw new Rejected(422, "LOAN_NOT_ELIGIBLE");
            }
            Instant now = now();
            UUID loan = UUID.randomUUID();
            UUID transaction = transactionId(now);
            LoanSchedule.Quote quote = LoanSchedule.calculate(amount, rate, term, LocalDate.ofInstant(now, BUSINESS_ZONE));
            jdbc.update("""
                    INSERT INTO wallet.loans (id, user_id, principal, outstanding_principal, annual_rate_bps,
                                               term_months, status, disbursed_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE', ?)
                    """, loan, user, amount, amount, rate, term, Timestamp.from(now));
            for (var row : quote.instalments()) {
                jdbc.update("""
                        INSERT INTO wallet.loan_installments (loan_id, sequence, due_date, principal_due, interest_due)
                        VALUES (?, ?, ?, ?, ?)
                        """, loan, row.sequence(), row.dueDate(), row.principalMinorUnits(), row.interestMinorUnits());
            }
            ledger.postDisbursement(user, loan, transaction, amount, cap, now);
            finish(user, key, transaction);
            return new Receipt(loan, transaction, amount, now);
        });
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Status status(long user, UUID id) {
        Loan loan = find(user, id, false);
        LocalDate day = today();
        var rows = instalments(id);
        var schedule = rows.stream().map(row -> new InstalmentView(row.sequence(), row.due(),
                row.principalRemaining(), row.interestRemaining(), row.due().isBefore(day)
                        && row.principalRemaining() + row.interestRemaining() > 0)).toList();
        long due = rows.stream().filter(row -> !row.due().isAfter(day))
                .mapToLong(row -> row.principalRemaining() + row.interestRemaining()).sum();
        return new Status(loan.id(), loan.status(), loan.principal(), loan.outstanding(), due,
                loan.outstanding() + payoffInterest(rows, day), schedule, loan.annualRateBps());
    }

    Receipt repay(long user, UUID loanId, boolean payoff, long amount, UUID key) {
        if (amount <= 0) {
            throw new Rejected(400, "INVALID_AMOUNT");
        }
        return inTransaction(() -> {
            Receipt prior = claim(user, key, "repay:" + loanId + ":" + payoff + ":" + amount);
            if (prior != null) {
                return prior;
            }
            jdbc.queryForObject("SELECT id FROM wallet.users WHERE id = ? FOR NO KEY UPDATE", Long.class, user);
            Loan loan = find(user, loanId, true);
            if (!"ACTIVE".equals(loan.status())) {
                throw new Rejected(409, "LOAN_CLOSED");
            }
            Instant now = now();
            LocalDate day = LocalDate.ofInstant(now, BUSINESS_ZONE);
            var rows = instalments(loanId);
            long charge = payoff ? loan.outstanding() + payoffInterest(rows, day) : amount;
            if (charge <= 0 || payoff && charge > amount) {
                throw new Rejected(422, "PAYOFF_RECONFIRMATION_REQUIRED");
            }
            long remaining = charge;
            long paidPrincipal = 0;
            long paidInterest = 0;
            LocalDate interestThrough = interestThrough(rows, day);
            for (var row : rows) {
                if (!payoff && (remaining == 0 || row.due().isAfter(day))) {
                    break;
                }
                long interest = payoff
                        ? (row.due().isAfter(interestThrough) ? 0 : row.interestRemaining())
                        : Math.min(remaining, row.interestRemaining());
                remaining -= interest;
                long principal = payoff ? row.principalRemaining() : Math.min(remaining, row.principalRemaining());
                remaining -= principal;
                long waived = payoff ? row.interestRemaining() - interest : 0;
                jdbc.update("""
                        UPDATE wallet.loan_installments
                        SET principal_paid = principal_paid + ?, interest_paid = interest_paid + ?,
                            interest_waived = interest_waived + ?
                        WHERE loan_id = ? AND sequence = ?
                        """, principal, interest, waived, loanId, row.sequence());
                paidPrincipal += principal;
                paidInterest += interest;
            }
            if (remaining != 0) {
                throw new Rejected(422, "PAYMENT_EXCEEDS_DUE");
            }
            boolean closed = loan.outstanding() == paidPrincipal;
            jdbc.update("""
                    UPDATE wallet.loans SET outstanding_principal = ?, status = ?, closed_at = ?
                    WHERE id = ?
                    """, loan.outstanding() - paidPrincipal, closed ? "CLOSED" : "ACTIVE",
                    closed ? Timestamp.from(now) : null, loanId);
            UUID transaction = transactionId(now);
            ledger.postRepayment(user, loanId, transaction, paidPrincipal, paidInterest, now);
            finish(user, key, transaction);
            return new Receipt(loanId, transaction, charge, now);
        });
    }

    private long payoffInterest(List<Instalment> rows, LocalDate day) {
        LocalDate through = interestThrough(rows, day);
        return rows.stream().filter(row -> !row.due().isAfter(through)).mapToLong(Instalment::interestRemaining).sum();
    }

    private static LocalDate interestThrough(List<Instalment> rows, LocalDate day) {
        return rows.stream().map(Instalment::due).filter(due -> !due.isBefore(day)).findFirst().orElse(day);
    }

    private List<Instalment> instalments(UUID id) {
        return jdbc.query("""
                SELECT sequence, due_date, principal_due - principal_paid AS principal,
                       interest_due - interest_paid - interest_waived AS interest
                FROM wallet.loan_installments WHERE loan_id = ? ORDER BY sequence
                """, (row, index) -> new Instalment(row.getInt("sequence"), row.getObject("due_date", LocalDate.class),
                row.getLong("principal"), row.getLong("interest")), id);
    }

    private Loan find(long user, UUID id, boolean lock) {
        Loan loan = jdbc.query(LOAN + " WHERE id = ?" + (lock ? " FOR NO KEY UPDATE" : ""),
                rows -> rows.next() ? readLoan(rows) : null, id);
        if (loan == null) {
            throw new Rejected(404, "LOAN_NOT_FOUND");
        }
        if (loan.user() != user) {
            throw new Rejected(403, "LOAN_FORBIDDEN");
        }
        return loan;
    }

    private static Loan readLoan(ResultSet row) throws SQLException {
        return new Loan(row.getObject("id", UUID.class), row.getLong("user_id"),
                row.getLong("principal"), row.getLong("outstanding_principal"), row.getString("status"),
                row.getInt("annual_rate_bps"));
    }

    private Receipt claim(long user, UUID key, String request) {
        jdbc.execute("SET LOCAL lock_timeout = '2s'");
        byte[] fingerprint;
        try {
            fingerprint = MessageDigest.getInstance("SHA-256").digest(request.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
        int inserted = jdbc.update("""
                INSERT INTO wallet.idempotency_keys (user_id, idem_key, request_hash) VALUES (?, ?, ?)
                ON CONFLICT (user_id, idem_key) DO NOTHING
                """, user, key, fingerprint);
        if (inserted == 1) {
            return null;
        }
        return jdbc.query("""
                SELECT k.request_hash, k.completed_at > clock_timestamp() - interval '72 hours' AS replayable,
                       t.loan_id, t.id, t.amount, t.created_at
                FROM wallet.idempotency_keys k JOIN wallet.transactions t ON t.id = k.transaction_id
                WHERE k.user_id = ? AND k.idem_key = ?
                """, rows -> {
            if (!rows.next() || !MessageDigest.isEqual(fingerprint, rows.getBytes("request_hash"))) {
                throw new Rejected(422, "IDEMPOTENCY_KEY_REUSED");
            }
            if (!rows.getBoolean("replayable")) {
                throw new Rejected(409, "IDEMPOTENCY_RESULT_EXPIRED");
            }
            return new Receipt(rows.getObject("loan_id", UUID.class), rows.getObject("id", UUID.class),
                    rows.getLong("amount"), rows.getTimestamp("created_at").toInstant());
        }, user, key);
    }

    private void finish(long user, UUID key, UUID transaction) {
        jdbc.update("""
                UPDATE wallet.idempotency_keys SET transaction_id = ?, completed_at = clock_timestamp()
                WHERE user_id = ? AND idem_key = ?
                """, transaction, user, key);
    }

    private <T> T inTransaction(java.util.function.Supplier<T> work) {
        for (int attempt = 0; ; attempt++) {
            try {
                return Objects.requireNonNull(tx.execute(status -> work.get()));
            } catch (DataAccessException failure) {
                if (!(failure.getMostSpecificCause() instanceof SQLException sql)
                        || !("55P03".equals(sql.getSQLState()) || "40P01".equals(sql.getSQLState()))) {
                    throw failure;
                }
                if (attempt == 2) {
                    throw new Rejected(503, "TRANSFER_BUSY");
                }
                try {
                    Thread.sleep(ThreadLocalRandom.current().nextLong(10, 51));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new Rejected(503, "TRANSFER_BUSY");
                }
            }
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), BUSINESS_ZONE);
    }

    private static UUID transactionId(Instant now) {
        UUID random = UUID.randomUUID();
        return new UUID((now.toEpochMilli() << 16) | 0x7000L | (random.getMostSignificantBits() & 0xfffL),
                random.getLeastSignificantBits());
    }

    private static void validateTerms(long amount, int term) {
        if (amount < 100_000 || amount > 1_000_000 || term != 3 && term != 6 && term != 12) {
            throw new Rejected(400, "INVALID_LOAN_TERMS");
        }
    }

    private record Borrower(boolean active, Instant createdAt, Instant lockedUntil) {}
    private record Loan(UUID id, long user, long principal, long outstanding, String status, int annualRateBps) {}
    private record Instalment(int sequence, LocalDate due, long principalRemaining, long interestRemaining) {}
    record Eligibility(boolean eligible, long maximumMinorUnits, List<String> reasons, UUID activeLoanId, int annualRateBps) {}
    record Receipt(UUID loanId, UUID transactionId, long amountMinorUnits, Instant createdAt) {}
    record InstalmentView(int sequence, LocalDate dueDate, long principalMinorUnits, long interestMinorUnits, boolean overdue) {}
    record Status(UUID loanId, String status, long principalMinorUnits, long outstandingMinorUnits, long dueMinorUnits,
            long payoffMinorUnits, List<InstalmentView> instalments, int annualRateBps) {}
}
