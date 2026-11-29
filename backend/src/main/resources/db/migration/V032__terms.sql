-- ---------------------------------------------------------------------------------------------
-- Terms of use (2026-11-29, docs/legal/terms-of-use.md, approved by the owner). Additive only.
--   terms_versions: each published version. material = a change people must accept again (section 16).
--   terms_acceptances: one row per person per version accepted: the version and the time, nothing about the phone.
--     Deleted with the account.
CREATE TABLE terms_versions (
    version      text        PRIMARY KEY CHECK (char_length(version) BETWEEN 1 AND 32),
    published_at timestamptz NOT NULL,
    material     boolean     NOT NULL
);
INSERT INTO terms_versions (version, published_at, material) VALUES ('2026-11-29', '2026-11-29T00:00:00Z', true);

CREATE TABLE terms_acceptances (
    account_id  uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    version     text        NOT NULL REFERENCES terms_versions (version),
    accepted_at timestamptz NOT NULL,
    PRIMARY KEY (account_id, version)
);

-- The moderator read a reporter's email to reply in a danger case (terms section 9).
ALTER TABLE moderation_actions DROP CONSTRAINT moderation_actions_action_check;
ALTER TABLE moderation_actions ADD CONSTRAINT moderation_actions_action_check
    CHECK (action IN ('Claim', 'Dismiss', 'Warn', 'RemovePhoto', 'ResetName', 'Restrict', 'LiftRestriction', 'Suspend', 'Unsuspend', 'Escalate', 'ContactViewed'));
