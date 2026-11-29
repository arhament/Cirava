# Trust and safety: deploy and device verification, 29 Nov 2026

Branch `feature/trust-and-safety` (not merged into master). Owner approved the deploy and the device checks.

## Deploy

| | |
|---|---|
| Backend | `4a75fe6`, deployed 11:2x UTC; migrations V028 (reports), V029 (blocks), V030 (moderation) applied; `backend.started profile=Production`; `/health/ready` 200 locally and publicly |
| Backup and rollback | Dump `cirava-20261129T111956Z.dump`; previous build kept as `prebuilt/app.prev-c21cc02` |
| Public surface | `GET /v1/blocks`, `POST /v1/reports` → 401 without a session; `/v1/moderation` → 404; `GET /v1/reports` → 405 |
| Production configuration | Unchanged. `CIRAVA_MODERATORS` was **not** added to `.env`; the tool was run with it passed to the one command |
| Test app | Release-signed test APKs `4a75fe6` then `5cd312d` (versionCode 6, not a candidate) on both phones, data kept |

## On the phones

| Check | Result |
|---|---|
| Report a person (Xiaomi → Tehmina) | **Device verified.** More → Report Tehmina; choices "This person / Their name" (no photo offered: she has none); reasons; optional words; review ("Tehmina won't be told who reported them"); "Report sent" with the emergency-number line. Server: one report, Person, Other, Submitted, with the words. The server log names only the report id and kind (the words appear 0 times) |
| Moderation tool | **Device-side verified on the server.** `queue`, `show` (evidence, both histories), a non-moderator refused, `decide … Dismiss` → Dismissed with the reason and moderator recorded. The test report stays until its 180-day retention ends |
| Block (Xiaomi blocks Tehmina) | **Device verified.** The dialog listed every effect, including "You'll stop sharing your location with Tehmina" (only because the owner was sharing). Server: block row; the owner's grant to her revoked with a `ShareRevoked` audit; `PersonBlocked` security event. Infinix: the owner's pin gone, row "Arham · Not sharing with you" (no mention of a block); a direct message from the Infinix showed "Couldn't send · you can't send here any more" and the server stored nothing; the test message was then deleted from her phone ("Delete for me") |
| **Defect found and fixed (T-D1)** | After confirming Block, the dialog turned into "Unblock Tehmina?" (it re-read the changed list), one tap from undoing the block. Fixed in `5cd312d`: the mode is fixed when the dialog opens. Re-verified: "Tehmina is blocked" with only OK; the second time the location line was correctly absent (the owner no longer shared) |
| Unblock | **Device verified** from You → Blocked people ("You haven't blocked anyone." after) and from the person screen's menu; "Your location stays private … until you choose to share it again"; server: block row gone, `PersonUnblocked`, no grant restored by itself |
| Restored state | Owner → Tehmina: "Until I stop" again (new grant 11:50:42); Tehmina → owner untouched; no blocks; no photos; both phones see each other with battery |

## Not verified on a phone

Reporting a message, a photo or a name (no photo exists; no message from Tehmina was reported); blocking from conversation
settings; the "Also report" path; restrictions, warnings and suspensions (tested against a real database only, not on
these accounts); terms of use (not built: waits for the owner's legal text).
