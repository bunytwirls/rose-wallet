# 0003 Ledger idempotency

The primary key is the acting user ID and client UUID. The fingerprint contains an operation code, the target user ID, and the exact integer amount. A duplicate insert waits for the first transaction to commit or roll back. A conflicting committed claim is looked up in a separate READ COMMITTED statement.

The key, fingerprint, transaction reference, and completion timestamp survive for the life of the demo dataset. The ledger receipt is reconstructed from immutable transaction fields during the 72-hour replay window. This representation avoids a second stored response payload. Outside the window, a matching key reports expiry and a changed fingerprint reports key reuse. An aborted claim leaves no binding.
