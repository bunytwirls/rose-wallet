# Digital Wallet ("MFS App"): Implementation Plan

## Contents

1. Overview
2. Assumptions and constraints
3. Scope
4. Requirements
5. Architecture
6. Technology stack
7. Data model
8. Core flows
9. API specification
10. Security
11. Frontend
12. Test strategy
13. Performance and capacity
14. Repository, CI/CD and delivery process
15. Work breakdown
16. Risks
17. Documentation deliverables
18. Open items and next actions
19. Glossary

---

## 1. Overview

### 1.1 Purpose

This document defines the design, scope, delivery plan and acceptance criteria for a **simulated mobile financial service (MFS) wallet**. The system handles fake money only, uses its own name and branding, and is not affiliated with any company.

### 1.2 Solution summary

- **Backend:** Java 25 LTS and Spring Boot (MVC), built as a modular monolith on PostgreSQL.
- **Core capability:** a double-entry ledger that stays correct under concurrent load, with no double-spending, safe money-request retries and verifiable reconciliation.
- **Second domain:** a mini-loan product (fixed terms, EMI schedule, disbursement, repayment) built on the same ledger.
- **Frontend:** a React and TypeScript progressive web app (PWA) with a minimalist baby-pink design, usable on desktop and mobile.

### 1.3 Success criteria

The project is complete when:

- every functional requirement in §4.1 passes its acceptance check;
- every non-functional target in §4.2 is met and measured;
- the reconciliation query (§8.5) reports zero mismatches after the full test suite and after load testing;
- the system runs from a single `docker compose up` and is publicly deployed;
- the architecture decision records (§17) and supporting documents are published.

---

## 2. Assumptions and constraints

| Area | Assumption / constraint |
|---|---|
| Money | Simulated only. One demo currency (credits), stored as integer minor units |
| Deployment | One application instance on one Linux VM (2 vCPU, 4 GB RAM) |
| Time zone | Business days and daily limits use UTC+06:00 |
| Hosting | The VM serves the app and API from one origin. Documentation can be hosted separately |
| External systems | None. OTP delivery and money sources are mocked |
| Rate limiting | In-memory, which is valid only while there is a single application instance |

---

## 3. Scope

### 3.1 In scope

- Identity and security: registration with mock OTP, PIN login, lockout, rate limiting, token rotation, audit log.
- Wallet: double-entry ledger, system accounts, transfers, idempotency, daily limits, demo faucet, transaction history.
- Notifications: transactional outbox feeding an in-app notification feed.
- Mini-loan: eligibility, quote, disbursement, EMI schedule, repayment, early payoff, overdue display.
- Reconciliation, load testing and performance evidence.
- PWA frontend, deployment and documentation.

### 3.2 Designed but deferred

These are documented in `docs/future-work.md` and are not implemented:

- Mobile top-up against an unreliable mock operator (state machine and reconciliation).
- A message broker (RabbitMQ) behind the outbox.
- Full lending: credit scoring, auto-debit, late fees, write-offs.
- Redis for shared rate limits across multiple instances.
- Observability dashboards (Prometheus and Grafana).
- New-device OTP verification.
- Ledger and transaction partitioning and archival, subject to measured need.
- User data analytics, a tentative stage in the original brief.

### 3.3 Out of scope

Real money and KYC, microservices, sharding, native mobile apps, multi-currency.

### 3.4 Scope control

Nothing in §3.2 is started until the Loans milestone (§15.2) is complete. New ideas are added to `docs/future-work.md` first.

---

## 4. Requirements

### 4.1 Functional requirements

| ID | Feature | Phase | Acceptance check |
|---|---|---|---|
| F1 | Registration with mock OTP | 2 | Phone number is unique; PIN and OTP are stored only as hashes |
| F2 | Login, refresh-token rotation, logout | 2 | Tokens are never stored in localStorage; refresh cookie is httpOnly, Secure, SameSite=Strict; reusing a rotated refresh token revokes its token family |
| F3 | PIN lockout and rate limits | 2 | The 6th consecutive failed attempt is blocked; rate-limited requests return 429 |
| F4 | Wallet, system accounts, demo faucet | 1 | Σ of all balances = 0; faucet is disabled outside the demo profile |
| F5 | Send money | 1 | Each transfer writes exactly 2 ledger entries; the operation is atomic |
| F6 | Idempotency | 1 | 50 concurrent duplicates produce one committed effect. A committed key with a changed operation or body returns 422. An expired committed key cannot post again |
| F7 | Daily limits | 1 | Never exceeded under concurrent requests |
| F8 | Transaction history and detail | 3 | Keyset pagination and filters; other users' transactions return 403 |
| F9 | Audit log | 2 | Sensitive actions are recorded; no secrets appear in logs |
| F10 | Notifications via outbox | 6 | Every committed transfer or loan event produces exactly one notification |
| F11 | Loan eligibility and quote | 7 | Eligibility reasons are returned; quotes match reference schedules |
| F12 | Loan disbursement | 7 | Concurrent requests produce one loan; the lending cap is never exceeded; ledger posts D LOAN_RECEIVABLE / C USER |
| F13 | Loan repayment and early payoff | 7 | Interest is allocated before principal, oldest instalment first; payoff includes overdue interest; the loan closes at zero outstanding |
| F14 | Overdue display | 7 | Time-controlled tests show overdue instalments correctly |
| F15 | PWA | 4, 7 | Five wallet screens pass the Core journey. The sixth screen passes the Loans journey. Installation is checked on Android and desktop |

