-- Risk decisions, for fast lookups. Every row comes from a RiskChecked event; the events stay the truth.
CREATE TABLE risk_checks (
    id                  uuid PRIMARY KEY,
    event_seq           bigint NOT NULL UNIQUE REFERENCES events,
    payer_account_id    uuid NOT NULL REFERENCES accounts,
    receiver_account_id uuid NOT NULL REFERENCES accounts,
    amount              bigint NOT NULL CHECK (amount > 0),
    decision            text NOT NULL CHECK (decision IN ('ALLOW', 'REVIEW', 'BLOCK')),
    score               smallint NOT NULL CHECK (score BETWEEN 0 AND 1000),
    scorer_version      text NOT NULL,
    checked_at          timestamptz NOT NULL DEFAULT clock_timestamp()
);
-- Recent payments by one payer, for the "many payments in 10 minutes" feature.
CREATE INDEX ON risk_checks (payer_account_id, checked_at);

-- Account age is read from the AccountOpened event.
CREATE INDEX ON events ((payload ->> 'accountId')) WHERE type = 'AccountOpened';

-- A blocked payment is committed, so a retry with the same key gets the same block. Null: a normal response.
ALTER TABLE idempotency_keys ADD COLUMN response_status smallint;

GRANT SELECT ON risk_checks TO ledger_app;
GRANT INSERT (id, event_seq, payer_account_id, receiver_account_id, amount, decision, score, scorer_version)
    ON risk_checks TO ledger_app;
GRANT UPDATE (response_status) ON idempotency_keys TO ledger_app;
