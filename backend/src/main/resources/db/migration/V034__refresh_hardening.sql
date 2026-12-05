-- ---------------------------------------------------------------------------------------------
-- Refresh hardening (2026-12-05, docs/security/refresh-token-fix-final-audit.md). Additive only;
-- the previous backend ignores every column and table here.
--
--   previous_refresh_expires_at: the retired token's own expiry. A lost-answer retry with it is
--     refused past this, and a retry never moves it (M2). NULL on rows retired before this
--     migration: the code bounds those by refresh_rotated_at + the refresh lifetime.
--   refresh_replays: lost-answer retries since the last confirmed or ordinary rotation (M2 cap).
--   device_public_key: the session's device key, X.509 SubjectPublicKeyInfo of an EC P-256 key,
--     base64. When set, every refresh must be signed with it (M1). NULL for sessions from an app
--     that sent none: they keep the device-id check only.
--   retired_refresh_tokens: every refresh token this session's holder rotated away, beyond the
--     one kept in previous_refresh_token_hash. One presented again is a copy (M3). Pruned per
--     session once older than the refresh lifetime, when the token would have expired anyway.
ALTER TABLE sessions ADD COLUMN previous_refresh_expires_at timestamptz;
ALTER TABLE sessions ADD COLUMN refresh_replays integer NOT NULL DEFAULT 0 CHECK (refresh_replays >= 0);
ALTER TABLE sessions ADD COLUMN device_public_key text CHECK (device_public_key IS NULL OR char_length(device_public_key) BETWEEN 64 AND 256);

CREATE TABLE retired_refresh_tokens (
    token_hash text        PRIMARY KEY CHECK (char_length(token_hash) = 64),
    session_id uuid        NOT NULL REFERENCES sessions (id) ON DELETE CASCADE,
    retired_at timestamptz NOT NULL
);
CREATE INDEX retired_refresh_tokens_session_idx ON retired_refresh_tokens (session_id, retired_at);

-- L2: a live session whose current pair was demonstrably used after its last rotation is confirmed now,
-- instead of on its next request. last_seen_at moves past refresh_rotated_at only through an
-- authenticated request (SessionService.authenticate). Sessions without that evidence stay unconfirmed,
-- so a phone stuck mid-retry at deploy time is not revoked.
UPDATE sessions SET refresh_confirmed_at = last_seen_at
 WHERE revoked_at IS NULL AND refresh_confirmed_at IS NULL AND refresh_rotated_at IS NOT NULL AND last_seen_at > refresh_rotated_at;
