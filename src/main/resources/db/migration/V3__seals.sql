-- Signed fingerprints of groups of events. See MerkleTree and SealBatch for what is hashed and signed.
CREATE TABLE seal_batches (
    number        bigint PRIMARY KEY,
    previous_root text NOT NULL,
    root          text NOT NULL,
    event_count   int NOT NULL CHECK (event_count > 0),
    sealed_at     timestamptz NOT NULL,
    signature     text NOT NULL
);

CREATE TABLE sealed_events (
    event_seq bigint PRIMARY KEY REFERENCES events,
    batch     bigint NOT NULL REFERENCES seal_batches,
    position  int NOT NULL,
    hash      bytea NOT NULL,
    UNIQUE (batch, position)
);

GRANT SELECT, INSERT ON seal_batches, sealed_events TO ledger_app;
