#!/bin/sh
set -eu

wait_for_api() {
    for attempt in $(seq 1 60); do
        if curl --fail --silent http://127.0.0.1:8080/actuator/health | grep -q '"status":"UP"'; then
            return
        fi
        sleep 2
    done
    printf '%s\n' 'The API did not become healthy.' >&2
    return 1
}

runtime_sql() {
    docker compose exec -T db sh -ec '
        export PGPASSWORD="$WALLET_RUNTIME_PASSWORD"
        exec psql -X -h 127.0.0.1 -U wallet_runtime -d wallet -qAt --set=ON_ERROR_STOP=1 "$@"
    ' sh "$@"
}

expect_denied() {
    if output=$(runtime_sql --set=VERBOSITY=sqlstate -c "$1" 2>&1); then
        printf '%s\n' "Unexpected runtime grant for: $1" >&2
        return 1
    fi
    if ! printf '%s\n' "$output" | grep -q '42501'; then
        printf '%s\n' "$output" >&2
        return 1
    fi
}

if POSTGRES_PASSWORD='' docker compose config --quiet 2>/dev/null; then
    printf '%s\n' 'Compose unexpectedly accepted a missing bootstrap password.' >&2
    exit 1
fi

docker compose up --build --detach
wait_for_api
# Use a transaction so the test can run again against the same database.
id=$(runtime_sql <<'SQL'
BEGIN;
INSERT INTO wallet.users (phone, pin_hash)
VALUES ('foundation-smoke-test', 'test-only-placeholder')
RETURNING id \gset
\echo :id
ROLLBACK;
SQL
)
case "$id" in
    ''|*[!0-9]*) printf '%s\n' 'User insert did not return an ID.' >&2; exit 1 ;;
esac
expect_denied 'CREATE TABLE wallet.runtime_ddl_probe (id integer)'
expect_denied 'SELECT * FROM wallet.flyway_schema_history'

docker compose restart api
wait_for_api
test "$(runtime_sql -c 'SELECT count(*) FROM wallet.users WHERE phone = $$foundation-smoke-test$$')" = 0
printf '%s\n' 'Foundation smoke checks passed.'
