-- ---------------------------------------------------------------------------------------------
-- Calls (docs/adr/0050): one row per call between the two members of a direct conversation.
--
-- The media never comes here; this is the call's state and the two session descriptions the phones
-- exchange to connect. A description carries network addresses, so it is kept only while the call
-- can still be answered or is live, and the CHECK below makes "ended and still holding one"
-- impossible rather than merely unintended. History is kept 30 days by the upkeep pass.
CREATE TABLE calls (
    id               uuid        PRIMARY KEY,
    conversation_id  uuid        NOT NULL REFERENCES conversations (id) ON DELETE CASCADE,
    caller           uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    callee           uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    media            text        NOT NULL CHECK (media IN ('Audio', 'Video')),
    state            text        NOT NULL CHECK (state IN ('Ringing', 'Active', 'Declined', 'Cancelled', 'Missed', 'Ended', 'Lost', 'Failed')),
    offer_sdp        text        CHECK (offer_sdp IS NULL OR char_length(offer_sdp) <= 32768),
    answer_sdp       text        CHECK (answer_sdp IS NULL OR char_length(answer_sdp) <= 32768),
    created_at       timestamptz NOT NULL,
    answered_at      timestamptz,
    ended_at         timestamptz,
    -- ON DELETE SET NULL: deleting the account that hung up must not delete the other person's record of the call.
    ended_by         uuid        REFERENCES accounts (id) ON DELETE SET NULL,
    -- The last time each phone confirmed a live call (heartbeat). Neither for 60 s means Lost.
    caller_seen_at   timestamptz,
    callee_seen_at   timestamptz,
    CONSTRAINT calls_two_people CHECK (caller <> callee),
    CONSTRAINT calls_descriptions_only_while_live CHECK (state IN ('Ringing', 'Active') OR (offer_sdp IS NULL AND answer_sdp IS NULL)),
    CONSTRAINT calls_answer_only_once_answered CHECK (answer_sdp IS NULL OR state = 'Active'),
    CONSTRAINT calls_ended_has_time CHECK (state IN ('Ringing', 'Active') OR ended_at IS NOT NULL)
);

-- A person's history newest-first (either side), the live-call checks, and the retention sweep.
CREATE INDEX calls_caller_idx ON calls (caller, created_at DESC);
CREATE INDEX calls_callee_idx ON calls (callee, created_at DESC);
CREATE INDEX calls_live_idx ON calls (state, created_at) WHERE state IN ('Ringing', 'Active');
CREATE INDEX calls_retention_idx ON calls (created_at);
