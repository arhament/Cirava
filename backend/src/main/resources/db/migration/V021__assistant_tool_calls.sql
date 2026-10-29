-- ---------------------------------------------------------------------------------------------
-- The assistant's audit (docs/adr/0049 decision 8): which tool ran, for whom, in which circle, and
-- how it ended. Deliberately nothing else — no input, no output, no question, no answer. A record of
-- what a family asked an AI about each other is a dataset nobody asked us to keep, so it does not
-- exist; this table answers "did the assistant read X for Y" and nothing about what it read.
--
-- Kept 30 days (AssistantLimits.AUDIT_RETENTION_DAYS) by the five-minute upkeep pass.
CREATE TABLE assistant_tool_calls (
    id          bigserial   PRIMARY KEY,
    account_id  uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    -- ON DELETE CASCADE: a dissolved circle's reads have nothing left to be audited against.
    circle_id   uuid        NOT NULL REFERENCES circles (id) ON DELETE CASCADE,
    tool        text        NOT NULL CHECK (char_length(tool) BETWEEN 1 AND 64),
    outcome     text        NOT NULL CHECK (outcome IN ('ok', 'denied', 'invalid', 'failed')),
    called_at   timestamptz NOT NULL
);

-- The two access paths: one person's recent calls (an export or an inquiry), and the retention sweep.
CREATE INDEX assistant_tool_calls_account_idx ON assistant_tool_calls (account_id, called_at DESC);
CREATE INDEX assistant_tool_calls_retention_idx ON assistant_tool_calls (called_at);
