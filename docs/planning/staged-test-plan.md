# Staged test-driven implementation

For each slice, agree on the inputs, result, persisted state and side effects. Write a failing test through the normal entry point, verify the intended failure, implement, then refactor with the suite green. Split each group below into individually named cases. Every pull request links its cases to the requirement IDs in the implementation plan.

Use JUnit and jqwik for calculations and invariants, Testcontainers PostgreSQL for migrations and durable effects, MockMvc for HTTP contracts, Vitest for UI behavior, Playwright for user journeys, and k6 for load. Use fixed clocks, reproducible property seeds, isolated fixtures, and synchronized starts on separate DB connections for concurrent cases. Assert response, committed state and side-effect counts together. A phase exits when its cases and prior regression gates pass. Record manual evidence for deployment and device checks.

## Phase 0 · Foundations

| Case | Expected result |
|---|---|
| BOOT-01 Clean migration, restart and upgrade from previous schema | Migrations apply in order, preserve existing data on upgrade and leave schema and seeds stable on restart. |
| BOOT-02 Migration and runtime roles | Migration role can apply DDL. Runtime role cannot alter schema or edit ledger history once those tables exist. |
| BOOT-03 Compose start with valid and missing configuration | Healthy configuration passes smoke checks. Invalid configuration fails clearly without exposing secrets. |

**Gate.** A clean checkout starts locally and CI runs migration and smoke checks.

## Phase 1 · Ledger core

| Case | Expected result |
|---|---|
| WAL-01 F4, N4 · Seed accounts, then try duplicate wallets, duplicate system accounts and illegal negative balances | Opening state reconciles. Database constraints reject malformed accounts. |
| WAL-02 F4 · Faucet enabled and disabled, below and at cap, concurrent claims and retry | Demo-only credit posts matching treasury debit and wallet credit. Per-account and global caps hold. |
| WAL-03 F5 · Transfer valid integer minor units | Sender and receiver balances, two entries, transaction, daily usage, audit, outbox and replay response commit together. |
| WAL-04 F5 · Zero, negative, fractional or overflowing amount, self-transfer, missing or inactive wallet and insufficient balance | Stable rejection with no money movement, usage, success audit or outbox effects. Check exact-balance transfer succeeds. |
| WAL-05 F5, N3 · Fail after posting and before commit | All writes roll back. The same key can complete once on retry. |
| WAL-06 F6, N3 · Submit 50 concurrent identical requests | One committed transfer, one event and consistent replay responses. |
| WAL-07 F6 · Change amount, destination or operation. Exercise user scope, lost commit response, expiry, response purge and retry after rejection | Changed committed request returns 422. Separate users have independent keys. Matching replay recovers the result within 72 hours and returns 409 afterward. Purging the response preserves deduplication. Rejected requests can be evaluated again. |
| WAL-08 F7 · Test below, at and above limit, midnight in UTC+06:00, and competing requests near the cap | Approved transfers stay within the daily cap. Failed requests use no allowance. Day selection matches the business clock. |
| WAL-09 N3 · Opposite-direction transfers, competing debits and forced lock timeout | No overdraft or duplicate posting. Retry budget is bounded and exhausted retries surface a retriable error. |
| WAL-10 N4 · Generate transfer sequences and inject missing lines, wrong accounts, incorrect amounts and projection drift | Valid sequences preserve each balance and global balance. Each corrupt snapshot yields a mismatch. |

**Gate.** Ledger integration and property suites pass. The concurrency suite passes 20 consecutive runs.

## Phase 2 · Identity and security

| Case | Expected result |
|---|---|
| AUTH-01 F1 · Register and activate, race duplicate registration and OTP verification | Phone and challenge are consumed once. Activation and wallet provisioning commit together. PIN and OTP are stored as hashes. |
| AUTH-02 F1 · Wrong, expired, exhausted and reused OTP | Verification fails with the expected error and no activation. |
| AUTH-03 F2, F3 · Correct PIN, five failures, sixth attempt, expiry, success reset and phone/IP rate limits | Lockout respects the configured clock. Rate-limited requests return 429. |
| AUTH-04 F2 · Rotate, reuse, race refresh requests, lose the response, and log out | One server rotation succeeds. Deliberate reuse commits family revocation. An ambiguous response requires sign-in. Logout disables refresh and issued access tokens expire on schedule. |
| AUTH-05 F2, F9 · Inspect cookie, JWT handling, logs and audit for successful and rejected actions | Refresh cookie uses required attributes. Invalid and expired credentials are rejected. Audit events are attributable. Secrets and full phone numbers are absent from logs. |

**Gate.** Identity state, authorization, audit and concurrency tests pass at their service and HTTP entry points.

## Phase 3 · API completion

| Case | Expected result |
|---|---|
| API-01 F8 · Paginate equal timestamps, insert a newer transaction mid-scroll, and apply filters | Stable cursor ordering without duplicates or skips in the original result set. Filters persist across pages. |
| API-02 F8 · Other user's detail, missing record and invalid cursor | Unauthorized detail returns 403. Other cases match documented errors. |
| API-03 · Exercise each shipped endpoint with valid, invalid and applicable unauthenticated or unauthorized input | Response and Problem Details match OpenAPI. Profile balance and remaining limit reflect committed state. |
| API-04 N9 · Run ArchUnit module and ledger-writer rules | Cross-module repository access and unauthorized writes fail the architecture check. |

