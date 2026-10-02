-- Phase 17 (docs/adr/0046): automation rules, their versions, and what they did.
--
-- Four tables, each justified by an access path rather than by symmetry:
--   automations            the rule as it is now, and what the scheduler needs to find it
--   automation_versions    what a rule looked like when an execution was authorized against it
--   automation_executions  one row per (rule, version, fact) — the idempotency constraint itself
--   automation_cooldowns   "not again until", which is a different question from "already done"
--
-- No coordinate anywhere, and no rule text in any index or log. A rule is a sentence about a
-- family's habits (ADR 0025's line, held again).

-- ---------------------------------------------------------------------------------------------
CREATE TABLE automations (
    id              uuid        PRIMARY KEY,
    -- The author. Editing and deleting are theirs and nobody else's — not an admin's, not the
    -- circle owner's. NOT ON DELETE CASCADE by accident: see the trigger-free note below.
    owner           uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    -- Whose facts the rule listens to. Usually the owner; on a circle rule it may be another
    -- member, which is why execution re-checks that member's standing every time.
    subject         uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    -- Null for a personal rule, which has no circle at all. A circle rule dies with its circle.
    circle_id       uuid        REFERENCES circles (id) ON DELETE CASCADE,
    -- The trigger's discriminator, denormalised out of the payload *because the scheduler selects on
    -- it*: a fact picks candidates by kind, and that must be an index lookup rather than a scan over
    -- every rule's JSON (docs/adr/0046 §49).
    trigger_type    text        NOT NULL CHECK (char_length(trigger_type) BETWEEN 1 AND 48),
    -- The rule itself: trigger parameters, conditions and action, as the shared domain encodes it.
    -- Opaque to SQL on purpose — the database has no business understanding a rule, and a schema
    -- that modelled every condition as a column would have to change for every new one.
    definition      jsonb       NOT NULL,
    enabled         boolean     NOT NULL DEFAULT true,
    version         integer     NOT NULL DEFAULT 1 CHECK (version >= 1),
    cooldown_seconds integer    NOT NULL DEFAULT 600 CHECK (cooldown_seconds >= 0),
    -- When the scheduler should look at this rule again. Null for a rule that only reacts to facts;
    -- set for a time trigger, so the five-minute pass can find what is due with one indexed read
    -- instead of evaluating every rule.
    next_evaluation_at timestamptz,
    created_at      timestamptz NOT NULL,
    updated_at      timestamptz NOT NULL,
    -- A personal rule cannot reach anybody else, so its subject must be its owner. Enforced here as
    -- well as in the domain, because the domain is not the only thing that can write a row.
    CONSTRAINT automations_personal_subject_check CHECK (circle_id IS NOT NULL OR owner = subject)
);

-- The access paths from §49, and only those.
-- A fact arriving: candidates are (circle, trigger type, enabled) or (subject, trigger type, enabled).
CREATE INDEX automations_circle_trigger_idx ON automations (circle_id, trigger_type) WHERE enabled;
CREATE INDEX automations_subject_trigger_idx ON automations (subject, trigger_type) WHERE enabled;
-- A person opening the automations screen.
CREATE INDEX automations_owner_idx ON automations (owner, created_at DESC);
-- The scheduler's own query: what is due. Partial, so a table of reactive rules costs it nothing.
CREATE INDEX automations_due_idx ON automations (next_evaluation_at) WHERE enabled AND next_evaluation_at IS NOT NULL;

-- ---------------------------------------------------------------------------------------------
-- What a rule looked like at a version.
--
-- Needed because an execution is authorized against the rule as it was, and a rule edited while an
-- execution is in flight must not change what that execution was allowed to do. Keeping the old
-- definition also makes an execution record readable afterwards: "this fired" is useless without
-- "this is what it said at the time".
CREATE TABLE automation_versions (
    automation_id   uuid        NOT NULL REFERENCES automations (id) ON DELETE CASCADE,
    version         integer     NOT NULL CHECK (version >= 1),
    definition      jsonb       NOT NULL,
    trigger_type    text        NOT NULL,
    created_at      timestamptz NOT NULL,
    PRIMARY KEY (automation_id, version)
);

-- ---------------------------------------------------------------------------------------------
-- One row per (rule, version, fact). The PRIMARY KEY *is* the idempotency guarantee.
--
-- The same trick V011 used for messages, and for the same reason: a retry, a redelivered push or two
-- instances of the maintenance pass cannot produce two notifications, because the database will not
-- let them. Care is not a mechanism.
CREATE TABLE automation_executions (
    automation_id   uuid        NOT NULL REFERENCES automations (id) ON DELETE CASCADE,
    version         integer     NOT NULL,
    -- The fact's own stable id. Not a foreign key: facts are not stored, they are observed.
    fact_id         text        NOT NULL CHECK (char_length(fact_id) BETWEEN 1 AND 128),
    -- 'Executed', or the skip reason the engine gave. A denial is recorded, never swallowed: "it was
    -- refused" is the answer to "why did nothing happen", and the two-device gate reads it.
    outcome         text        NOT NULL CHECK (char_length(outcome) BETWEEN 1 AND 48),
    -- The chain this execution belonged to and how deep it was, so a loop can be followed afterwards.
    chain_id        text        NOT NULL CHECK (char_length(chain_id) BETWEEN 1 AND 128),
    depth           integer     NOT NULL CHECK (depth >= 0),
    at              timestamptz NOT NULL,
    PRIMARY KEY (automation_id, version, fact_id)
);

-- A person reading "what did this rule do", newest first.
CREATE INDEX automation_executions_history_idx ON automation_executions (automation_id, at DESC);
-- The retention sweep.
CREATE INDEX automation_executions_age_idx ON automation_executions (at);

-- ---------------------------------------------------------------------------------------------
-- "Not again until." Separate from the execution record on purpose: "we already did this for that
-- fact" and "we are deliberately not doing it again yet" are different statements, and smuggling the
-- second into the first's uniqueness key would make a cooldown look like a duplicate.
CREATE TABLE automation_cooldowns (
    automation_id   uuid        PRIMARY KEY REFERENCES automations (id) ON DELETE CASCADE,
    last_run_at     timestamptz NOT NULL
);
