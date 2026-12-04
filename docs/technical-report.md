# Rose Wallet technical report

Rose Wallet is a mobile-first progressive web app for simulated credits. Reviewers can enroll a synthetic account, claim demo funds, transfer credits, inspect activity and notifications, and take and repay a fixed-term demo loan. Follow the [local setup](../README.md#start-locally) to exercise those flows.

## System design

Caddy serves the React and TypeScript app and proxies API requests on the same origin. The Spring Boot application uses domain packages for identity, wallet, notifications, and lending. PostgreSQL holds durable state. A one-shot migration service runs Flyway before the API starts, and the API uses a separate database role with narrower permissions. [Architecture and data model](architecture.md) · [Database migrations](../backend/src/main/resources/db/migration)

| Design decision | Implementation and trade-off |
| --- | --- |
| Integer amounts and a double-entry ledger | Amounts use integer minor units, with 100 minor units per credit. Journal writes and cached balances update together. The `wallet.ledger_mismatches` view reconciles derived state against the journal. [Ledger layout](adr/0004-ledger-layout.md) |
| Ordered locks and request replay | Transfers lock affected accounts in a stable order. Idempotency keys bind retries to request details, and the UI can look up a committed receipt after an uncertain response. [Ledger locking](adr/0002-ledger-locking.md) · [Idempotency](adr/0003-ledger-idempotency.md) |
| Transactional notification outbox | Events are recorded with ledger operations. A relay materializes the feed, so notification visibility follows the ledger commit and can lag it. [Notification relay](../backend/src/main/java/com/mfs/wallet/notification/Notifications.java) |
| Ledger-backed lending | Loan disbursements and repayments produce journal entries. Repayments apply distinct principal and interest amounts. [Loan accounting](adr/0005-loan-accounting.md) |

## Verification

| Check | Evidence |
| --- | --- |
| Build and module boundaries | The container builds compile the Java application, run Maven tests including the architecture rules, and type-check and bundle the PWA. [Backend build](../backend/Dockerfile) · [Frontend build](../frontend/Dockerfile) |
| Database and API behavior | The CI workflow starts a disposable stack and runs checks for migration and runtime role separation, ledger concurrency and replay, and identity behavior. [GitHub Actions workflow](../.github/workflows/foundation.yml) |
| End-to-end behavior | The Chromium journey covers enrollment, transfer recovery, lending, notifications, and service-worker caching. [Browser journey](../frontend/tests/wallet-journey.mjs) |
| Capacity and recovery | The k6 scenarios and backup and restore scripts provide procedures for gathering environment-specific evidence. Capacity targets and recovery times still need measurement on the target host. [Load scenarios](../loadtest/README.md) · [Recovery runbook](deployment.md#back-up-and-restore) |

## Scope and limitations

Funding and lending use simulated credits. Enrollment uses demo codes, and verified phone ownership and real payment rails are outside the implemented demo. Public demo hosting requires HTTPS, a dedicated database, and a persistent signing key. The deployment runbook describes those settings and how to exercise recovery. [Threat model](threat-model.md) · [Security tracker](security.md) · [Deployment runbook](deployment.md)
