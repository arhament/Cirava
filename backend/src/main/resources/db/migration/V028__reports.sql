-- ---------------------------------------------------------------------------------------------
-- Reports (2026-11-29, docs/security/trust-and-safety-audit.md). A person reports another person, a message, a
-- profile photo or a name. The report keeps its own copy of exactly what was reported (the evidence), so a sender
-- deleting the message or their account cannot erase a threat before it is reviewed. Read only by the moderator
-- (server-side tool); never returned to the reported person. Closed reports are deleted 180 days after closing
-- (owner, R1), evidence and reporter id with them. Additive only: no existing table changes.
CREATE TABLE reports (
    id               uuid        PRIMARY KEY,
    reporter_id      uuid        REFERENCES accounts (id) ON DELETE SET NULL,
    client_report_id uuid        NOT NULL,
    subject_id       uuid        REFERENCES accounts (id) ON DELETE SET NULL,
    target           text        NOT NULL CHECK (target IN ('Person', 'Message', 'ProfilePhoto', 'DisplayName')),
    reason           text        NOT NULL CHECK (reason IN ('Harassment', 'Threats', 'AbusiveContent', 'Spam', 'Impersonation', 'InappropriatePhoto', 'SafetyConcern', 'Other')),
    details          text        CHECK (details IS NULL OR char_length(details) BETWEEN 1 AND 1000),
    conversation_id  uuid,
    message_id       uuid,
    evidence_text    text        CHECK (evidence_text IS NULL OR char_length(evidence_text) <= 10000),
    evidence_at      timestamptz,
    evidence_photo   bytea       CHECK (evidence_photo IS NULL OR octet_length(evidence_photo) <= 131072),
    status           text        NOT NULL CHECK (status IN ('Submitted', 'UnderReview', 'Actioned', 'Dismissed')),
    created_at       timestamptz NOT NULL,
    updated_at       timestamptz NOT NULL,
    closed_at        timestamptz,
    CONSTRAINT reports_closed_has_time CHECK ((status IN ('Actioned', 'Dismissed')) = (closed_at IS NOT NULL)),
    CONSTRAINT reports_message_named CHECK ((target = 'Message') = (message_id IS NOT NULL AND conversation_id IS NOT NULL))
);

-- A retry is the same report; one open report per reporter and reported thing.
CREATE UNIQUE INDEX reports_client_id ON reports (reporter_id, client_report_id);
CREATE UNIQUE INDEX reports_one_open ON reports (reporter_id, target, subject_id, coalesce(message_id, '00000000-0000-0000-0000-000000000000'::uuid)) WHERE closed_at IS NULL;
CREATE INDEX reports_queue ON reports (created_at) WHERE closed_at IS NULL;
CREATE INDEX reports_subject ON reports (subject_id);
CREATE INDEX reports_closed ON reports (closed_at) WHERE closed_at IS NOT NULL;
