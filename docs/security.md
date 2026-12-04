# Rose Wallet security implementation tracker

To report a vulnerability, follow the [security policy](../SECURITY.md).

The review covers the checked-in application, deployment configuration, and operations scripts. Statuses describe repository evidence. Live deployment settings and recovery exercises remain unverified.

| Status | Meaning |
| --- | --- |
| Complete | The control is implemented in the repository. |
| Impending | A prerequisite or partial implementation exists, or the repository documents a plan for the work. |
| Not yet started | The reviewed repository shows no implementation or documented plan for the specific change. |

## Public demo and account security

| Implementation | Status | Evidence and remaining work |
| --- | --- | --- |
| Gate mock OTP responses behind the demo profile and isolate demo accounts | Impending | Mock enrollment is available only under the demo profile. The public overlay accepts generated IDs only. Deploy the demo with a dedicated database and signing key. [Identity controller](../backend/src/main/java/com/mfs/wallet/identity/IdentityController.java) · [Deployment runbook](deployment.md) |
| Generate synthetic identities for the public demo | Complete | Registration creates a server-generated wallet ID. The public demo rejects caller-supplied numbers, while existing IDs can still sign in. [Identity controller](../backend/src/main/java/com/mfs/wallet/identity/IdentityController.java) · [Registration form](../frontend/src/main.tsx) |
| Verify phone ownership for real enrollment and prevent account enumeration | Not yet started | Non-demo registration and OTP verification are disabled. Real enrollment needs a verification provider, a delivery channel, and a generic public response that does not disclose account existence. [Identity controller](../backend/src/main/java/com/mfs/wallet/identity/IdentityController.java) |
| Enforce shared rate limits using a trusted client address | Complete | PostgreSQL stores rate-limit buckets across replicas and restarts. Caddy overwrites the client address header and Tomcat trusts it only from the configured Caddy address. [Rate limiter](../backend/src/main/java/com/mfs/wallet/identity/IdentityRateLimit.java) · [Compose](../compose.yaml) |
| Prevent embedding of the interactive wallet | Complete | Caddy sets `frame-ancestors 'none'` on wallet responses. [Caddy configuration](../frontend/Caddyfile) |

## Sessions and transaction authorization

| Implementation | Status | Evidence and remaining work |
| --- | --- | --- |
| Require fresh authorization for higher-risk transfers | Complete | The server checks the PIN on transfer submissions of 10,000 credits or more and binds idempotency to the transfer details. [Transfer controller](../backend/src/main/java/com/mfs/wallet/wallet/WalletController.java) |
| Invalidate spending authorization immediately on sign-out | Complete | New bearer tokens identify the refresh family. Transfers, demo funding, and loan mutations verify that it remains active before authorizing spending. [Identity service](../backend/src/main/java/com/mfs/wallet/identity/IdentityService.java) |
| Keep a signed-out wallet closed if revocation fails | Complete | The browser persists sign-out state, blocks automatic restoration, and lets the user retry pending revocation. [Client API](../frontend/src/api.ts) · [Sign-out UI](../frontend/src/main.tsx) |
| Distinguish expired sessions from wrong confirmation PINs | Complete | Only access-token errors trigger a refresh and retry. Confirmation PIN errors have a distinct code, and transient startup failures offer a retry. [Client API](../frontend/src/api.ts) · [PIN confirmation](../backend/src/main/java/com/mfs/wallet/identity/IdentityService.java) |

## Transaction recovery

| Implementation | Status | Evidence and remaining work |
| --- | --- | --- |
| Add a read-only outcome check for uncertain transfers | Complete | An account-scoped GET returns a committed receipt by operation reference. The UI provides a separate status check and explicitly labels resubmission. [Transfer controller](../backend/src/main/java/com/mfs/wallet/wallet/WalletController.java) · [Send flow](../frontend/src/main.tsx) |
| Retain a durable reference for each unresolved loan payment | Complete | Pending loan operations in the browser retain independent references and offer read-only receipt checks. [Loan UI](../frontend/src/main.tsx) |
| Show a privacy-preserving recipient label at transfer review | Complete | An authenticated, rate-limited lookup returns a masked recipient label. Review displays it beside the supplied destination. [Transfer controller](../backend/src/main/java/com/mfs/wallet/wallet/WalletController.java) · [Send flow](../frontend/src/main.tsx) |
| Separate confirmed loan results from data-refresh failures | Complete | Loan success stays visible if refreshing balances fails. The UI offers a dedicated refresh retry. [Loan UI](../frontend/src/main.tsx) |
| Refresh stale payoff terms before reconfirmation | Complete | A payoff reconfirmation error exits the old confirmation and fetches current terms for a new review. [Loan UI](../frontend/src/main.tsx) |

## Deployment and recovery

| Implementation | Status | Evidence and remaining work |
| --- | --- | --- |
| Separate migration credentials from the running API | Complete | A one-shot Compose migration service receives the migrator credential. The API receives only its runtime database password. [Compose](../compose.yaml) · [Application entry point](../backend/src/main/java/com/mfs/wallet/WalletApplication.java) |
| Invalidate old sessions after restoring a backup | Complete | Restore revokes recovered refresh families before the restore transaction commits. The runbook calls for a fresh signing key on the replacement host. [Restore script](../infra/restore.sh) · [Deployment runbook](deployment.md) |
| Encrypt backups and manage access and retention | Impending | Backup output is encrypted for a configured GPG recipient. Restore accepts encrypted archives. The deployment still needs an escrowed recovery key and an off-host retention policy. [Backup script](../infra/backup.sh) · [Deployment runbook](deployment.md) |

## Controls already in place

| Control | Status | Evidence |
| --- | --- | --- |
| Argon2id PIN hashing and persisted PIN lockout | Complete | [Identity service](../backend/src/main/java/com/mfs/wallet/identity/IdentityService.java) |
| Refresh-token rotation, reuse detection, and refresh-family revocation | Complete | [Identity service](../backend/src/main/java/com/mfs/wallet/identity/IdentityService.java) |
| Secure, HttpOnly, SameSite Strict refresh cookie and in-memory access token | Complete | [Identity controller](../backend/src/main/java/com/mfs/wallet/identity/IdentityController.java) · [Client API](../frontend/src/api.ts) |
| API `Cache-Control: no-store` and service-worker exclusion of API requests | Complete | [API headers](../backend/src/main/java/com/mfs/wallet/shared/ApiHeaders.java) · [Service worker](../frontend/public/sw.js) |
| Ledger locking and server-side idempotency | Complete | [Transfer service](../backend/src/main/java/com/mfs/wallet/wallet/WalletTransfers.java) · [Lending service](../backend/src/main/java/com/mfs/wallet/lending/LendingService.java) |
