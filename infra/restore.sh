#!/bin/sh
set -eu

if [ "$#" -ne 1 ] || [ ! -f "$1" ]; then
    printf '%s\n' 'Provide a database backup for a freshly bootstrapped database.' >&2
    exit 1
fi

umask 077
case "$1" in
    *.gpg)
        decrypted=$(mktemp)
        trap 'rm -f -- "$decrypted"' EXIT
        gpg --batch --decrypt -- "$1" > "$decrypted"
        set -- "$decrypted"
        ;;
esac

tables=$(docker compose exec -T db sh -ec '
    psql -XAt --set=ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
        -c "SELECT count(*) FROM information_schema.tables WHERE table_schema = '\''wallet'\''"
')
if [ "$tables" != 0 ]; then
    printf '%s\n' 'Restore requires a newly bootstrapped database with an empty wallet schema.' >&2
    exit 1
fi

docker compose exec -T db sh -ec '
    staging=$(mktemp -d)
    trap '\''rm -f -- "$staging/dump" "$staging/list" "$staging/restore.sql"; rmdir -- "$staging"'\'' EXIT
    cat > "$staging/dump"
    pg_restore --list "$staging/dump" | sed "/ SCHEMA - wallet /d" > "$staging/list"
    pg_restore --no-owner --use-list "$staging/list" --file "$staging/restore.sql" "$staging/dump"
    printf "\nUPDATE wallet.refresh_tokens SET revoked_at = clock_timestamp() WHERE id = family_id AND revoked_at IS NULL;\n" >> "$staging/restore.sql"
    psql -X --single-transaction --set=ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
        -c "SET ROLE wallet_migrator" -f "$staging/restore.sql"
' < "$1"
