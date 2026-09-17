# ADR 0029 — Messaging persistence: two record kinds, retention, owner isolation and sign-out

**Status:** Accepted (implemented in Phase 10)
**Date:** 2026-09-17

## Context

Message bodies are the most sensitive text the app will ever hold. They must survive
process death, never be readable from the file system, never be shown to a different
signed-in person, and never grow without bound. The Phase 5–9 pattern is one encrypted
record per feature under its own Keystore alias (`KeystoreRecordFile`, ADR 0012/0021);
messaging needs many records and a rule for what happens when they disagree. Room was
considered and rejected: it would add a dependency, an unencrypted-by-default store,
and a migration surface for data that fits the existing fail-closed codec pattern.

## Decision

1. **Layout.** `files/messaging/index.bin` and `files/messaging/c-<sha256(id)>.bin`,
   all under the alias `cirava.messaging.v1`, each bound to its own associated-data
   label (`cirava.messaging.index.v1`; `cirava.messaging.conversation.v1:<id>`), so a
   conversation's bytes cannot be presented as the index or as another conversation
   — proven on hardware. File names are digests: a conversation id is opaque and may
   be anything a backend issues.
2. **The index is the authority.** It holds the owner, conversations, memberships,
   read states, organization, drafts, labels, preferences, the sync cursor and the two
   lookup indexes. A conversation record holds the bounded message window, the owner's
   hidden set, the outbox of unacknowledged follow-ups and the sequence counter.
   **Message bodies never enter the index**; the only free text there is the owner's
   own unsent draft.
3. **Deterministic recovery, one rule per fault.** On bind: a conversation file the
   index does not name is deleted (orphan); an index entry whose file is missing or
   unreadable becomes a conversation with no cached messages and the unreadable file is
   deleted (`recoveries` counts it); an unreadable index is fatal — `Corrupt` or
   `KeyUnavailable`, every write refused, nothing deleted on the person's behalf,
   recovery only by the explicit "Clear conversations" action. A send writes the
   conversation file first and the index second, so the messages are durable before
   the index names anything new about them.
4. **The codec is hand-rolled and strict** (`StoredMessagingCodec` v1): every count
   bounded (10 000), every identifier length-bounded, every body bounded by
   `MessagePolicy.HARD_MAX_LENGTH` (10 000 code points) whatever the policy of the day,
   every flag exactly 0 or 1, every deviation — truncation, trailing bytes, a bad
   ordinal, a duplicate, a malformed pair key — the whole record rejected.
5. **Retention is a policy applied on load and on every write**
   (`MessagingRetentionPolicy`): newest 200 messages per conversation, 2 000 across
   the store (oldest anywhere first), 50 drafts, 500 labels; a conversation whose
   owner membership is terminal keeps **zero** messages and no outbox. A per-conversation
   write applies the store-wide bound too, so no sequence of writes can exceed it.
6. **Owner isolation.** The store binds to exactly one account. On bind, an index
   whose owner is a different account is wiped before the new owner sees anything;
   nothing is ever read or written for an unbound or foreign owner (`MessagingStorageException`).
7. **Sign-out wipes everything (decision C).** `Unauthenticated`, `Revoked`,
   `RecoveryRequired` and `Locked` wipe every file *and drop the key*, so nothing
   recovered from the directory can ever be read again; `Expired` only unbinds (the
   files stay, encrypted, for the same owner's return). This is deliberately **stricter
   than the Place, Safety and Driving records**, which survive sign-out for the same
   owner: a message is someone else's words on this phone, and a signed-out phone must
   hold none of them. The revocation path proven in Phase 9 review (refused unlink →
   truncate to zero bytes) applies to every messaging file.
8. **No plaintext anywhere.** Nothing in `files/messaging` contains an account id, a
   conversation id, a circle id, a body, a draft or a label in the clear — asserted on
   hardware over every file after a full write.

## Consequences

- The store degrades per conversation, not as a whole: one bad file costs one
  conversation's cache, and the person is told nothing was guessed.
- The bounds are structural: a hostile backend or a corrupted file cannot make the
  phone allocate an unbounded record.
- A second person signing in on the phone starts from nothing, and the first person's
  conversations are gone from it, not hidden.
- Deferred with a backend: server-side history beyond the local window, and any
  "download older messages" — the local window is a cache, not the archive.
