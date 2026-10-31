-- ---------------------------------------------------------------------------------------------
-- Driving presence (2026-10-31): whether a person is in driving mode, and the one circle they
-- chose to tell. Until now the share grant lived only on the phone, so "this circle can see when
-- you're in driving mode" reached nobody. One row per person, replaced whole by their phone.
-- The fact and its start only: no position, speed, route or duration (ADR 0025).
CREATE TABLE driving_presence (
    account_id  uuid        PRIMARY KEY REFERENCES accounts (id) ON DELETE CASCADE,
    circle_id   uuid        REFERENCES circles (id) ON DELETE SET NULL,
    active      boolean     NOT NULL,
    since       timestamptz,
    updated_at  timestamptz NOT NULL,
    CHECK (active = (since IS NOT NULL))
);
CREATE INDEX driving_presence_circle_idx ON driving_presence (circle_id) WHERE circle_id IS NOT NULL;
