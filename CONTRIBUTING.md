# Contributing to Rose Wallet

Use the repository’s issue tracker for ordinary bugs and feature requests. Include the affected commit, environment, and expected and actual behavior. Follow the [security policy](SECURITY.md) for vulnerabilities.

## Before opening a pull request

1. Follow the [local setup](README.md#start-locally) and reproduce the behavior with demo accounts.
2. Run the checks relevant to your change. The [README](README.md#checks) describes the backend build and Compose smoke test. The [CI workflow](.github/workflows/foundation.yml) includes the integration and browser test commands. Use a disposable database for integration checks.
3. Describe the change and verification in the pull request. Call out any database migration or deployment steps and update the relevant documentation.

Use synthetic data in fixtures, screenshots, and logs. Keep local environment files, credentials, backups, and generated build output out of commits.
