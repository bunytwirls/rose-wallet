# 0002 Ledger locking

Use PostgreSQL READ COMMITTED with explicit row locks. Claim the request key first, lock users by ascending ID, and then lock accounts by ascending ID. Future loan operations acquire their loan row between the user and account locks.

Transfers serialize daily allowance changes under the outgoing account lock. Faucet claims serialize the lifetime allocation check under the treasury account lock. Foreign-key checks take key-share locks, compatible with the no-key-update locks used for existing users and accounts. The database privilege for appending journal entries excludes updates and deletes.

PostgreSQL deadlocks and lock timeouts roll back the whole attempt. The service retries up to twice with jitter and returns a retryable failure if the budget is exhausted.
