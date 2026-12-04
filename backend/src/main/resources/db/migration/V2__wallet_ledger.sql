CREATE TABLE wallet.accounts (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT REFERENCES wallet.users(id),
    type TEXT NOT NULL CHECK (type IN ('USER', 'TREASURY', 'LOAN_RECEIVABLE', 'INTEREST_INCOME')),
    balance BIGINT NOT NULL DEFAULT 0 CHECK (balance >= 0 OR type IN ('TREASURY', 'LOAN_RECEIVABLE')),
    status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'INACTIVE')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK ((type = 'USER') = (user_id IS NOT NULL))
);
CREATE UNIQUE INDEX one_wallet_per_user ON wallet.accounts (user_id) WHERE type = 'USER';
CREATE UNIQUE INDEX one_account_per_system_type ON wallet.accounts (type) WHERE type <> 'USER';
INSERT INTO wallet.accounts (type) VALUES ('TREASURY'), ('LOAN_RECEIVABLE'), ('INTEREST_INCOME');

CREATE TABLE wallet.transactions (
    id UUID PRIMARY KEY,
    type TEXT NOT NULL CHECK (type IN ('TRANSFER', 'FAUCET')),
    status TEXT NOT NULL DEFAULT 'COMMITTED' CHECK (status = 'COMMITTED'),
    from_account_id BIGINT NOT NULL REFERENCES wallet.accounts(id),
    to_account_id BIGINT NOT NULL REFERENCES wallet.accounts(id),
    amount BIGINT NOT NULL CHECK (amount > 0),
    created_at TIMESTAMPTZ NOT NULL,
    CHECK (from_account_id <> to_account_id)
);
CREATE INDEX transactions_sender_history ON wallet.transactions (from_account_id, created_at DESC, id DESC);
CREATE INDEX transactions_recipient_history ON wallet.transactions (to_account_id, created_at DESC, id DESC);

CREATE TABLE wallet.ledger_entries (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transaction_id UUID NOT NULL REFERENCES wallet.transactions(id),
    account_id BIGINT NOT NULL REFERENCES wallet.accounts(id),
    direction CHAR(1) NOT NULL CHECK (direction IN ('D', 'C')),
    amount BIGINT NOT NULL CHECK (amount > 0),
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE (transaction_id, account_id, direction)
);
CREATE INDEX ledger_account_history ON wallet.ledger_entries (account_id, created_at DESC, id DESC);

CREATE TABLE wallet.daily_usage (
    account_id BIGINT NOT NULL REFERENCES wallet.accounts(id),
    day DATE NOT NULL,
    amount BIGINT NOT NULL CHECK (amount > 0),
    PRIMARY KEY (account_id, day)
);

CREATE TABLE wallet.idempotency_keys (
    user_id BIGINT NOT NULL REFERENCES wallet.users(id),
    idem_key UUID NOT NULL,
    request_hash BYTEA NOT NULL CHECK (octet_length(request_hash) = 32),
    transaction_id UUID REFERENCES wallet.transactions(id),
    completed_at TIMESTAMPTZ,
    PRIMARY KEY (user_id, idem_key),
    CHECK ((transaction_id IS NULL) = (completed_at IS NULL))
);

CREATE TABLE wallet.audit_log (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    actor_id BIGINT NOT NULL REFERENCES wallet.users(id),
    action TEXT NOT NULL,
    metadata JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE wallet.outbox_events (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id UUID NOT NULL UNIQUE,
    event_type TEXT NOT NULL,
    payload JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ
);
CREATE INDEX outbox_unpublished ON wallet.outbox_events (id) WHERE published_at IS NULL;

GRANT SELECT, INSERT ON wallet.accounts TO wallet_runtime;
GRANT UPDATE (balance) ON wallet.accounts TO wallet_runtime;
GRANT SELECT, INSERT ON wallet.transactions, wallet.ledger_entries TO wallet_runtime;
GRANT SELECT, INSERT ON wallet.daily_usage, wallet.idempotency_keys TO wallet_runtime;
GRANT UPDATE (amount) ON wallet.daily_usage TO wallet_runtime;
GRANT UPDATE (transaction_id, completed_at) ON wallet.idempotency_keys TO wallet_runtime;
GRANT INSERT ON wallet.audit_log, wallet.outbox_events TO wallet_runtime;
