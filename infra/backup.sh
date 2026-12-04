#!/bin/sh
set -eu

if [ "$#" -ne 1 ] || [ -e "$1" ]; then
    printf '%s\n' 'Provide a new output path for the database backup.' >&2
    exit 1
fi

umask 077
: "${WALLET_BACKUP_RECIPIENT:?Set the GPG fingerprint of the backup recipient}"
case "$WALLET_BACKUP_RECIPIENT" in
    *[!0-9A-Fa-f]*) printf '%s\n' 'Use the full hexadecimal GPG fingerprint.' >&2; exit 1 ;;
esac
case "${#WALLET_BACKUP_RECIPIENT}" in
    40|64) ;;
    *) printf '%s\n' 'Use the full hexadecimal GPG fingerprint.' >&2; exit 1 ;;
esac
output=$1
staging=$(mktemp -d "${output}.partial.XXXXXX")
trap 'rm -f -- "$staging/dump" "$staging/encrypted"; rmdir -- "$staging"' EXIT HUP INT TERM
docker compose exec -T db sh -ec 'pg_dump --format=custom --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" --schema=wallet' > "$staging/dump"
test -s "$staging/dump"
gpg --batch --trust-model always --recipient "$WALLET_BACKUP_RECIPIENT" \
    --output "$staging/encrypted" --encrypt "$staging/dump"
test -s "$staging/encrypted"
ln -- "$staging/encrypted" "$output"
