-- Phase 11d: circles, memberships and invitations become server authority (docs/adr/0034).
-- Membership `since` is the server's clock: the joinedAt Phase 10 could only approximate on one phone.

CREATE TABLE circles (
    id              uuid PRIMARY KEY,
    display_name    text        NOT NULL CHECK (char_length(display_name) BETWEEN 1 AND 60),
    kind            text        NOT NULL CHECK (kind IN ('permanent', 'temporary')),
    expires_at      timestamptz,
    created_by      uuid        NOT NULL REFERENCES accounts (id) ON DELETE RESTRICT,
    created_at      timestamptz NOT NULL,
    lifecycle       text        NOT NULL CHECK (lifecycle IN ('active', 'expired', 'dissolved')),
    updated_at      timestamptz NOT NULL,
    CHECK ((kind = 'temporary') = (expires_at IS NOT NULL)),
    CHECK (expires_at IS NULL OR expires_at > created_at)
);
CREATE INDEX circles_expiry_idx ON circles (expires_at) WHERE kind = 'temporary' AND lifecycle = 'active';

CREATE TABLE memberships (
    circle_id       uuid        NOT NULL REFERENCES circles (id) ON DELETE CASCADE,
    account_id      uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    role            text        NOT NULL CHECK (role IN ('Owner', 'Admin', 'Member')),
    state           text        NOT NULL CHECK (state IN ('Invited', 'Pending', 'Active', 'Suspended', 'Removed', 'Left', 'Expired')),
    since           timestamptz NOT NULL,
    updated_at      timestamptz NOT NULL,
    PRIMARY KEY (circle_id, account_id)
);
CREATE INDEX memberships_account_idx ON memberships (account_id) WHERE state IN ('Invited', 'Pending', 'Active', 'Suspended');
-- Exactly one live owner per circle.
CREATE UNIQUE INDEX memberships_one_owner_idx ON memberships (circle_id) WHERE role = 'Owner' AND state IN ('Active', 'Suspended');

-- The bearer token that redeems an invitation is stored only as its SHA-256.
CREATE TABLE invitations (
    id              uuid PRIMARY KEY,
    circle_id       uuid        NOT NULL REFERENCES circles (id) ON DELETE CASCADE,
    inviter         uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    recipient       uuid        REFERENCES accounts (id) ON DELETE CASCADE,
    token_hash      text        NOT NULL CHECK (char_length(token_hash) = 64),
    created_at      timestamptz NOT NULL,
    expires_at      timestamptz NOT NULL CHECK (expires_at > created_at),
    state           text        NOT NULL CHECK (state IN ('Created', 'Pending', 'Accepted', 'Declined', 'Expired', 'Revoked')),
    max_uses        integer     NOT NULL CHECK (max_uses >= 1),
    uses            integer     NOT NULL DEFAULT 0 CHECK (uses >= 0 AND uses <= max_uses)
);
CREATE UNIQUE INDEX invitations_token_idx ON invitations (token_hash);
CREATE INDEX invitations_circle_idx ON invitations (circle_id, created_at DESC);

-- The circle's own history, in the same transaction as the change (the durable audit the client used to keep locally).
CREATE TABLE circle_events (
    id              uuid PRIMARY KEY,
    seq             bigserial   NOT NULL,
    circle_id       uuid        NOT NULL REFERENCES circles (id) ON DELETE CASCADE,
    kind            text        NOT NULL CHECK (char_length(kind) BETWEEN 1 AND 64),
    actor           uuid,
    at              timestamptz NOT NULL,
    member          uuid,
    invitation_id   uuid,
    role_from       text,
    role_to         text,
    membership_state text
);
CREATE INDEX circle_events_circle_idx ON circle_events (circle_id, seq);
