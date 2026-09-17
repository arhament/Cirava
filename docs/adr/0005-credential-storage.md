# ADR 0005 — Session credential storage: Android Keystore + AES-GCM + private file

**Status:** Accepted
**Date:** 2026-09-15

## Context

The session token is the one secret the client holds. It must survive process death,
must not be readable from a backup or a file copy, and must not be exposed if the
file is tampered with.

`ARCHITECTURE.md` previously named `EncryptedSharedPreferences`. That library
(`androidx.security:security-crypto`) was deprecated in April 2025 and is not a sound
choice for new code. Alternatives considered:

| Option | Assessment |
|---|---|
| `androidx.security:security-crypto` | Deprecated. Rejected. |
| DataStore + Tink | Sound, but two dependencies (three with protobuf) for one small record. Rejected for now; revisit if the store grows beyond a single session. |
| Android Keystore key + AES-GCM + app-private file | **Chosen.** No dependency. The key is hardware-backed and non-exportable; GCM makes tampering a detected failure; the file is atomically replaced. |
| Plain SharedPreferences / file | Rejected outright for credentials. Used only for the non-sensitive onboarding flag. |

## Decision

`KeystoreCredentialStore`:

- AES-256 key in `AndroidKeyStore`, StrongBox-backed when the device offers it (falls
  back to TEE when `StrongBoxUnavailableException` is thrown). Key material never
  enters app memory.
- AES/GCM/NoPadding with a random IV per write and a 128-bit tag. Ciphertext is bound
  to a fixed associated-data label so a blob from another purpose or version cannot be
  presented as a session.
- Record layout is a hand-rolled, versioned binary codec applied before encryption.
  Every decode failure maps to `CredentialStoreException.Corrupt`.
- File written to `filesDir/identity/session.bin` via temp file + atomic rename, with
  the temp file fsynced before the rename and the directory after it, so a power loss
  leaves the previous record or the new one — never an empty file.
- `clear()` deletes the file first and unconditionally, then the key (best effort), so
  a recovered copy of an old file cannot be decrypted after sign-out and a keystore
  that refuses to delete an entry can never keep someone signed in.
- `allowBackup=false` and deny-all extraction rules (Phase 1-R) keep the file out of
  cloud backup and device transfer.

Failure policy: the repository treats any `CredentialStoreException` as "sign the user
out" — wipe and report `Unauthenticated`. A session that cannot be verified is not a
session. The same holds for *any* other exception the platform produces while reading
(vendor keystores throw `IllegalBlockSizeException` over an invalid key blob, or a bare
`ProviderException`): `KeystoreRecordFile` maps every `GeneralSecurityException`,
`ProviderException` and keystore `IOException` to `KeyUnavailable`, and the repository
fails closed on anything that still escapes. Launch never crashes on the keystore; local
sign-out always succeeds, because the state is dropped before the store is touched.

## Consequences

- No new production dependency.
- Verified on the physical Xiaomi: round trip, ciphertext is not plaintext, bit-flip
  and truncation are reported as `Corrupt`, clear removes file and key, and an old file
  restored after clear does not decrypt.
- A lock-screen change can invalidate Keystore keys on some devices, which surfaces as
  `KeyUnavailable` and results in a sign-out. Acceptable; documented in SECURITY.md.
- StrongBox availability on the current test device is recorded in TESTING.md when
  known; the code path does not depend on it.
