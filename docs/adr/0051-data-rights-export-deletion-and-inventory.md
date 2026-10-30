# ADR 0051 — Data rights: one inventory, a complete export, a deletion that is proven

**Status:** Accepted (Phase 21).
**Date:** 2026-10-30

## Context

Before this phase a person could schedule their account's deletion and, after the grace period, the
account row was deleted and foreign keys cascaded. Nothing proved the cascade reached everything —
several tables hold account ids with no foreign key at all — there was no export, no place in the
app that said what the server keeps, and no privacy policy or Play data-safety answers to check
against the code.

## Decision

1. **One inventory, enforced.** `docs/privacy/data-inventory.md` lists every table: what it holds,
   whose it is, how long it is kept, what account deletion does to it, and whether the export
   includes it. `DataInventoryTest` fails when a table exists that the inventory does not name, or
   the inventory names one that does not exist — a new table cannot ship unclassified.
2. **Export is the person's own data, in one document.** `GET /v1/account/export` returns JSON with
   a section per kind of data: account, devices, sessions, passkeys (names and dates), security
   events, circles and their events about the person, invitations they sent, location sharing they
   gave and received, their latest location and trail, who viewed their location (the access log),
   trips, gatherings, tasks, lists, birthdays, announcements, conversations and **the messages they
   wrote** (not other people's), reactions, safety sessions, alerts and acknowledgements, emergency
   contacts they listed and the people who listed them, driving summaries, automations with their
   versions and executions, calls, and the assistant's audit. Never included: token or code hashes,
   passkey key material, push tokens (a delivery address only the push service can use), session
   descriptions (they are gone after a call), or anything that is another person's. Five exports per
   hour per account.
3. **Deletion is proven, not assumed.** `AccountDeletionPropagationTest` gives an account data in as
   many tables as the product can reach, lets the grace period pass, runs the purge, then searches
   **every column of every table** — uuid, text and jsonb — for the account's id and email. Any hit
   must be listed in the inventory as an accepted remainder with its reason, or the test fails.
   Where it found remainders with no reason to exist they were fixed here (below).
4. **What a person can see and do in the app** — "Privacy & data": what the server keeps (counts per
   kind, with each kind's retention), download my data (saved where the person chooses), delete my
   location trail, delete my account (with the grace period stated, and that signing in again within
   it cancels). Served by `GET /v1/account/privacy`.
5. **Consent records** are the rows that already are consent: location grants (who, to whom, when,
   until when, revoked when), trip and gathering shares, emergency-contact verification, and the
   permission each Android prompt recorded on the phone. They are in the export with their times.
6. **Policy texts are drafts the owner must approve.** `docs/privacy/privacy-policy-draft.md` and
   `docs/privacy/play-data-safety.md` are written from the inventory, not from intentions; neither is
   legal advice, and publishing either is the owner's act. The children/families review
   (`docs/privacy/children-and-families.md`) records the decision the owner must make: Cirava has no
   age gate today and must not be listed for children until it has one.

7. **No deletion announcement.** ADR 0033 put an `AccountDeleted` event on the outbox. Nothing ever
   consumed it, and an event naming the account is itself a trace of it; the purge now writes none and
   removes the account's earlier events (`AccountCreated`, `AccountDeletionScheduled`). If a
   downstream system ever needs telling, it gets its own decision with a bounded lifetime.

## Consequences

- The inventory is now part of every schema change.
- Remainders after deletion are named and justified in one place, so "we delete everything" is a
  checked statement rather than a hope.
