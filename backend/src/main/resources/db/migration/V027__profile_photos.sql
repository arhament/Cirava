-- ---------------------------------------------------------------------------------------------
-- Profile photos (2026-11-29). One small square JPEG per person, re-encoded by the server (so no camera metadata,
-- location included, survives), seen by exactly the people who may see that person's name (docs/adr/0053).
-- Deleted with the account; replaced or removed by the person at any time. The version changes on every write so a
-- phone fetches a photo only when it changed.
CREATE TABLE profile_photos (
    account_id  uuid        PRIMARY KEY REFERENCES accounts (id) ON DELETE CASCADE,
    content     bytea       NOT NULL CHECK (octet_length(content) BETWEEN 100 AND 131072),
    version     bigint      NOT NULL CHECK (version > 0),
    updated_at  timestamptz NOT NULL
);
