# ADR 0015 — Saved-place privacy and persistence

**Status:** Accepted (implemented in Phase 6)
**Date:** 2026-09-16

## Context

A saved place says where someone sleeps, studies or works. It must survive process
death (the first persisted user content in Cirava), and it must never be readable off
the device or by another member merely because they share a circle.

## Decision

1. **`Place` is Cirava's own entity**: id, owner, scope, trimmed name (1–60), coordinate,
   optional address (≤ 200), source, created/updated instants. `toString` redacts the
   coordinate. Only values with a producer exist: scope `Private`, source `UserCreated`.
   `Circle` scope and `GooglePlace` source arrive with their consent path and provider.
2. **Private by default and by rule.** `PlaceVisibility.canView` is the one place the
   rule lives: a private place is visible to its owner and nobody else. `PlaceService`
   applies ownership to every change; every refusal carries its reason. Membership in a
   circle exposes nothing.
3. **Persistence is the Phase 3 mechanism, generalised.** `KeystoreRecordFile` (a
   non-exportable AES-256-GCM Keystore key, StrongBox where offered, associated-data
   bound, atomic temp-and-rename write, `clear` removes file and key) now backs both the
   session credential and saved places, each with its own alias, label and file.
   `StoredPlacesCodec` is a versioned binary layout that rejects any deviation —
   version, count, enum ordinal, domain invariant, trailing bytes, duplicate id — as
   corrupt. **No Room, no KSP processor, no plaintext.** A list of tens of records with
   one query does not justify a database, and a database stores plaintext by default.
4. **Fail closed, never repair.** A record that fails authentication or decoding puts
   the store in `Corrupt` (or `KeyUnavailable`); nothing is read or written until the
   person explicitly chooses "Clear saved places". The tampered bytes are left as they
   are.
5. **Minimum data.** Nothing is reverse-geocoded; no history is kept; moving a place
   drops its old address rather than keeping a wrong one; deletion removes the record
   and nothing else exists to remove.

## Consequences

- Verified on the Xiaomi against the real Keystore: round trip through a fresh
  instance, ciphertext-is-not-plaintext, other-owner invisibility, delete/overwrite
  atomicity, single-bit tamper → `Corrupt` → writes refused → reset recovers,
  truncation → `Corrupt`.
- Sharing a place with a circle will need a grant-shaped consent object, reciprocity
  rules and audit — the location grant (ADR 0012) is the template.
