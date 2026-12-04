# Architecture

Rose Wallet is a simulated-credit wallet. Caddy serves the React PWA and forwards API requests to a Spring Boot modular monolith. Both run on one origin. PostgreSQL stores identities, ledger records, notifications, and lending state.

| Module | Responsibility |
|---|---|
| Identity | User activation, PIN checks, OTP and session storage, token issuance and rate limits |
| Wallet | Accounts, balance projections, journal, daily usage, request replay and transaction history |
| Notifications | Transactional outbox relay and per-user feed |
| Lending | Eligibility, quotes, repayment schedule and loan lifecycle |
| Shared | Integer minor units, clock configuration and API problem responses |

## UML domain class diagram

![UML domain classes with attributes, operations, and association multiplicities](diagrams/class-diagram.png)

The diagram models the wallet domain at the design level. It groups selected state and behavior into classes even when the implementation places that behavior in a service. A loan owns its installments, which are identified in the context of that loan. The other links are associations. The [Java sources](../backend/src/main/java/com/mfs/wallet) show the implementation.

<details>
<summary>Mermaid source</summary>

```mermaid
classDiagram
    direction LR
    class User {
        -Integer id
        -String name
        -UserStatus status
        +activate() void
    }
    class Account {
        -Integer id
        -AccountType type
        -Integer balance
        +getBalance() Integer
    }
    class Transaction {
        -UUID id
        -TransactionType type
        -Integer amount
        +getAmount() Integer
    }
    class LedgerEntry {
        -Integer id
        -Direction direction
        -Integer amount
        +getAmount() Integer
    }
    class Loan {
        -UUID id
        -Integer principal
        -Integer outstandingPrincipal
        -LoanStatus status
        +calculatePayoff(Date on) Integer
    }
    class Installment {
        -Integer sequence
        -Date dueDate
        -Integer principalDue
        -Integer interestDue
        +remainingDue() Integer
    }
    User "0..1" -- "0..1" Account : owns
    Account "1" -- "0..*" Transaction : source
    Account "1" -- "0..*" Transaction : destination
    Account "1" -- "0..*" LedgerEntry : records
    Transaction "1" -- "2..3" LedgerEntry : posts
    User "1" -- "0..*" Loan : borrows
    Loan "1" *-- "3, 6, 12" Installment : schedules
    Loan "0..1" -- "1..*" Transaction : records loan activity
```

</details>

## Chen entity–relationship diagram

![Chen ER diagram for users, accounts, transactions, ledger entries, loans, and installments](diagrams/er-diagram.png)

The conceptual diagram shows the core wallet and lending entities. Rectangles represent entities, ovals represent attributes, and diamonds represent relationships. Solid underlines mark entity keys. Single lines mark optional participation and double lines mark mandatory participation. The `1` and `N` labels give the maximum cardinality ratio.

An installment is a weak entity. Its sequence is a partial key, shown with a dashed underline. The identifying relationship to its loan uses a double diamond. In PostgreSQL, this maps to the composite primary key `(loan_id, sequence)`, with `loan_id` also serving as a foreign key.

The optional ownership on both sides allows pending users without a wallet and system accounts without a user. Source and destination are distinct roles. Every committed transaction has journal entries. A committed loan has a disbursement transaction and a repayment schedule. Those minimums describe application behavior.

## PostgreSQL relational schema

The schema reference includes infrastructure tables for authentication, idempotency, notifications, and rate limiting alongside the core domain entities. See the [Flyway migrations](../backend/src/main/resources/db/migration) for the full definitions.

<details>
<summary>Relational schema in Mermaid</summary>

