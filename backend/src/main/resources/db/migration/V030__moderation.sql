-- ---------------------------------------------------------------------------------------------
-- Moderation (2026-11-29, docs/security/blocking-policy.md M1). Decisions are taken only by the owner with the
-- server-side `moderate` command; nothing here is reachable through the public API. Every decision is a row in
-- moderation_actions (who, what, why, when), which no user can read. Additive only.
CREATE TABLE moderation_actions (
    id         uuid        PRIMARY KEY,
    report_id  uuid        REFERENCES reports (id) ON DELETE SET NULL,
    account_id uuid        REFERENCES accounts (id) ON DELETE SET NULL,
    action     text        NOT NULL CHECK (action IN ('Claim', 'Dismiss', 'Warn', 'RemovePhoto', 'ResetName', 'Restrict', 'LiftRestriction', 'Suspend', 'Unsuspend', 'Escalate')),
    reason     text        NOT NULL CHECK (char_length(reason) BETWEEN 1 AND 2000),
    moderator  text        NOT NULL CHECK (char_length(moderator) BETWEEN 1 AND 64),
    until_at   timestamptz,
    created_at timestamptz NOT NULL
);
CREATE INDEX moderation_actions_account ON moderation_actions (account_id, created_at);
CREATE INDEX moderation_actions_report ON moderation_actions (report_id);

-- A restriction for a set time: no new direct conversations, no new photo or name (2026-11-29).
CREATE TABLE account_restrictions (
    account_id uuid        PRIMARY KEY REFERENCES accounts (id) ON DELETE CASCADE,
    until_at   timestamptz NOT NULL,
    created_at timestamptz NOT NULL
);

-- Marked for outside help; the report stays open (UnderReview) until decided.
ALTER TABLE reports ADD COLUMN escalated_at timestamptz;