### 4.2 Non-functional requirements

| ID | Category | Target | Verified by |
|---|---|---|---|
| N1 | Performance | Transfer p95 < 300 ms at ≥ 200 successful committed transfers/s on the reference VM using §13.1 | k6 |
| N2 | Performance | History query p95 < 150 ms with ~2M ledger rows | k6, `EXPLAIN ANALYZE` |
| N3 | Correctness | Zero lost or duplicated money movements under retries and concurrency | Concurrency tests |
| N4 | Correctness | Zero mismatches in each consistent committed snapshot checked | Reconciliation query |
| N5 | Accuracy | Loan schedules match exactly at minor-unit precision | Golden-value tests |
| N6 | Frontend | Lighthouse mobile ≥ 95; initial JS ≤ 150 KB gzipped; WCAG AA | Lighthouse, manual review |
| N7 | Operability | One-command start, off-host backup and verified clean-host restore | Docker Compose, runbook |
| N8 | Compatibility | Works on Windows, Linux, macOS, Android and iOS browsers | Playwright desktop and mobile viewports |
| N9 | Maintainability | Module boundaries enforced; one small ER diagram per module | ArchUnit, `architecture.md` |
| N10 | Transparency | Documentation states that the system is a simulation with fake money, not a hardened production system | README review |

---

## 5. Architecture

### 5.1 System context

```
Browser / installed PWA
   │  https://<host>          (single origin)
   ▼
Caddy ── /        → static PWA files
      └─ /api/*   → Spring Boot modular monolith
                       identity │ wallet │ lending │ notification │ shared
                       ▼
                   PostgreSQL  (ledger, outbox, notifications)

Documentation site → README, architecture, decisions and results
```

### 5.2 Modules

| Module | Responsibility |
|---|---|
| `identity` | Users, PIN, OTP, tokens, lockout, audit log |
| `wallet` | Accounts, ledger, transfers, limits, idempotency, reconciliation |
| `lending` | Loan eligibility, quotes, disbursement, schedules, repayment |
| `notification` | Outbox relay and in-app notification feed |
| `shared` | `Money` type, error model, clock, correlation ID |

Modules are Java packages. A module may call another only through its public service interface, never through its repositories. ArchUnit enforces this in CI.

### 5.3 Hosting

- Caddy terminates TLS (automatic certificates), serves the PWA and reverse-proxies `/api`, all on one origin. This requires a host name: a low-cost domain or a dynamic-DNS subdomain.
- A single origin allows a `SameSite=Strict` refresh cookie and removes the need for CORS.
- The PWA and API share an origin so the refresh cookie stays same-site.

### 5.4 Key design decisions

| Decision | Rationale | Record |
|---|---|---|
| Modular monolith with enforced boundaries | One deployable; boundaries are verified, not assumed | ADR 0001 |
| Pessimistic locking with one global lock order | Transfers are short; optimistic retries degrade under contention; a shared order reduces deadlock risk | ADR 0002 |
| Idempotency keys stored in PostgreSQL | Atomic posting and durable deduplication with bounded response replay | ADR 0003 |
| Indexed, unpartitioned ledger | Measure growth and query performance before introducing partition operations | ADR 0004 |
| Cash-basis loan accounting on the shared ledger | Interest is recognised when paid; reuses ledger, locking and reconciliation | ADR 0005 |
| Single-origin hosting | Same-site cookies, no CORS, simpler deployment | ADR 0006 |
| Outbox feeding an in-app table instead of a broker | Reliable event pattern without extra infrastructure; adding a broker changes only the relay | §8.3 |
| OTP at registration only | Keeps the authentication surface small; new-device verification is deferred | §3.2 |

ADR 0001 also records the alternatives considered and rejected: WebFlux, Kafka and RabbitMQ, microservices, and Redis.

---

## 6. Technology stack

Each component is included only where its absence would compromise correctness, security or operability.

| Component | Purpose |
|---|---|
| Java 25 LTS, Spring Boot MVC | Application framework; Spring Security; virtual threads for concurrency without reactive complexity |
| PostgreSQL 17+ | System of record. ACID transactions, row locks and constraints protect money integrity independently of application code |
| Flyway | Versioned, reviewable schema migrations |
| HikariCP | Connection pooling. The pool size, not the thread count, is the effective concurrency limit |
| Bucket4j (in-memory) | Rate limiting for login, OTP and transfers to prevent PIN brute-forcing |
| React, TypeScript, Vite, vite-plugin-pwa | Single installable UI for all devices; the service worker caches the app shell only |
| Caddy | TLS termination, static file serving and reverse proxy |
| Docker Compose | One-command local and server deployment |
| CI workflows | Continuous integration and documentation publishing |
| JUnit 5, Testcontainers, jqwik, ArchUnit | Tests against real PostgreSQL, property-based invariant tests, architecture rules |
| springdoc-openapi | Generated OpenAPI specification and Swagger UI |
| k6 | Load testing against the performance targets |

