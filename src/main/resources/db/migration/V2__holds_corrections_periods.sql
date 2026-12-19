-- ADJUSTMENTS is the other side of manual corrections.
ALTER TABLE accounts
    DROP CONSTRAINT accounts_kind_check,
    ADD CONSTRAINT accounts_kind_check
        CHECK (kind IN ('WALLET', 'MERCHANT', 'PLATFORM_CASH', 'FEE_REVENUE', 'ADJUSTMENTS'));
DROP INDEX one_system_account_per_currency;
CREATE UNIQUE INDEX one_system_account_per_currency ON accounts (kind, currency) WHERE owner_id IS NULL;

-- Held money is still in the balance but cannot be spent. Status is here and not in accounts, so that
-- locking this row also gives its latest value.
ALTER TABLE account_balances
    ADD COLUMN status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'FROZEN', 'CLOSED')),
    ADD COLUMN held bigint NOT NULL DEFAULT 0 CHECK (held >= 0),
    DROP CONSTRAINT account_balances_check,
    ADD CONSTRAINT account_balances_check CHECK (balance - held >= min_balance);

CREATE TABLE holds (
    id              uuid PRIMARY KEY,
    from_account_id uuid NOT NULL REFERENCES accounts,
    to_account_id   uuid NOT NULL REFERENCES accounts,
    currency        text NOT NULL REFERENCES currencies,
    amount          bigint NOT NULL CHECK (amount > 0),
    status          text NOT NULL DEFAULT 'PLACED' CHECK (status IN ('PLACED', 'CAPTURED', 'VOIDED', 'EXPIRED')),
    expires_at      timestamptz NOT NULL
);
CREATE INDEX ON holds (expires_at) WHERE status = 'PLACED';
CREATE INDEX ON holds (to_account_id) WHERE status = 'PLACED';

-- UNIQUE: a transaction can be reversed only once.
ALTER TABLE transactions
    ADD COLUMN reverses_id uuid UNIQUE REFERENCES transactions,
    ADD COLUMN refunds_id uuid REFERENCES transactions;
CREATE INDEX ON transactions (refunds_id) WHERE refunds_id IS NOT NULL;

CREATE TABLE adjustments (
    id           uuid PRIMARY KEY,
    account_id   uuid NOT NULL REFERENCES accounts,
    direction    text NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount       bigint NOT NULL CHECK (amount > 0),
    reason       text NOT NULL,
    effective_at timestamptz, -- null: when approved
    status       text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'POSTED', 'REJECTED')),
    requested_by uuid NOT NULL REFERENCES api_clients,
    decided_by   uuid REFERENCES api_clients,
    requested_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT second_person_decides CHECK (decided_by <> requested_by),
    CHECK ((status = 'PENDING') = (decided_by IS NULL))
);

CREATE INDEX ON adjustments (requested_at) WHERE status = 'PENDING';

CREATE TABLE period_closes (
    closed_through date PRIMARY KEY, -- UTC day, inclusive
    event_seq      bigint NOT NULL UNIQUE REFERENCES events
);

-- Lock 1 orders events against period closes: events share it, a close takes it alone. A close
-- therefore waits for writes in progress, and later writes see the close.
CREATE FUNCTION check_effective_time() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_advisory_xact_lock_shared(1);
    IF NEW.effective_at > clock_timestamp() THEN
        RAISE EXCEPTION 'effective time is in the future' USING ERRCODE = 'LG001';
    END IF;
    IF (NEW.effective_at AT TIME ZONE 'UTC')::date <= (SELECT max(closed_through) FROM period_closes) THEN
        RAISE EXCEPTION 'accounting period is closed' USING ERRCODE = 'LG002';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER check_effective_time BEFORE INSERT ON events
    FOR EACH ROW EXECUTE FUNCTION check_effective_time();

GRANT SELECT ON holds, adjustments, period_closes TO ledger_app;
GRANT UPDATE (held, status) ON account_balances TO ledger_app;
GRANT INSERT (id, from_account_id, to_account_id, currency, amount, expires_at), UPDATE (status) ON holds TO ledger_app;
GRANT INSERT (reverses_id, refunds_id) ON transactions TO ledger_app;
GRANT INSERT (id, account_id, direction, amount, reason, effective_at, requested_by),
    UPDATE (status, decided_by) ON adjustments TO ledger_app;
GRANT INSERT ON period_closes TO ledger_app;
-- recorded_at stays out of reach: the app can say when something happened, not when it was recorded.
GRANT INSERT (effective_at) ON events TO ledger_app;

WITH new_accounts AS MATERIALIZED (
    SELECT gen_random_uuid() AS id, code AS currency FROM currencies
), opened AS (
    INSERT INTO events (type, payload)
    SELECT 'AccountOpened', jsonb_build_object('accountId', id, 'kind', 'ADJUSTMENTS', 'currency', currency,
                                               'ownerId', null, 'minBalance', null)
    FROM new_accounts
    RETURNING seq, (payload ->> 'accountId')::uuid AS id
), inserted AS (
    INSERT INTO accounts (id, kind, currency) SELECT id, 'ADJUSTMENTS', currency FROM new_accounts
)
INSERT INTO account_balances (account_id, last_event_seq) SELECT id, seq FROM opened;
