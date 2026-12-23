-- Which payment a risk check is about, so a hold under review can be found quickly.
ALTER TABLE risk_checks ADD COLUMN subject text, ADD COLUMN subject_id uuid;
UPDATE risk_checks r SET subject = e.payload ->> 'subject', subject_id = (e.payload ->> 'subjectId')::uuid
FROM events e WHERE e.seq = r.event_seq;
ALTER TABLE risk_checks ALTER COLUMN subject SET NOT NULL,
    ADD CHECK (subject IN ('TRANSFER', 'HOLD')),
    -- Only a block has no payment.
    ADD CHECK ((subject_id IS NULL) = (decision = 'BLOCK'));
CREATE UNIQUE INDEX ON risk_checks (subject_id) WHERE decision = 'REVIEW';

-- An operator's decision on a payment held for review. The primary key allows one decision per check.
CREATE TABLE risk_reviews (
    check_id    uuid PRIMARY KEY REFERENCES risk_checks,
    event_seq   bigint NOT NULL UNIQUE REFERENCES events,
    approved    boolean NOT NULL,
    reviewer_id uuid NOT NULL REFERENCES api_clients
);

GRANT INSERT (subject, subject_id) ON risk_checks TO ledger_app;
GRANT SELECT ON risk_reviews TO ledger_app;
GRANT INSERT (check_id, event_seq, approved, reviewer_id) ON risk_reviews TO ledger_app;