**Excluded:** RabbitMQ, Redis, Kafka, WebFlux, Spring Cloud, Spring Batch, Elasticsearch, Prometheus and Grafana (Spring Actuator and structured JSON logs are sufficient), heavyweight UI component libraries.

---

## 7. Data model

### 7.1 Tables (13)

| Module | Table | Key columns and constraints |
|---|---|---|
| identity | `users` | `phone` unique, `pin_hash`, `failed_attempts`, `locked_until`, `status` |
| identity | `otp_codes` | `code_hash`, `expires_at`, `attempts` |
| identity | `refresh_tokens` | `token_hash` unique, `family_id` referencing the retained root token, `expires_at`, `revoked_at`, `replaced_by`. The root holds family expiry and revocation state |
| identity | `audit_log` | `actor_id`, `action`, `metadata` (jsonb), `created_at` |
| wallet | `accounts` | `type`, `balance` (cached projection of the ledger), `status` |
| wallet | `transactions` | UUIDv7 `id`, `type`, `status`, `amount`, from/to accounts, `created_at`; loan operations also record the loan ID and principal/interest split for reconciliation |
| wallet | `ledger_entries` | Immutable debit/credit lines indexed by transaction and account history |
| wallet | `daily_usage` | Primary key `(account_id, day)`; day in UTC+06:00 |
| wallet | `idempotency_keys` | Primary key `(user_id, idem_key)`, `request_hash`, completion timestamp, stored response and durable committed-key record |
| notification | `outbox_events` | `event_id` unique, `event_type`, `payload`, `published_at` |
| notification | `notifications` | `user_id`, `event_id` unique, `type`, `body`, `read_at` |
| lending | `loans` | `principal`, `outstanding_principal`, `rate_bps`, `tenure_months`, `status`; one active loan per user |
| lending | `loan_installments` | Primary key `(loan_id, seq)`, due and paid amounts, waived interest, bounded amount checks |

One ER diagram is produced per module (`architecture.md`).

### 7.2 System accounts and invariants

| Account | Role | May go negative |
|---|---|---|
| TREASURY | Source of simulated money; funds the faucet | Yes |
| LOAN_RECEIVABLE | Principal owed on loans (balance = −outstanding principal) | Yes |
| INTEREST_INCOME | Interest collected | No |

All balances use the convention balance = Σ credits − Σ debits. The global invariant is **Σ of all account balances = 0**.

### 7.3 Key DDL

```sql
CREATE TABLE accounts (
  id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  user_id     BIGINT REFERENCES users(id),
  type        TEXT   NOT NULL CHECK (type IN ('USER','TREASURY','LOAN_RECEIVABLE','INTEREST_INCOME')),
  balance     BIGINT NOT NULL DEFAULT 0,
  status      TEXT   NOT NULL DEFAULT 'ACTIVE',
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  CHECK (balance >= 0 OR type IN ('TREASURY','LOAN_RECEIVABLE')),
  CHECK ((type = 'USER') = (user_id IS NOT NULL))
);
CREATE UNIQUE INDEX one_wallet_per_user ON accounts (user_id) WHERE type = 'USER';
CREATE UNIQUE INDEX one_account_per_system_type ON accounts (type) WHERE type <> 'USER';

CREATE TABLE ledger_entries (
  id              BIGINT GENERATED ALWAYS AS IDENTITY,
  transaction_id  UUID   NOT NULL REFERENCES transactions(id),
  account_id      BIGINT NOT NULL REFERENCES accounts(id),
  direction       CHAR(1) NOT NULL CHECK (direction IN ('D','C')),
  amount          BIGINT NOT NULL CHECK (amount > 0),
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (id)
);
CREATE INDEX ON ledger_entries (transaction_id);
CREATE INDEX ON ledger_entries (account_id, created_at DESC, id DESC);   -- history and keyset pagination

CREATE TABLE idempotency_keys (
  user_id        BIGINT NOT NULL,
  idem_key       UUID   NOT NULL,
  request_hash   BYTEA  NOT NULL,
  response_code  INT,
  response_body  JSONB,
  completed_at   TIMESTAMPTZ,
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (user_id, idem_key)
);

CREATE TABLE outbox_events (
  id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  event_id      UUID  NOT NULL UNIQUE,        -- consumer deduplication key
  event_type    TEXT  NOT NULL,
  payload       JSONB NOT NULL,
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  published_at  TIMESTAMPTZ
);
CREATE INDEX outbox_unpublished ON outbox_events (id) WHERE published_at IS NULL;

CREATE TABLE loans (
  id                     UUID   PRIMARY KEY,
  user_id                BIGINT NOT NULL REFERENCES users(id),
  principal              BIGINT NOT NULL CHECK (principal > 0),
  outstanding_principal  BIGINT NOT NULL CHECK (outstanding_principal >= 0),
  rate_bps               INT    NOT NULL CHECK (rate_bps >= 0),
  tenure_months          INT    NOT NULL CHECK (tenure_months IN (3, 6, 12)),
  status                 TEXT   NOT NULL CHECK (status IN ('ACTIVE','CLOSED')),
  disbursed_at           TIMESTAMPTZ NOT NULL,
  closed_at              TIMESTAMPTZ
);
CREATE UNIQUE INDEX one_active_loan ON loans (user_id) WHERE status = 'ACTIVE';

CREATE TABLE loan_installments (
  loan_id         UUID   NOT NULL REFERENCES loans(id),
  seq             INT    NOT NULL,
  due_date        DATE   NOT NULL,
  principal_due   BIGINT NOT NULL,
  interest_due    BIGINT NOT NULL,
  principal_paid  BIGINT NOT NULL DEFAULT 0,
  interest_paid   BIGINT NOT NULL DEFAULT 0,
  interest_waived BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (loan_id, seq),
  CHECK (principal_paid BETWEEN 0 AND principal_due),
  CHECK (interest_paid BETWEEN 0 AND interest_due),
  CHECK (interest_waived BETWEEN 0 AND interest_due - interest_paid)
);
```

