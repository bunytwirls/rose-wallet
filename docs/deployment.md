# Deploy and recover the demo

The public demo needs a Linux VM, Docker Compose, and a DNS hostname pointing to the VM. Open ports 80 and 443 to reach Caddy. Compose binds the direct API port to loopback.

Copy the local environment template to `.env`, replace the three database passwords, and set `WALLET_PUBLIC_HOST` and `WALLET_IDENTITY_SIGNING_KEY`. Generate the signing key using `openssl rand -base64 32` and keep the environment file and backups private. The default demo profile enables simulated funding.

```sh
docker compose -f compose.yaml -f compose.deploy.yaml up -d --build
```

Confirm the public URL negotiates HTTPS and completes registration, demo funding, transfer, activity, and sign out on a phone.

Public demo enrollment generates wallet IDs. Run it with a dedicated demo database and signing key. Compose runs the migration service to completion before starting the API. The API receives only the runtime database password.

Caddy uses `172.30.93.2` on the Compose network and replaces the client-address header. Dynamic addresses use `172.30.93.128/25`. If the subnet overlaps an existing network, change the subnet, dynamic address range, Caddy address, and API proxy pattern together.

## Upgrade an existing deployment

Update the backend and frontend together. If upgrading from the original amount field names, update custom API clients to use the `MinorUnits` fields and rename money-related environment settings to use the `_MINOR_UNITS` suffix. Existing balances and transaction records keep their values.

## Back up and restore

Install GnuPG and import and verify the backup recipient's public key on the VM. Set `WALLET_BACKUP_RECIPIENT` to its fingerprint and run `sh infra/backup.sh /private/path/wallet.dump.gpg`. Copy the encrypted output to private off-VM storage and keep the decryption key in a separate recovery environment. Configure off-VM retention and exercise decryption and restore on an isolated host.

On a replacement host, generate a fresh `WALLET_IDENTITY_SIGNING_KEY` and start only PostgreSQL with `docker compose up -d --wait db`. Run `sh infra/restore.sh /private/path/wallet.dump.gpg` against the empty schema. Existing unencrypted archives are also accepted. Restore revokes all recovered refresh families before committing. Start the application and verify that a session from before the restore requires fresh sign-in. Run `SELECT * FROM wallet.ledger_mismatches;` and repeat the public smoke journey. Record the age of the recovered backup and the elapsed recovery time.
