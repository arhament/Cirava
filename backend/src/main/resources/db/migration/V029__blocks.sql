-- ---------------------------------------------------------------------------------------------
-- Blocks (2026-11-29, docs/security/blocking-policy.md, approved by the owner). One row per blocker and blocked
-- person. Deleted with either account; the blocker can remove it (unblock). Additive only.
CREATE TABLE blocks (
    blocker_id uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    blocked_id uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (blocker_id, blocked_id),
    CONSTRAINT blocks_not_self CHECK (blocker_id <> blocked_id)
);
CREATE INDEX blocks_blocked ON blocks (blocked_id);