```mermaid
erDiagram
    USERS o|..o| ACCOUNTS : owns
    USERS ||..o{ OTP_CODES : requests
    USERS ||..o{ REFRESH_TOKENS : owns
    REFRESH_TOKENS ||..o{ REFRESH_TOKENS : groups
    REFRESH_TOKENS o|..o{ REFRESH_TOKENS : replaces
    USERS ||..o{ AUDIT_LOG : acts
    USERS ||--o{ IDEMPOTENCY_KEYS : submits
    TRANSACTIONS o|..o{ IDEMPOTENCY_KEYS : completes
    ACCOUNTS ||--o{ DAILY_USAGE : tracks
    ACCOUNTS ||..o{ TRANSACTIONS : sends
    ACCOUNTS ||..o{ TRANSACTIONS : receives
    ACCOUNTS ||..o{ LEDGER_ENTRIES : holds
    TRANSACTIONS ||..o{ LEDGER_ENTRIES : posts
    USERS ||..o{ NOTIFICATIONS : receives
    OUTBOX_EVENTS ||..o| NOTIFICATIONS : materializes
    USERS ||..o{ LOANS : borrows
    LOANS ||--o{ LOAN_INSTALLMENTS : schedules
    LOANS o|..o{ TRANSACTIONS : posts

    USERS {
        bigint id PK
        text phone UK
    }
    ACCOUNTS {
        bigint id PK
        bigint user_id FK
        text type
        bigint balance
    }
    OTP_CODES {
        uuid id PK
        bigint user_id FK
    }
    REFRESH_TOKENS {
        uuid id PK
        bigint user_id FK
        uuid family_id FK
        uuid replaced_by FK
    }
    AUDIT_LOG {
        bigint id PK
        bigint actor_id FK
        text action
    }
    IDEMPOTENCY_KEYS {
        bigint user_id PK, FK
        uuid idem_key PK
        uuid transaction_id FK
    }
    DAILY_USAGE {
        bigint account_id PK, FK
        date day PK
        bigint amount
    }
    TRANSACTIONS {
        uuid id PK
        text type
        bigint from_account_id FK
        bigint to_account_id FK
        uuid loan_id FK
        bigint amount
    }
    LEDGER_ENTRIES {
        bigint id PK
        uuid transaction_id FK
        bigint account_id FK
        char direction
        bigint amount
    }
    OUTBOX_EVENTS {
        bigint id PK
        uuid event_id UK
        timestamptz published_at
    }
    NOTIFICATIONS {
        bigint id PK
        bigint user_id FK
        uuid event_id UK
    }
    LOANS {
        uuid id PK
        bigint user_id FK
        bigint principal
        bigint outstanding_principal
        text status
    }
    LOAN_INSTALLMENTS {
        uuid loan_id PK, FK
        integer sequence PK
        date due_date
    }
    RATE_LIMITS {
        bigint minute PK
        text bucket PK
    }
```

</details>

System accounts have no user owner. Posted transactions have balanced entries, and loan acceptance creates a repayment schedule. The outbox-to-notification relationship is implemented by the relay using `event_id`. Its transaction inserts the feed item and marks the source event published.

The `ledger_mismatches` view checks postings, cached balances, and outstanding loan principal in one PostgreSQL statement snapshot.

## Demo wallet flow

This flow follows a first-time user from enrollment through a transfer, with branches for activity and loans.

```mermaid
flowchart TD
    Register["Register and save generated wallet ID"] --> Activate["Verify the displayed demo code"]
    Activate --> Login["Sign in with wallet ID and PIN"]
    Login --> Home["Open wallet"]
    Home --> Action{"Choose an action"}
    Action -->|Add funds| Fund["Claim demo funds within faucet caps"]
    Fund --> Home
    Action -->|Send| Review["Enter recipient and amount, then review masked recipient"]
    Review --> Confirm["Confirm transfer and enter PIN for 10,000 credits or more"]
    Confirm --> Submit["Submit with an idempotency key"]
    Submit --> Outcome{"Transfer response"}
    Outcome -->|Confirmed| Receipt["Show transaction receipt"]
    Outcome -->|Rejected| Error["Show the rejection"]
    Outcome -->|Uncertain| Status["Check operation status with the same key"]
    Status -->|Receipt available| Receipt
    Status -->|No committed receipt returned| Pending["Keep the operation reference for status checks or retry"]
    Receipt --> Activity["View activity and notifications"]
    Action -->|Activity| Activity
    Action -->|Loans| Loan{"Choose a loan action"}
    Loan -->|Apply| Quote["Check eligibility and review quote"]
    Quote --> Accept["Confirm and receive loan funds"]
    Loan -->|Repay| Pay["Review and confirm payment"]
    Accept --> Details["View loan details and repayment schedule"]
    Pay --> Details
```

The transfer endpoint checks the active session, request limits, and required PIN before calling `WalletTransfers`. The service writes the transaction, postings, balances, and notification outbox records together. The operation status endpoint reads an account-scoped receipt by key.
