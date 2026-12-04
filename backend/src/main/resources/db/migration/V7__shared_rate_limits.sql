CREATE TABLE wallet.rate_limits (
    minute BIGINT NOT NULL,
    bucket TEXT NOT NULL,
    attempts INTEGER NOT NULL CHECK (attempts > 0),
    PRIMARY KEY (minute, bucket)
);

GRANT SELECT, INSERT, DELETE ON wallet.rate_limits TO wallet_runtime;
GRANT UPDATE (attempts) ON wallet.rate_limits TO wallet_runtime;