### 7.4 Data lifecycle

- Start with indexed, unpartitioned ledger and transaction tables. Review measured query plans, growth and maintenance costs in ADR 0004. Before adopting partitioning, assign creation ownership, alert before partitions expire, and define archival and reconciliation across retained history.
- Retain committed idempotency keys and fingerprints for the lifetime of the demo dataset. Clear stored response payloads after 72 hours from completion while preserving each committed-key record.
- Delete published outbox rows after 7 days and expired OTPs after their verification window. Retain rotated refresh token hashes through the family's absolute expiry so reuse remains detectable.

### 7.5 Database roles

- **Owner role:** used by Flyway for migrations.
- **Application role:** INSERT and SELECT only on `ledger_entries` (no UPDATE or DELETE), so ledger immutability is enforced by the database.
- No superuser access at runtime.

---

## 8. Core flows

### 8.1 Concurrency control

Money flows use READ COMMITTED and take locks in this order:

1. Claim the idempotency key, where applicable.
2. Lock user rows whose lifecycle or eligibility the flow depends on, in ascending ID, using `FOR NO KEY UPDATE`. Loan creation and repayment both lock the borrower row. Account or identity status changes take the affected user lock before any account lock.
3. Lock the existing loan row, where applicable. Access its instalments for updates only while holding that lock. Loan creation checks eligibility and active-loan status with the borrower lock held.
4. Lock wallet and system accounts in ascending ID through `AccountLocker`. Daily usage updates follow the sending account lock.
5. Write dependent rows and complete the key. Document foreign-key, uniqueness and status-update interactions in ADR 0002.

The ledger writer owns journal writes and balance updates. It validates the posting shape for the transaction type and writes the transaction, entries and balances atomically. ArchUnit enforces ownership. Bound lock waits and retry the whole transaction with the same key up to twice with jitter outside the transaction on deadlock or lock timeout. Return a retriable error if those attempts fail. Measure system-account contention in a mixed workload.

### 8.2 Send money

All steps run in one database transaction at READ COMMITTED with explicit locks.

1. Validate the request and require `Idempotency-Key`. Fingerprint the operation, target resource and canonical business payload. Exclude credentials from the fingerprint.
2. `INSERT … ON CONFLICT DO NOTHING` into `idempotency_keys`. If the key already exists:
   - Read the committed key in a separate statement after a conflicting insert.
   - Different fingerprint: return **422** (`IDEMPOTENCY_KEY_REUSED`).
   - Matching fingerprint within 72 hours of completion: replay the stored result.
   - Matching fingerprint after 72 hours: return **409** (`IDEMPOTENCY_RESULT_EXPIRED`) and direct the client to history.
3. Acquire the applicable locks in §8.1. Reject self-transfers.
4. Check account status, sufficient balance and the daily limit (`daily_usage`). The limit is checked inside the lock so that parallel transfers cannot both pass.
5. Write the `transactions` row, two ledger entries, both balance updates, the `daily_usage` upsert, an `outbox_events` row, the audit row, and the stored response in `idempotency_keys`.
6. Commit.

**Idempotency semantics:** only committed effects bind a key. A rejection rolls back its claim and can be evaluated again. Apply this contract to transfers, faucet credits, disbursements and repayments. The client retains the key and non-secret operation details across reloads until the outcome is known. After an ambiguous response, retry with the same key. After expiry, check history before starting a new operation.

### 8.3 Outbox and notifications

The relay wakes within one second and drains batches until the queue is empty or a configurable work budget is reached. It commits each batch separately and reschedules immediately when the budget is reached with work pending:

1. `SELECT … FROM outbox_events WHERE published_at IS NULL ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED`.
2. In the same transaction, insert into `notifications` and set `published_at`.

Both writes share one transaction. The unique `notifications.event_id` ensures one stored notification per event. Check backlog age and drain time in the mixed benchmark. A future external broker would use at-least-once delivery with consumer deduplication.

The outbox decouples money flows from event consumers: adding a broker or another consumer does not change transfer or loan code.

### 8.4 Mini-loan

**Product** (configured in `application.yml`):

| Parameter | Value |
|---|---|
| Amount | 1,000 credits – 10,000 credits |
| Tenure | 3, 6 or 12 months |
| Interest | 24% per year, reducing balance |
| Fees | None |
| Portfolio cap | `lending.max_outstanding` |

**Eligibility** (rule-based; the endpoint returns the reasons):
- account age ≥ 7 days (configurable for the demo profile);
- account is not locked;
- no active loan;
- the portfolio cap would not be exceeded.

