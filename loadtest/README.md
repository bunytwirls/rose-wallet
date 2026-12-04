# Wallet load test

Run against a disposable deployment you control. Populate funded synthetic wallets and provide a local JSON array with each wallet's `phone` and fresh access `token`. Keep the file outside version control. Capture the initial transaction count and confirm the reconciliation view is empty.

Set `WALLET_ORIGIN` to the reference deployment and `WALLET_LOAD_FIXTURES` to the fixture file. Run `k6 run loadtest/wallet.js`. The transfer threshold is 120,000 measured commits over ten minutes, at p95 under 300 ms after a two-minute warm-up. Include dropped iterations with HTTP errors when reporting the combined failure rate.

On the isolated benchmark instance, set `WALLET_TRANSFER_REQUESTS_PER_IP` and `WALLET_TRANSFER_REQUESTS_PER_USER` high enough for the planned request distribution. The normal defaults are 240 requests per IP and 60 per user each minute.

For history, populate the target dataset of roughly two million ledger rows and set `WALLET_LOAD_SCENARIO=history`. Capture query plans and application response latency. Reconcile after each run and compare the committed count to PostgreSQL. The acceptability of the dataset, concurrency distribution, and all reference VM results still need to be established.
