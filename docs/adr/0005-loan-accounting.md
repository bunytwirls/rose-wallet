# 0005 Loan accounting

Loans use cash-basis interest recognition. Disbursement debits loan receivables and credits the borrower wallet. Repayment debits the wallet, credits principal to receivables, and credits interest to income. Future interest waived at payoff has no ledger entry.

The loan service acquires the idempotency key, borrower row, and existing loan row before the wallet module locks posting accounts in ascending ID order. Each mutation commits the loan state, instalment allocations, transaction, journal, balance projections, audit, and outbox event together.

Reconciliation compares outstanding principal to the instalment schedule, loan transaction postings, and the receivable account. It checks closed loans for zero collectible balances.
