-- reservations.created_at has existed since V1, but was never surfaced to the app.
-- The stats page now uses it for booking lead-time and forward-pace analysis.
-- Additive and idempotent: guarantees the column is present even on a drifted DB.

ALTER TABLE reservations
    ADD COLUMN IF NOT EXISTS created_at TIMESTAMP NOT NULL DEFAULT NOW();
