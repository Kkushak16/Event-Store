-- The role the application uses. Roles are cluster-wide, so it may already exist.
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'ledger_app') THEN
        CREATE ROLE ledger_app LOGIN PASSWORD '${app_password}';
    END IF;
END $$;

CREATE TABLE currencies (
    code     text PRIMARY KEY,
    exponent smallint NOT NULL -- decimal places of the minor unit
);
INSERT INTO currencies VALUES ('INR', 2), ('USD', 2), ('EUR', 2), ('JPY', 0), ('KWD', 3);

CREATE TABLE api_clients (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    name       text NOT NULL,
    role       text NOT NULL CHECK (role IN ('CLIENT', 'OPERATOR', 'AUDITOR')),
    key_hash   bytea NOT NULL UNIQUE,
    created_at timestamptz NOT NULL DEFAULT now()
);

-- Source of truth. Accounts, entries and balances can be rebuilt from this table.
CREATE TABLE events (
    seq          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    type         text NOT NULL,
    version      smallint NOT NULL DEFAULT 1,
    payload      jsonb NOT NULL,
    actor_id     uuid REFERENCES api_clients, -- null: created by a migration
    effective_at timestamptz NOT NULL DEFAULT now(),
    recorded_at  timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE TABLE accounts (
    id       uuid PRIMARY KEY,
    kind     text NOT NULL CHECK (kind IN ('WALLET', 'MERCHANT', 'PLATFORM_CASH', 'FEE_REVENUE')),
    currency text NOT NULL REFERENCES currencies,
    owner_id uuid REFERENCES api_clients,
    UNIQUE (id, currency)
);
CREATE UNIQUE INDEX one_system_account_per_currency ON accounts (kind, currency)
    WHERE kind IN ('PLATFORM_CASH', 'FEE_REVENUE');

CREATE TABLE transactions (
    id        uuid PRIMARY KEY,
    event_seq bigint NOT NULL UNIQUE REFERENCES events,
    xid       xid8 NOT NULL DEFAULT pg_current_xact_id()
);

CREATE TABLE entries (
    id             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transaction_id uuid NOT NULL REFERENCES transactions,
    account_id     uuid NOT NULL,
    currency       text NOT NULL,
    direction      text NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount         bigint NOT NULL CHECK (amount > 0),
    FOREIGN KEY (account_id, currency) REFERENCES accounts (id, currency)
);
CREATE INDEX ON entries (transaction_id);
CREATE INDEX ON entries (account_id, id);

-- Cache. Positive means the account's normal side.
CREATE TABLE account_balances (
    account_id     uuid PRIMARY KEY REFERENCES accounts,
    balance        bigint NOT NULL DEFAULT 0,
    min_balance    bigint, -- null: no floor
    last_event_seq bigint NOT NULL REFERENCES events,
    CHECK (balance >= min_balance)
);

CREATE TABLE idempotency_keys (
    client_id    uuid NOT NULL REFERENCES api_clients,
    key          text NOT NULL,
    request_hash bytea NOT NULL,
    response     text,
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (client_id, key)
);

-- History cannot grow new entries later, not even a balanced pair.
CREATE FUNCTION reject_late_entry() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM transactions
                   WHERE id = NEW.transaction_id AND xid = pg_current_xact_id()) THEN
        RAISE EXCEPTION 'transaction % is already committed', NEW.transaction_id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER reject_late_entry BEFORE INSERT ON entries
    FOR EACH ROW EXECUTE FUNCTION reject_late_entry();

CREATE FUNCTION require_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    tx uuid;
BEGIN
    IF TG_TABLE_NAME = 'transactions' THEN tx := NEW.id; ELSE tx := NEW.transaction_id; END IF;
    IF NOT EXISTS (SELECT FROM entries WHERE transaction_id = tx)
       OR EXISTS (SELECT FROM entries WHERE transaction_id = tx GROUP BY currency
                  HAVING sum(CASE direction WHEN 'DEBIT' THEN amount ELSE -amount END) <> 0) THEN
        RAISE EXCEPTION 'transaction % does not balance', tx USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;
-- Deferred: checked at commit, once all entries exist.
CREATE CONSTRAINT TRIGGER require_balanced AFTER INSERT ON transactions
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION require_balanced();
-- Also on entries, so SET CONSTRAINTS IMMEDIATE cannot be used to skip the check.
CREATE CONSTRAINT TRIGGER require_balanced AFTER INSERT ON entries
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION require_balanced();

-- One cash and one fee account per currency, recorded as events like any other account.
WITH new_accounts AS MATERIALIZED (
    SELECT gen_random_uuid() AS id, kind, code AS currency
    FROM currencies CROSS JOIN (VALUES ('PLATFORM_CASH'), ('FEE_REVENUE')) AS k (kind)
), opened AS (
    INSERT INTO events (type, payload)
    SELECT 'AccountOpened', jsonb_build_object('accountId', id, 'kind', kind, 'currency', currency,
                                               'ownerId', null, 'minBalance', null)
    FROM new_accounts
    RETURNING seq, (payload ->> 'accountId')::uuid AS id
), inserted AS (
    INSERT INTO accounts (id, kind, currency) SELECT id, kind, currency FROM new_accounts
)
INSERT INTO account_balances (account_id, last_event_seq) SELECT id, seq FROM opened;

-- Column-level grants: the app cannot rewrite history, backdate it or forge xid.
GRANT USAGE ON SCHEMA public TO ledger_app;
GRANT SELECT ON currencies, api_clients, events, accounts, transactions, entries,
    account_balances, idempotency_keys TO ledger_app;
GRANT INSERT (name, role, key_hash) ON api_clients TO ledger_app;
GRANT INSERT (type, payload, actor_id) ON events TO ledger_app;
GRANT INSERT ON accounts TO ledger_app;
GRANT INSERT (id, event_seq) ON transactions TO ledger_app;
GRANT INSERT (transaction_id, account_id, currency, direction, amount) ON entries TO ledger_app;
GRANT INSERT, UPDATE (balance, last_event_seq) ON account_balances TO ledger_app;
GRANT INSERT (client_id, key, request_hash), UPDATE (response) ON idempotency_keys TO ledger_app;
