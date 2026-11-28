# Two-phone run, 28 November 2026 (partial)

Phone A: the owner's Xiaomi, the owner's account. Phone B: the Infinix X6885, a second real account (not named here).
Both on release 1.0 (5), both on Wi-Fi on one desk, both driven over adb by Claude. Not a pocket test, not two
networks. **Not complete**: rows below are the only ones run.

| Row | Result | Seen |
|---|---|---|
| A2 invite by link | **Pass, with a defect** | Join, banner on A "Someone joined Test" ≤ 4 s; A confirms; B active ≤ 2 s, sees "Arham · Owner". **Defect:** opening the `cirava://join/…` link opens the join screen with an **empty** field (the link is marked used and that clears the field: `CiravaNavHost.kt` around line 434 with `JoinCircleScreen`'s `rememberSaveable(initialLink)`); pasting by hand works. Not fixed yet |
| E12 joiner shown to owner | Pass | "Member 065b82 · Awaiting confirmation" (B has no display name; fallback is correct) |
| B1 share precise, 1 hour | Pass, slow | Banner on A ≤ 1 s; the position appeared on A's map 1.5–2.7 min after sharing began, honest age. A's circle screen still said "you can't see theirs" (stale) |
| B2 switch to approximate | Pass, slow | A showed "approximate" about 6 min later: a stationary phone uploads only every 5–10 min, so A kept the earlier precise point until then |
| B5 stop sharing | Pass | A: marker gone, "Stopped sharing". B: "Not sharing", but still lists the 1-hour grant to A (wording issue) |
| C1 messages (3 + 2) | Pass | In order, once, ≤ 3 s, in-app banners on the open app. "Read" not shown: read receipts are off by default (by design) |
| D1 gathering invite | Pass | B told "You're invited to something. A gathering in Test." ≤ 5 s |

Not run yet: the rest of A–H, including safety (to be raised only from phone B, whose account has no emergency
contacts; server SMS is off), driving, calls, background and locked states.

Signing, 28 Nov: password changed by the owner; checked read-only: new password opens the keystore and signs, certificate
SHA-256 `86:AB:C2:57:…:D2:79` unchanged, backup keystore identical, both settings files agree, `.previous` exists (opening
it needs the old password), password found in no Git object, log, transcript or build output. A versionCode 6 release
built and signed with it; it is **not** the final AAB (join-link fix pending), not audited, not archived.
