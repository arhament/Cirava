-- Phase 11c: accounts, devices, sessions, email-code and passkey ceremonies, audit (docs/adr/0033).
-- Personal data at rest is exactly: the verified email address, device names the person
-- typed or their phone reported, and passkey public keys. No IP addresses, no user agents.

CREATE TABLE accounts (
    id                      uuid PRIMARY KEY,
    email                   text        NOT NULL CHECK (char_length(email) BETWEEN 3 AND 254),
    email_verified_at       timestamptz NOT NULL,
    state                   text        NOT NULL CHECK (state IN ('active', 'locked', 'pending_deletion')),
    created_at              timestamptz NOT NULL,
    updated_at              timestamptz NOT NULL,
    locked_at               timestamptz,
    locked_reason           text,
    deletion_requested_at   timestamptz,
    deletion_scheduled_for  timestamptz
);
-- One account per address; the address is stored normalised (trimmed, lower-cased).
CREATE UNIQUE INDEX accounts_email_idx ON accounts (email);
CREATE INDEX accounts_deletion_idx ON accounts (deletion_scheduled_for) WHERE state = 'pending_deletion';

-- A device as the person recognises it. The id is app-generated per install (never a hardware id).
CREATE TABLE devices (
    account_id      uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    device_id       text        NOT NULL CHECK (device_id ~ '^[A-Za-z0-9_-]{8,64}$'),
    name            text        NOT NULL CHECK (char_length(name) <= 64),
    platform        text        NOT NULL CHECK (char_length(platform) BETWEEN 1 AND 16),
    app_version     text        NOT NULL CHECK (char_length(app_version) <= 32),
    first_seen_at   timestamptz NOT NULL,
    last_seen_at    timestamptz NOT NULL,
    PRIMARY KEY (account_id, device_id)
);

-- One row per signed-in device session. Tokens are stored only as SHA-256 hashes.
CREATE TABLE sessions (
    id                          uuid PRIMARY KEY,
    account_id                  uuid        NOT NULL,
    device_id                   text        NOT NULL,
    method                      text        NOT NULL CHECK (method IN ('Passkey', 'EmailCode', 'Google')),
    created_at                  timestamptz NOT NULL,
    last_seen_at                timestamptz NOT NULL,
    access_token_hash           text        NOT NULL CHECK (char_length(access_token_hash) = 64),
    access_expires_at           timestamptz NOT NULL,
    refresh_token_hash          text        NOT NULL CHECK (char_length(refresh_token_hash) = 64),
    refresh_expires_at          timestamptz NOT NULL,
    -- The hash the last rotation retired: presenting it again means the token was copied.
    previous_refresh_token_hash text        CHECK (char_length(previous_refresh_token_hash) = 64),
    refresh_generation          integer     NOT NULL DEFAULT 0 CHECK (refresh_generation >= 0),
    refresh_rotated_at          timestamptz,
    revoked_at                  timestamptz,
    revoked_reason              text,
    FOREIGN KEY (account_id, device_id) REFERENCES devices (account_id, device_id) ON DELETE CASCADE
);
CREATE UNIQUE INDEX sessions_access_hash_idx ON sessions (access_token_hash);
CREATE UNIQUE INDEX sessions_refresh_hash_idx ON sessions (refresh_token_hash);
CREATE INDEX sessions_previous_refresh_hash_idx ON sessions (previous_refresh_token_hash) WHERE previous_refresh_token_hash IS NOT NULL;
CREATE INDEX sessions_account_idx ON sessions (account_id, created_at DESC);

-- One-time email codes: hashed with the server pepper, short-lived, attempt-limited.
CREATE TABLE email_challenges (
    id              uuid PRIMARY KEY,
    email           text        NOT NULL,
    code_hash       text        NOT NULL CHECK (char_length(code_hash) = 64),
    device_id       text        NOT NULL,
    created_at      timestamptz NOT NULL,
    expires_at      timestamptz NOT NULL,
    attempts        integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    max_attempts    integer     NOT NULL CHECK (max_attempts >= 1),
    consumed_at     timestamptz
);
CREATE INDEX email_challenges_email_idx ON email_challenges (email, created_at DESC);
CREATE INDEX email_challenges_expires_idx ON email_challenges (expires_at);

-- WebAuthn ceremonies in flight: the challenge bytes the client must sign, once.
CREATE TABLE webauthn_challenges (
    id              uuid PRIMARY KEY,
    kind            text        NOT NULL CHECK (kind IN ('registration', 'authentication')),
    account_id      uuid        REFERENCES accounts (id) ON DELETE CASCADE,
    challenge       bytea       NOT NULL,
    device_id       text,
    created_at      timestamptz NOT NULL,
    expires_at      timestamptz NOT NULL,
    consumed_at     timestamptz
);
CREATE INDEX webauthn_challenges_expires_idx ON webauthn_challenges (expires_at);

-- Passkeys: the public half only. The private key never leaves the person's authenticator.
CREATE TABLE passkey_credentials (
    credential_id       bytea PRIMARY KEY,
    account_id          uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    name                text        NOT NULL CHECK (char_length(name) BETWEEN 1 AND 64),
    attested_credential bytea       NOT NULL,   -- aaguid + credential id + COSE public key, as the authenticator attested them
    sign_count          bigint      NOT NULL CHECK (sign_count >= 0),
    aaguid              uuid,
    transports          text[]      NOT NULL DEFAULT '{}',
    backup_eligible     boolean     NOT NULL,
    backed_up           boolean     NOT NULL,
    attestation_format  text,
    created_at          timestamptz NOT NULL,
    last_used_at        timestamptz
);
CREATE INDEX passkey_credentials_account_idx ON passkey_credentials (account_id, created_at);

-- The person's own security history. Never anyone else's, never an address.
CREATE TABLE audit_events (
    id          uuid PRIMARY KEY,
    seq         bigserial   NOT NULL,   -- total order within one clock tick
    account_id  uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    kind        text        NOT NULL CHECK (char_length(kind) BETWEEN 1 AND 64),
    at          timestamptz NOT NULL,
    device_id   text,
    method      text,
    session_id  uuid
);
CREATE INDEX audit_events_account_idx ON audit_events (account_id, at DESC, seq DESC);
