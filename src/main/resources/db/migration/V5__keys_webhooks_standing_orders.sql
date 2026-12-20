-- A revoked key stays in the table, so that the operator key from the settings is not created again.
ALTER TABLE api_clients ADD COLUMN revoked_at timestamptz;
GRANT UPDATE (key_hash, revoked_at) ON api_clients TO ledger_app;

CREATE INDEX ON accounts (owner_id);
CREATE INDEX ON holds (from_account_id);
CREATE INDEX ON holds (to_account_id);

CREATE TABLE webhooks (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    client_id  uuid NOT NULL REFERENCES api_clients,
    url        text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    deleted_at timestamptz
);
CREATE INDEX ON webhooks (client_id) WHERE deleted_at IS NULL;

-- The outbox. A row is added in the same database transaction as its event, so a message exists exactly
-- when its event does. Sending happens later and can be repeated.
CREATE TABLE webhook_deliveries (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    webhook_id      uuid NOT NULL REFERENCES webhooks,
    event_seq       bigint NOT NULL REFERENCES events,
    status          text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DELIVERED', 'FAILED')),
    attempts        int NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    last_error      text,
    delivered_at    timestamptz,
    UNIQUE (webhook_id, event_seq)
);
CREATE INDEX ON webhook_deliveries (webhook_id, next_attempt_at) WHERE status = 'PENDING';

CREATE TABLE standing_orders (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    client_id       uuid NOT NULL REFERENCES api_clients,
    from_account_id uuid NOT NULL REFERENCES accounts,
    to_account_id   uuid NOT NULL REFERENCES accounts,
    amount          bigint NOT NULL CHECK (amount > 0),
    every           text NOT NULL CHECK (every IN ('MINUTE', 'DAY', 'WEEK', 'MONTH')),
    first_run_at    timestamptz NOT NULL,
    next_run_at     timestamptz NOT NULL,
    runs            int NOT NULL DEFAULT 0,
    max_runs        int CHECK (max_runs > 0), -- null: until cancelled
    status          text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'DONE', 'CANCELLED')),
    last_error      text -- null: the last payment succeeded
);
CREATE INDEX ON standing_orders (next_run_at) WHERE status = 'ACTIVE';
CREATE INDEX ON standing_orders (client_id);

GRANT SELECT ON webhooks, webhook_deliveries, standing_orders TO ledger_app;
GRANT INSERT (client_id, url), UPDATE (deleted_at) ON webhooks TO ledger_app;
GRANT INSERT (webhook_id, event_seq),
    UPDATE (status, attempts, next_attempt_at, last_error, delivered_at) ON webhook_deliveries TO ledger_app;
GRANT INSERT (client_id, from_account_id, to_account_id, amount, every, first_run_at, next_run_at, max_runs),
    UPDATE (next_run_at, runs, status, last_error) ON standing_orders TO ledger_app;
