#!/bin/sh
set -eu
: "${WALLET_MIGRATION_PASSWORD:?Missing migration password}"
: "${WALLET_RUNTIME_PASSWORD:?Missing runtime password}"
psql -X --set=ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" --file /opt/wallet/bootstrap.sql