**Disbursement** (one transaction, `Idempotency-Key`, PIN confirmation):
1. Claim the key, lock the borrower row, recheck eligibility and active-loan status, then lock LOAN_RECEIVABLE and the wallet in account ID order.
2. Check `−LOAN_RECEIVABLE.balance + amount ≤ lending.max_outstanding` while holding the lock.
3. Post **D LOAN_RECEIVABLE / C USER** for the principal.
4. Insert the loan, all instalments, an outbox event and an audit row. If transaction metadata references the loan by foreign key, insert the loan before posting within the same database transaction.

The `one_active_loan` unique index is the database-level safeguard against duplicate loans.

**Schedule (reducing-balance EMI):**
- r = `rate_bps` / 10,000 / 12; EMI = P·r·(1+r)ⁿ / ((1+r)ⁿ − 1), computed in `BigDecimal` and rounded HALF_UP to minor units.
- For each month: interest = round(outstanding × r); principal = EMI − interest.
- The final instalment takes the remaining principal, so Σ principal = P exactly. For a zero rate, use principal divided by tenure as the unrounded EMI.
- Due dates fall on the disbursement day of each month, clamped to the last day of shorter months.

**Repayment** (one transaction, `Idempotency-Key`, PIN confirmation):
1. Claim the key and lock the borrower, loan and affected accounts in §8.1 order. Compute limits from the locked state and the UTC+06:00 business date.
2. For an amount payment, accept partial payments up to the unpaid amount on scheduled instalments due through today. Allocate oldest first and interest before principal within each instalment. Reject larger amounts with the balance currently payable and offer the payoff action.
3. Post one debit to USER for the amount charged and credits to INTEREST_INCOME and LOAN_RECEIVABLE for the nonzero components. Update the schedule and outstanding principal atomically. Close when all principal and collectible interest are settled.

**Early payoff:** charge all outstanding principal plus unpaid interest on instalments due through today and unpaid interest for the current period. On a due date, that instalment is the current period and its interest counts once. Between due dates, the next instalment is the current period. After the last due date, only unpaid scheduled interest remains. Credit interest already paid. Show the quote and require the confirmed maximum with `PAYOFF`. If the locked amount exceeds it, require reconfirmation. Apply principal across remaining instalments, record later interest as waived and close with no collectible balance.

**Worked acceptance cases:** with 10,000 minor units outstanding principal, 300 minor units overdue interest and 150 minor units current interest remaining after a partial payment, payoff is 10,450 minor units. The same amounts on the current instalment's due date still yield 10,450 minor units. Reference schedules cover short-month clamping and the return to the original day in longer months.

**Overdue status:** derived at read time. An instalment is overdue when its due date has passed and its unpaid principal or unwaived unpaid interest is positive. There is no daily batch job and no late fee.

**Time handling:** all lending logic uses an injected `java.time.Clock`, which allows tests to simulate the full loan lifecycle.

**Demo data:** the demo profile seeds a user whose loan was disbursed two months earlier with one missed instalment, so the overdue state and payoff flow can be demonstrated without a time-changing endpoint.

### 8.5 Reconciliation

Reconciliation runs in a consistent database snapshot after the test suite and before and after each benchmark. It checks:

- per transaction: start from transactions and left-join entries to catch missing postings. Verify expected entry counts, account IDs, directions and amounts by transaction type, plus Σ debits = Σ credits;
- per account: cached balance = ledger balance;
- globally: Σ balances = 0;
- lending: −`LOAN_RECEIVABLE.balance` = Σ `loans.outstanding_principal`. Match each loan to its principal postings and unpaid scheduled principal. Verify closed loans have zero collectible balance.

The expected result is zero mismatches.

### 8.6 Failure modes

| Scenario | Behaviour |
|---|---|
| Database connection lost | The client retries with the same key to recover a committed result or execute a rolled-back request |
| Duplicate or concurrent identical request | Replay within 72 hours, then report an expired result. A committed key cannot post again |
| Application crash after commit, before the response | The retry returns the stored response |
| Relay crash | Unpublished events remain and are processed on the next run; `event_id` prevents duplicates |
| Concurrent disbursements for one user | Lock order and the `one_active_loan` index produce exactly one loan |
| Concurrent repayments on one loan | Borrower and loan locks serialize allocation. Amount constraints enforce bounds on payments and waivers |

The full table is maintained in `docs/failure-modes.md`.

---

## 9. API specification

