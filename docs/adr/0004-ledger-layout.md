# 0004 Ledger layout

Use unpartitioned PostgreSQL tables with indexes for transaction access, account history, and outbox polling. Use signed BIGINT balances in integer minor units and UUIDv7 transaction IDs. Transfers and faucet funding each post one debit and one credit.

The reconciliation view starts from all transactions, so it can detect absent entries. It compares both posting sides and checks every balance projection and the global total in one statement snapshot.

Partitioning or a separate faucet allocation projection will be considered after measuring history queries and treasury contention on the reference dataset.
