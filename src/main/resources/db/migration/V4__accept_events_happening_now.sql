-- Corrects V2: a payment dated "now" was sometimes refused as being in the future. now() is when the
-- transaction started, and the clock can read slightly earlier a moment later.
CREATE OR REPLACE FUNCTION check_effective_time() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_advisory_xact_lock_shared(1);
    IF NEW.effective_at > greatest(clock_timestamp(), now()) THEN
        RAISE EXCEPTION 'effective time is in the future' USING ERRCODE = 'LG001';
    END IF;
    IF (NEW.effective_at AT TIME ZONE 'UTC')::date <= (SELECT max(closed_through) FROM period_closes) THEN
        RAISE EXCEPTION 'accounting period is closed' USING ERRCODE = 'LG002';
    END IF;
    RETURN NEW;
END $$;