| Method | Path | Notes |
|---|---|---|
| POST | `/api/v1/auth/register` | Phone, name, PIN; issues a mock OTP |
| POST | `/api/v1/auth/otp/verify` | Activates the account |
| POST | `/api/v1/auth/login` | Phone and PIN; returns an access token and sets the refresh cookie |
| POST | `/api/v1/auth/refresh` | Rotates the refresh token |
| POST | `/api/v1/auth/logout` | Revokes the refresh token family |
| GET | `/api/v1/me` | Profile, balance, daily limit used and remaining |
| POST | `/api/v1/dev/faucet` | Demo profile only, rate-limited, `Idempotency-Key` required |
| POST | `/api/v1/transfers` | `Idempotency-Key` required |
| GET | `/api/v1/transactions?cursor=&type=&from=&to=` | Keyset pagination |
| GET | `/api/v1/transactions/{id}` | Caller's own transactions only |
| GET | `/api/v1/notifications` | In-app notification feed |
| GET | `/api/v1/loans/eligibility` | Eligibility, maximum amount, reasons |
| POST | `/api/v1/loans/quote` | Amount and tenure → EMI and full schedule |
| POST | `/api/v1/loans` | `Idempotency-Key`, PIN; disburses the loan |
| GET | `/api/v1/loans/{id}` | Status, schedule, overdue flags, payoff amount |
| POST | `/api/v1/loans/{id}/payments` | `Idempotency-Key`, PIN confirmation, and an amount or `"PAYOFF"` with confirmed maximum charge |

Errors follow RFC 9457 (Problem Details) with a stable `code` field, for example `INSUFFICIENT_FUNDS`, `DAILY_LIMIT_EXCEEDED`, `IDEMPOTENCY_KEY_REUSED` and `LOAN_NOT_ELIGIBLE`. The OpenAPI specification is generated by springdoc and published with the documentation.

---

## 10. Security

| Area | Control |
|---|---|
| PIN | Argon2id hashing; lockout after 5 failures with increasing back-off; rate limits per phone and per IP |
| OTP | Mock 6-digit code at registration; stored hashed; 5-minute expiry; 3 attempts |
| Access token | JWT, 15-minute lifetime, held in memory on the client |
| Refresh token | Opaque, stored hashed, rotated on every use. Each token belongs to a family; presenting a rotated token revokes the whole family |
| Refresh cookie | httpOnly, Secure, SameSite=Strict; tokens are never stored in localStorage |
| Database | Least-privilege application role; immutable ledger; no runtime superuser; parameterised queries only |
| Money | BIGINT minor units wrapped in a `Money` value object; no floating-point arithmetic |
| Transport | TLS via Caddy; HSTS, CSP, X-Content-Type-Options and Referrer-Policy headers |
| Input and errors | Bean Validation on all input; Problem Details responses without internal detail |
| Logging | PINs, OTPs, tokens and full phone numbers are never logged; phone numbers are masked |
| Secrets | Environment variables only; gitleaks in CI; repository history checked before publication |
| Dependencies | Automated dependency update checks |
| Audit | Append-only records for login, failed PIN, transfer, loan disbursement and repayment |

The PWA serializes refresh requests across tabs using an origin-wide lock and shares one in-flight refresh within each tab. Where cross-tab locking is unavailable, require sign-in when the access token expires. The server locks the family's root row for rotation, reuse checks and logout. Commit revocation before reporting token reuse. If a refresh response is ambiguous, require sign-in again. Logout clears the cookie and local access token, broadcasts logout to other tabs and revokes the refresh family. Already issued access tokens expire within 15 minutes.

The threat model, including why hashing alone cannot protect a short PIN, is documented in `docs/threat-model.md`.

---

## 11. Frontend

### 11.1 Visual design

The visual design uses rounded cards, pill buttons, generous white space and dark plum primary buttons.

| Token | Value | Use |
|---|---|---|
| `--bg` | `#FFF7FA` | Page background |
| `--surface` | `#FFFFFF` | Cards |
| `--pink-100` | `#FCE4EC` | Soft fills, balance card |
| `--pink-500` | `#EC7FA9` | Accents and icons only; never body text |
| `--plum-900` | `#3D1F2E` | Text; primary buttons with white text |
| `--plum-600` | `#6B4A58` | Secondary text |
| Font | `system-ui` stack | No web-font download |
| Numbers | `tabular-nums`, `Intl.NumberFormat` (demo credits) | Aligned amounts |

### 11.2 Screens

| # | Screen | Contents |
|---|---|---|
| 1 | Login / PIN | Phone, PIN pad, OTP step |
| 2 | Home | Balance (hidden until tapped), actions (Send, Add money, Loans, History), last 5 transactions, notifications |
| 3 | Send | Recipient → amount → review → PIN → result. Generate a key for each confirmed operation and retain it through ambiguous failures (§8.2) |
| 4 | History | Filter chips, infinite scroll, skeleton rows |
| 5 | Loans | Eligibility, amount and tenure selection with live EMI preview, PIN confirmation; for an active loan: progress, schedule, overdue indicators, pay and payoff actions |
| 6 | Profile | Daily limit usage, logout |

### 11.3 Standards

- Mobile-first layout; centred layout at ≥ 1024 px.
- WCAG AA contrast, 44 px minimum touch targets, visible focus indicators.
- Initial JavaScript ≤ 150 KB gzipped; Lighthouse mobile ≥ 95, checked before each release.
- CSS Modules with CSS variables; a single typed API client over `fetch`.
- The service worker caches the application shell only, never balances or transactions.

---

## 12. Test strategy

See the [staged test plan](staged-test-plan.md) for concrete cases, requirement traceability and phase exit gates.

