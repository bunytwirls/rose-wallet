\getenv migration_password WALLET_MIGRATION_PASSWORD
\getenv runtime_password WALLET_RUNTIME_PASSWORD

BEGIN;
CREATE ROLE wallet_migrator LOGIN PASSWORD :'migration_password';
CREATE ROLE wallet_runtime LOGIN PASSWORD :'runtime_password';

REVOKE ALL ON DATABASE wallet FROM PUBLIC;
GRANT CONNECT ON DATABASE wallet TO wallet_migrator, wallet_runtime;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
CREATE SCHEMA wallet AUTHORIZATION wallet_migrator;
GRANT USAGE ON SCHEMA wallet TO wallet_runtime;
COMMIT;
