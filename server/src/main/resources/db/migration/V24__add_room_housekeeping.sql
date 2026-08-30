-- Housekeeping state per room. Unlike free/occupied (which are derived from
-- reservations), clean vs. dirty needs a human action and so is stored.
-- A checkout flips the room to 'dirty'; staff mark it 'clean' once serviced.

ALTER TABLE rooms ADD COLUMN housekeeping VARCHAR(20) NOT NULL DEFAULT 'clean';
