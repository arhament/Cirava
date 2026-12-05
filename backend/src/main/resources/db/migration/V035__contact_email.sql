-- Emergency contacts by email (5 Dec 2026, docs/product/cirava-vs-life360.md gap 1).
--
-- Until now a contact who does not use Cirava and has no SMS-capable deployment behind their number was
-- reached by nothing: an email address was stored and never used. Email is the one outbound channel the
-- hosted deployment already has (sign-in codes go through it), so it now carries safety alerts too.
--
-- Numbered V035 on purpose: V033 and V034 belong to the refresh-token work on another branch, which is
-- expected to reach production first. This migration touches none of their tables.
--
-- WHAT IS STORED, AND WHY ONLY HASHES
--
-- The people these rows are about are not Cirava users and never agreed to anything. What the server
-- keeps about them beyond the owner's own contact row is the minimum that makes "stop emailing me"
-- work: a SHA-256 of the normalised address, never the address itself.

-- When the one-time "you were added as an emergency contact" notice went, and to which address (by
-- hash), so a changed address is told once more and an unchanged one never twice.
ALTER TABLE emergency_contacts
    ADD COLUMN email_notice_hash text CHECK (email_notice_hash IS NULL OR char_length(email_notice_hash) = 64),
    ADD COLUMN email_notice_at   timestamptz,
    ADD CHECK ((email_notice_hash IS NULL) = (email_notice_at IS NULL));

-- One random token per email sent; the link in that email carries the token, the table only its hash.
-- A token reaches exactly one address and grants exactly one thing: stopping (or restarting) Cirava's
-- emergency emails to it.
CREATE TABLE contact_email_tokens (
    token_hash  text        PRIMARY KEY CHECK (char_length(token_hash) = 64),
    email_hash  text        NOT NULL CHECK (char_length(email_hash) = 64),
    created_at  timestamptz NOT NULL
);
CREATE INDEX contact_email_tokens_created_idx ON contact_email_tokens (created_at);

-- Addresses that asked not to receive Cirava emergency emails. Kept for as long as the request stands:
-- forgetting it would start emailing somebody who said stop.
CREATE TABLE contact_email_stops (
    email_hash  text        PRIMARY KEY CHECK (char_length(email_hash) = 64),
    stopped_at  timestamptz NOT NULL
);
