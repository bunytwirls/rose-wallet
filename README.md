# Rose Wallet

A mobile wallet demo for simulated credits. It supports demo funding, wallet-to-wallet transfers, transaction history, notifications, and fixed-term loans. Use synthetic account details and demo PINs.

The interface displays credits as `CR`. API amounts use integer minor units, with 100 minor units per credit.

The React and TypeScript progressive web app is served by Caddy, which proxies API requests to Spring Boot. PostgreSQL stores wallet and ledger data, and Flyway applies database migrations.

Start with the [technical report](docs/technical-report.md) for the implementation scope, design decisions, verification, and known limits.

## Start locally

Install Docker with Docker Compose v2. From the project root, copy `.env.example` to `.env` on first setup.

```sh
cp .env.example .env
docker compose up --build
```

In PowerShell, use `Copy-Item .env.example .env` for the copy step.

1. Open [Rose Wallet](http://127.0.0.1:53118).
2. Create an account, save the generated wallet ID, enter the displayed demo code, and sign in.
3. Add demo funds and create a second demo account to receive a transfer. Use **Activity** to review the transaction.

The [API health endpoint](http://127.0.0.1:8080/actuator/health) and [OpenAPI description](http://127.0.0.1:53118/api/openapi) are available while the stack runs. Set `WALLET_WEB_PORT` in `.env` to change the wallet's host port. Run `docker compose down` to stop the stack and retain local wallet data.

Use **Loans** to quote, accept, and repay a simulated loan. Demo accounts are eligible immediately if they meet the other rules. Outside the demo profile, the minimum account age defaults to seven days.

The sample credentials are for local development. PostgreSQL bootstraps the database roles when it first initializes the data volume. After initialization, rotate passwords in PostgreSQL and update `.env` together.

## Checks

On a shell with Docker Compose and curl, run `sh infra/smoke.sh`. It checks that Compose rejects missing configuration, the API starts and restarts, and the runtime role can insert users but cannot perform DDL or read Flyway's schema history. The check restarts the local API.

To build the backend and run its Maven tests without Docker, use JDK 25 and Maven 3.9 from the project root.

```sh
mvn -f backend/pom.xml package
```

The [CI workflow](.github/workflows/foundation.yml) builds both applications, runs the Compose smoke test and PostgreSQL ledger and identity checks, and exercises wallet journeys in Chromium.

## Ledger integration checks

The transfer service is an internal backend entry point. It accepts integer minor units, uses UTC+06:00 for the daily limit, and defaults to 5,000,000 minor units per sender per day. Set `WALLET_TRANSFER_DAILY_LIMIT_MINOR_UNITS` to override the default.

The faucet is an internal service available under the `demo` Spring profile. Its lifetime caps default to 1,000,000 minor units per wallet and 1,000,000,000 minor units across the dataset. Override them with `WALLET_FAUCET_ACCOUNT_CAP_MINOR_UNITS` and `WALLET_FAUCET_GLOBAL_CAP_MINOR_UNITS`. The replay window is 72 hours for both transfers and faucet claims.

Run `SELECT * FROM wallet.ledger_mismatches;` to reconcile the transaction postings, cached account balances, and global balance in one snapshot. An empty result is expected.

To exercise the transfer checks, point `WALLET_DB_URL`, `WALLET_MIGRATION_PASSWORD`, and `WALLET_RUNTIME_PASSWORD` at a disposable PostgreSQL database already initialized with `infra/bootstrap.sql`. The checks migrate it, write synthetic users and postings, and temporarily add a constraint to force a failed write. Use a fresh database for isolated results.

From the project root in PowerShell with JDK 25 and Maven:

```powershell
mvn -f backend/pom.xml package
java -Djarmode=tools -jar backend/target/wallet.jar extract --destination backend/target/ledger-test-runtime
java -cp "backend/target/test-classes;backend/target/classes;backend/target/ledger-test-runtime/lib/*" com.mfs.wallet.wallet.WalletTransfersIntegration --disposable-database 20
```

## Repository layout

| Path | Contents |
| --- | --- |
| [`backend/`](backend) | Spring Boot API, domain modules, Flyway migrations, and Java tests |
| [`frontend/`](frontend) | React PWA, Caddy configuration, and Chromium journey tests |
| [`infra/`](infra) | PostgreSQL bootstrap, Compose smoke check, backup, and restore scripts |
| [`loadtest/`](loadtest) | k6 scenarios and fixture instructions |
| [`docs/`](docs) | Technical report, architecture, security, operations, and project planning |
| [`.github/`](.github) | CI workflow and contribution templates |

## Project documentation

- [Architecture diagrams](docs/architecture.md) covering backend classes, database relationships, and the demo wallet flow, plus [architecture decisions](docs/adr)
- [Project specification workbook](docs/planning/Rose%20Wallet%20Project%20Specification.xlsx)
- [Deployment and recovery runbook](docs/deployment.md) and [load testing](loadtest/README.md)
- [Implementation plan](docs/planning/implementation-plan.md) and [staged test plan](docs/planning/staged-test-plan.md)
- [Security policy](SECURITY.md), [threat model](docs/threat-model.md), and [security implementation tracker](docs/security.md)
- [Contributing guide](CONTRIBUTING.md)
