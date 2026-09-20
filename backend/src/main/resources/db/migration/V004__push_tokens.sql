-- Phase 11e: push tokens (docs/adr/0036).
-- One token per signed-in session. A token is the platform's address for one app install;
-- it is not a credential to the account, but it lets whoever holds the server's FCM
-- credentials wake that phone, so it is never logged and dies with its session.

CREATE TABLE push_tokens (
    session_id      uuid        PRIMARY KEY REFERENCES sessions (id) ON DELETE CASCADE,
    account_id      uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    platform        text        NOT NULL CHECK (platform IN ('fcm')),
    token           text        NOT NULL CHECK (char_length(token) BETWEEN 1 AND 4096),
    registered_at   timestamptz NOT NULL,
    updated_at      timestamptz NOT NULL
);
-- A token names one install: if it re-registers under a new session, the old row goes.
CREATE UNIQUE INDEX push_tokens_token_idx ON push_tokens (token);
CREATE INDEX push_tokens_account_idx ON push_tokens (account_id);