| Level | Tooling | Coverage |
|---|---|---|
| Unit | JUnit 5, AssertJ | `Money`, limit rules, PIN lockout, loan allocation order |
| Property-based | jqwik | Random transfer sequences keep Σ balances = 0 and no user balance negative; for any principal, rate and tenure, Σ principal = P and final outstanding = 0 |
| Golden values | Parameterised JUnit | EMI schedules match an independently computed reference at minor-unit precision |
| Integration | Testcontainers (PostgreSQL) | Migrations, schema constraints, reconciliation fixtures with missing or wrong postings, and append-only ledger permissions |
| Concurrency | `ExecutorService`, `CountDownLatch` | 500 bidirectional transfers without deadlock; 200 parallel debits without overdraft; 50 duplicate keys produce one transfer; lost-response replay, changed payload, expiry and rejection rollback; daily limit never exceeded; parallel loan requests produce one loan; lending cap never exceeded; mixed workload (transfers, faucet, disbursements, repayments) without deadlock and with zero mismatches |
| Lifecycle | Injected `Clock` | Disbursement → missed instalment → repayment → closure; early payoff, including with an overdue instalment; ledger reconciles at every step |
| Security | Spring Security Test, MockMvc | 401/403 matrix, lockout, concurrent browser refresh, ambiguous rotation, reuse revocation, logout and access-token expiry, 429 rate limits, no secrets in logs |
| Architecture | ArchUnit | Module boundaries; balance updates restricted to the ledger writer |
| Frontend | Vitest, Playwright (desktop and mobile viewports) | Forms and formatting; end-to-end: register → faucet → send → history, and loan → repayment |
| Load | k6 | N1 and N2, followed by the reconciliation query |

**Quality gates:** CI blocks merges when the concurrency or property suites fail. JaCoCo coverage is reported but not used as a gate. The concurrency suite must pass 20 consecutive runs before Phase 1 closes.

---

## 13. Performance and capacity

### 13.1 Test method

- Seed approximately 2 million ledger rows across realistic accounts and time ranges. Generate matching transactions and opening postings, derive cached balances and reconcile before testing.
- Run k6 from a separate load generator against the reference VM. After a 2-minute warm-up, sustain the transfer workload for 10 minutes. Use distinct keys, funded wallets, sufficient limits and a realistic sender and recipient distribution. N1 requires at least 200 successful committed transfers/s, successful-request p95 below 300 ms and a failure rate below 1%, including rejections, timeouts and dropped iterations. Confirm committed counts against the database.
- Run history separately on the seeded dataset and publish `EXPLAIN (ANALYZE, BUFFERS)` for representative filters and cursor depths. Run a separate mixed scenario with shared recipients, faucet and loan accounts. Report its throughput, latency and errors separately.
- Run a reduced contention benchmark at Core. Repeat full scenarios in Phase 8 and reconcile after each run. Publish workload, dataset, hardware, throughput, p95, errors and reconciliation results in the README.

### 13.2 Capacity model (illustrative)

- 10 million transfers per day ≈ 115 TPS on average, with peaks of 5–10×.
- ≈ 20 million ledger rows per day, or about 7 billion per year. This illustrative scale is outside the reference benchmark. Report demonstrated capacity with the measured workload and dataset.

### 13.3 Scaling path (documented, not built)

1. Indexes, query tuning, connection pooling.
2. Partitioning and archiving.
3. Read replicas for history and reporting.
4. Vertical scaling.
5. PgBouncer for many application instances.
6. Sharding by account, with sagas for cross-shard transfers.

---

## 14. Repository, CI/CD and delivery process

### 14.1 Repository layout

```
/backend     Spring Boot application (modules as packages)
/frontend    React + TypeScript PWA
/infra       docker-compose.yml, Caddyfile, roles.sql, .env.example, backup script
/loadtest    k6 scripts and seed SQL
/docs        requirements.md, architecture.md, threat-model.md, failure-modes.md,
             lending.md, runbook.md, future-work.md, adr/
README.md    Overview, one-command run, results, screenshots, disclaimer
```

### 14.2 Continuous integration

| Trigger | Jobs |
|---|---|
| Pull request | Backend build and tests (Testcontainers); frontend lint, type check, Vitest and build; gitleaks; Core Compose smoke test once the journey is available |
| Merge to main | Playwright end-to-end tests against the Compose stack; publish `/docs` to the documentation site |
| Dependency updates | Review and test proposed updates |

### 14.3 Deployment

Releases are deployed manually to the VM with a documented script (`docker compose pull && docker compose up -d`) followed by a smoke test. The public demo uses synthetic identities and fake balances. The registration screen displays the mock OTP for its own short-lived demo challenge. The faucet supplies starter funds within per-account and overall demo limits. Document onboarding, reset announcements and how to re-register and fund a wallet after a reset.

Run `pg_dump` backups and retain copies outside the VM. Rehearse recovery onto a clean instance, including roles and configuration. Run the Core journey and reconciliation on the restored database and record recovery time and data loss.

### 14.4 Work management

- Project board with columns Backlog → Ready → In progress → Done.
- One milestone per phase; every issue has acceptance criteria.
- All changes go through pull requests with passing CI; commits follow Conventional Commits.

---

## 15. Work breakdown

### 15.1 Phases

