CREATE TABLE wallet.notifications (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES wallet.users(id),
    event_id UUID NOT NULL UNIQUE,
    type TEXT NOT NULL,
    body JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    read_at TIMESTAMPTZ
);

CREATE INDEX notifications_user_feed ON wallet.notifications (user_id, created_at DESC, id DESC);

GRANT SELECT ON wallet.outbox_events TO wallet_runtime;
GRANT UPDATE (published_at) ON wallet.outbox_events TO wallet_runtime;
GRANT SELECT, INSERT ON wallet.notifications TO wallet_runtime;