**Gate.** HTTP contract and architecture suites pass. Generated OpenAPI matches shipped routes.

## Phase 4 · Wallet PWA

| Case | Expected result |
|---|---|
| UI-01 F15 · Register → verify → fund → send → history → logout | Core journey passes on the Compose stack at desktop and mobile sizes. |
| UI-02 F2, F6 · Expire access in two tabs, lose a transfer response, reload and log out | Coordinated refresh preserves the session. Uncertain transfer retries use the same key. Logout reaches both tabs. Browser fallback requires sign-in. |
| UI-03 F15, N6 · Invalid, loading, empty and error states, keyboard and focus review, bundle and Lighthouse checks | UX provides usable feedback and meets the accessibility and performance targets. |
| UI-04 F15, N8 · Manifest, install, offline shell and browser matrix | App installs on Android and desktop. Offline shell exposes no cached private API data. Record Chromium, Firefox, WebKit and real-device checks for the supported targets. |

**Gate.** Five wallet screens pass the Compose journey in PR CI. Installation and accessibility evidence is recorded.

## Phase 5 · Public demo and recovery

| Case | Expected result |
|---|---|
| OPS-01 N7 · Phone journey on public host, including post-reset onboarding | TLS, headers, OTP, funding, receipts and history work. A new visitor can start after a reset. |
| OPS-02 N7, N4 · Clean-host off-VM backup restore | Restore includes roles and configuration. Smoke and reconciliation pass. Record data loss and recovery time. |
| OPS-03 N1, N3 · Reduced contention benchmark | Report successful throughput, latency, errors and reconciliation before committing to the final tuning work. |

**Gate.** Core milestone passes publicly and the recovery rehearsal is recorded.

## Phase 6 · Notifications

| Case | Expected result |
|---|---|
| EVT-01 F10 · Commit one transfer and reject or roll back another | One notification for the committed event and zero for rejected operations. |
| EVT-02 F10 · Crash between the two relay writes, restart and try competing workers | Atomic rollback and retry yield one stored notification per event. Backlog drains. |
| EVT-03 F10 · Read feed as two users | Each user sees only their own notifications. |

**Gate.** Commit, rollback, relay recovery and isolation cases pass.

## Phase 7 · Loans

| Case | Expected result |
|---|---|
| LOAN-01 F11 · Age, lock, active loan, amount, term and portfolio-cap boundaries | Quotes and eligibility reasons match the product rules. |
| LOAN-02 F11, N5 · Independent schedules for all tenures, month-end, leap year, zero rate and configured rate | Values match to one minor unit. Generated cases preserve nonnegative amounts, sum of principal and exact final balance. |
| LOAN-03 F12, N3 · Same- and different-key disbursements plus multiple borrowers near the cap | One active loan per borrower, portfolio cap holds, and schedule, receivable, wallet credit, audit and outbox commit together. |
| LOAN-04 F13 · Partial, exact, above-due, insufficient-funds, repeated and concurrent repayments | Allocate oldest first, interest before principal within each instalment. Rejections leave schedule and balances unchanged. |
| LOAN-05 F13 · Payoff before first due date, on a due date, with overdue and partly paid interest, after final due date and above confirmed maximum | Count current interest once, credit paid interest, waive later interest, require reconfirmation when necessary, and reconcile closure at zero collectible balance. |
| LOAN-06 F14 · Advance clock across due date, then repay or close | Only unpaid and unwaived amounts are overdue, starting after the UTC+06:00 due date. |
| LOAN-07 F10, F15, N3, N4 · Loan UI journey and mixed transfer/faucet/lending failures and races | User can disburse, repay and pay off. Notifications appear once per committed event. Ledger and schedule reconcile. |

**Gate.** Reference examples, lifecycle and mixed concurrency tests, and the sixth screen pass.

## Phase 8 · Performance

| Case | Expected result |
|---|---|
| PERF-01 N1 · Sustained reference transfer run | ≥ 200 successful committed transfers/s, p95 < 300 ms and < 1% failures including dropped iterations. Reconcile counts with PostgreSQL. |
| PERF-02 N2 · History at ~2M ledger rows with representative filters and cursors | p95 < 150 ms and query plans recorded. |
| PERF-03 N3, N4 · Mixed workload with shared recipients and system accounts | Report contention, throughput, latency, failures and notification lag. Reconcile before and after the run. |

**Gate.** Both performance targets pass on the reference VM and reproducible evidence is published.

## Phase 9 · Release

| Case | Expected result |
|---|---|
| REL-01 N9 · Compare architecture and diagrams against migrations and code | Diagrams and ownership rules match the shipped implementation. |
| REL-02 N10 · Review README, public demo and published docs | The simulation and fake-money disclosure is visible. Setup, recovery and benchmark instructions match the release. |
| REL-03 · Trace each requirement to a test or manual check and run final smoke | Every requirement has evidence recorded against the released revision and environment. |

**Gate.** Release the demo and publish the acceptance evidence.

## First implementation slice

Start with BOOT-01 and BOOT-02. Use two seeded wallets to specify WAL-03 against real PostgreSQL. Next add WAL-05 to prove rollback. Follow with same-key replay, reconciliation and competing debit tests. These slices can each be a small pull request, and the wallet logic can be verified before building the UI.