| Phase | Deliverables | Exit criteria |
|---|---|---|
| 0. Foundations | Repository, project board, Compose with PostgreSQL roles, Flyway, foundational users table, CI skeleton, `requirements.md`, ADR 0001 | `docker compose up` works; CI green |
| 1. Ledger core | Indexed wallet schema, prerequisite audit and outbox tables, `Money`, `AccountLocker`, transfer service, idempotency, daily limits, faucet, reconciliation query; unit, property and concurrency tests; ADRs 0002–0004 | Concurrency suite passes 20 consecutive runs |
| 2. Identity and security | Registration and OTP, PIN, lockout, rate limits, JWT and refresh rotation with reuse detection, identity audit events, security headers, log masking; security tests; `threat-model.md` | Security test suite green |
| 3. API completion | History with keyset pagination, transaction detail, `/me`, Problem Details, OpenAPI, ArchUnit rules | API fully usable from Swagger UI |
| 4. Frontend | Design tokens, five non-loan screens, authentication flow, PWA, Vitest, first Playwright flow | Installable on Android and desktop; Lighthouse ≥ 95 |
| 5. Deployment | VM, Caddy with TLS, off-VM backups, `runbook.md`, docs site, ADR 0006, early contention benchmark | **Core milestone:** public phone journey passes from registration through funding, transfer and history. Restore rehearsal meets N7 |
| 6. Outbox | Relay for the existing outbox, notifications feed, notification UI | Exactly one notification per committed event |
| 7. Mini-loan | Lending schema, EMI generator with golden and property tests, eligibility, quote, disbursement, repayment, payoff, overdue display, Loans screen, lifecycle and concurrency tests, demo seed, `lending.md`, ADR 0005 | Reference schedules and payoff cases pass. Loan UI journey passes. Reconciliation reports zero mismatches |
| 8. Performance | Data seeding, `EXPLAIN ANALYZE` evidence, k6 runs, post-load reconciliation | N1 and N2 pass, benchmarks reconcile, and results are published |
| 9. Finalisation | Architecture diagram, ER diagrams, `failure-modes.md`, `future-work.md`, screenshots and a demo video | **Loans milestone:** all success criteria in §1.3 met |

### 15.2 Milestones

| Milestone | Phases | Outcome |
|---|---|---|
| Core | 0–5 | Deployed wallet with ledger, security, history and PWA |
| Loans | 6–9 | Notifications, mini-loan, performance evidence and complete documentation |

---

## 16. Risks

| Risk | Likelihood | Impact | Mitigation |
|---|---|---|---|
| Scope creep | Medium | High | Scope control rule (§3.4); new ideas recorded in `future-work.md` first |
| Concurrency defects discovered late | Medium | High | Ledger and concurrency tests are delivered first (Phase 1) |
| Deadlocks between money flows | Low | High | Documented lock protocol, bounded retries and mixed-workload concurrency tests |
| Loan rounding or month-end defects | Medium | Medium | Golden-value and property tests written before the endpoints |
| Scope grows | High | Medium | Keep the core wallet independently deployable |
| Demo environment unavailable | Medium | Low | Demo video and screenshots in the README |
| Branding resembles an existing MFS provider | Low | Medium | Own name and logo, pastel palette, explicit disclaimer |
| Pink palette fails accessibility | Low | Medium | Plum text on light backgrounds; AA contrast checks |

---

## 17. Documentation deliverables

| Document | Content | Phase |
|---|---|---|
| `requirements.md` | Functional and non-functional requirements (§4) | 0 |
| `architecture.md` | System diagram, module boundaries, ER diagrams | 0, 9 |
| `threat-model.md` | Assets, threats, controls, PIN entropy limits | 2 |
| `lending.md` | Loan accounting, EMI maths, allocation rules, payoff policy | 7 |
| `failure-modes.md` | Failure scenarios and system behaviour | 9 |
| `runbook.md` | Deployment, backup and restore procedures | 5 |
| `future-work.md` | Deferred designs (§3.2) | 9 |
| ADR 0001 | Modular monolith and rejected alternatives | 0 |
| ADR 0002 | Pessimistic locking and global lock order | 1 |
| ADR 0003 | Idempotency in PostgreSQL | 1 |
| ADR 0004 | Ledger indexing and criteria for partitioning | 1, 8 |
| ADR 0005 | Loan accounting | 7 |
| ADR 0006 | Single-origin hosting | 5 |
| README | Overview, one-command run, results, screenshots, disclaimer | 5, 9 |

---

## 18. Open items and next actions

### 18.1 Open items

- [ ] Project name and logo.
- [ ] Host name (domain or dynamic-DNS subdomain).
- [ ] VM provider matching the reference specification (2 vCPU, 4 GB RAM).

### 18.2 Next actions (Phase 1)

1. Apply Phase 0 migrations for roles and the foundational users table, then add wallet, audit and outbox tables with the constraints and indexes in §7.
2. The `Money` value object.
3. `AccountLocker` (§8.1).
4. The transfer service (§8.2), including idempotency and daily limits.
5. Reconciliation fixtures and the concurrency and retry test suites (§12).

---

## 19. Glossary

| Term | Meaning |
|---|---|
| ADR | Architecture Decision Record |
| EMI | Equated monthly instalment |
| MFS | Mobile financial service |
| Outbox | Table of events written in the same transaction as the business change, then relayed |
| PWA | Progressive web app: a website installable like an app |
| TPS | Transactions per second |
| p95 | 95th-percentile latency |
