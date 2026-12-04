# Security policy

## Reporting a vulnerability

Use the repository’s **Report a vulnerability** option to submit a private report. If private reporting is unavailable, contact the repository maintainer privately and request a secure reporting channel. Keep vulnerability details out of public issues, pull requests, and discussions.

Include the affected commit or version, the deployment profile, the observed impact, and enough detail for a maintainer to reproduce the issue with disposable data. Remove signing keys, credentials, tokens, PINs, and personal information from attachments and logs.

## Scope

Reports are welcome for the current default branch, including the wallet API and web app, ledger and lending logic, and deployment and recovery scripts. Rose Wallet is a simulation. Use a local or explicitly authorized environment with synthetic accounts and funds when investigating a problem.

See the [threat model](docs/threat-model.md), [security implementation tracker](docs/security.md), and [deployment runbook](docs/deployment.md) for technical context.
