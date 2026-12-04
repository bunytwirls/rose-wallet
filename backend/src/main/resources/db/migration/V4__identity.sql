ALTER TABLE wallet.users ADD COLUMN name TEXT NOT NULL DEFAULT '';

CREATE TABLE wallet.otp_codes (
    id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES wallet.users(id),
    code_hash BYTEA NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 3),
    consumed_at TIMESTAMPTZ
);
CREATE INDEX otp_codes_user ON wallet.otp_codes (user_id);

CREATE TABLE wallet.refresh_tokens (
    id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES wallet.users(id),
    family_id UUID NOT NULL REFERENCES wallet.refresh_tokens(id),
    token_hash BYTEA NOT NULL UNIQUE,
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    replaced_by UUID REFERENCES wallet.refresh_tokens(id)
);
CREATE INDEX refresh_tokens_family ON wallet.refresh_tokens (family_id);

GRANT SELECT, INSERT ON wallet.otp_codes, wallet.refresh_tokens TO wallet_runtime;
GRANT UPDATE (attempts, consumed_at) ON wallet.otp_codes TO wallet_runtime;
GRANT UPDATE (revoked_at, replaced_by) ON wallet.refresh_tokens TO wallet_runtime;
