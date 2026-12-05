# Terms of use: rollout (29 Nov 2026)

The owner approved the final text (`docs/legal/terms-of-use.md`, version `2026-11-29`) on 29 Nov 2026. This is how it
reaches people. Each server step needs the owner's yes. Step 1 (backend) was done on 29 Nov and step 2 (pages) on 5 Dec; the others have not been.

## What is built (branch `feature/terms-final`)

| Part | Where | State |
|---|---|---|
| Versions and acceptances | `V032__terms.sql` (`terms_versions` seeded with `2026-11-29`, `terms_acceptances`); also allows `ContactViewed` in `moderation_actions` | Additive; not deployed |
| Status and acceptance | `GET /v1/terms` (public), `GET /v1/account/terms`, `POST /v1/account/terms/accept` | Not deployed |
| Enforcement | `CIRAVA_TERMS_ENFORCED` (default `false`). On: new messages, edits, reactions, a display name, a photo, circle names, planner items and content-posting automations wait for acceptance (403, reason `TermsNotAccepted`) | Off everywhere |
| Never gated | Reading, safety alerts and check-ins, location sharing, reports, blocks, the data export, account deletion, sign-in, calls, joining a circle, clearing your own name | Tested (`TermsFlowTest`) |
| Record | The version and time; audit event `TermsAccepted`; in the person's export as `termsAccepted`; deleted with the account | Tested |
| App | Bundled text (`assets/legal/terms-of-use.md`, a test keeps it identical to the approved file), asked once per launch while not accepted, unticked box, Accept / Not now, privacy policy link, You → Privacy & data → Terms of use | versionCode 7 |
| Website | `infra/selfhost/site/terms.html` (built by `node infra/local/build-terms-page.mjs`), `/terms` in both Caddyfiles, privacy page and index updated | Repo only |
| Moderation | `cirava-moderate contact <report-id> "<reason>"`: the reporter's email for a danger case (terms section 9), open reports only, recorded as `ContactViewed` | Wrapper and backend not deployed |

## Order (each step needs the owner's yes)

1. **Done 29 Nov 2026, 16:32 UTC, on the owner's yes:** master `585dae7` deployed (tarball sha256 `812a2dd8…`), dump
   `cirava-20261129T163137Z.dump`, rollback `prebuilt/app.prev-a09a954`. Health 200, V032 applied, `terms_versions` =
   `2026-11-29`, no acceptances, `CIRAVA_TERMS_ENFORCED` absent (off), `GET /v1/terms` public, `GET /v1/account/terms`
   401 without sign-in. The Xiaomi (v7) then showed the terms prompt on a fresh launch; nothing was accepted for the owner.
   **Resolved 30 Nov:** the Xiaomi stored no location after 16:30 UTC because the phone's own location setting was
   switched off at 16:37 UTC from the quick-settings panel (Android records the change as made by `com.android.systemui`),
   not by Cirava, adb or the server. The sharing service stayed in the foreground, and v7 said so on the map: "Location is
   turned off on this phone, so nothing can be sent." Not caused by the deploy. The setting was left for the owner.
   Original step: **Deploy the backend** with V032 (enforcement stays off). Same procedure as before: backup, `prebuilt/app.prev-<sha>`,
   `up -d --build`, health, phones still update. Rollback: previous `prebuilt/app`; V032 only adds tables and widens one
   CHECK, so the old backend runs on it unchanged.
2. **Done 5 Dec 2026, 01:27 UTC, on the owner's yes:** `site/terms.html`, `site/privacy.html`, `site/index.html` and
   `Caddyfile.funnel` (the one in use) copied from master `47a06fc`; backups `*.prev-20261205` beside each. `caddy validate`
   passed, Caddy restarted. Public `/`, `/privacy`, `/terms`, `/account-deletion` all 200; served `/terms` is byte-identical
   to the repo page (version 2026-11-29, 19 sections); no unfilled template. The live privacy page had not yet had the
   reports/blocks wording from 29 Nov; it has now. Rollback: copy each `.prev-20261205` back and restart Caddy.
   Original step: **Publish `/terms` and the updated privacy page**: copy `site/terms.html`, `site/privacy.html`, `site/index.html` and
   the Caddyfile in use, then `docker compose ... restart caddy`. Keep `.prev` copies. Until then the app's privacy link
   works and its terms are read from the app itself.
3. **Install the new wrapper** (`sudo install -o root -g root -m 0750 cirava-moderate /usr/local/sbin/cirava-moderate`)
   so `contact` is allowed.
4. **Ship versionCode 7** to testers; it asks for acceptance and records it.
5. **Turn enforcement on** only when the people using Cirava have an app that can show the terms (v7 or later):
   `CIRAVA_TERMS_ENFORCED=true` in `.env`, then `up -d`. Before that, an older app would see a refusal it can only show
   as the server's sentence ("Accept the terms of use to post…") with no way to accept. Turning it off again is the
   same edit with `false`.

## Changing the terms later

Add a row to `terms_versions` in a new migration (`material = true` asks everyone again; `false` does not), replace the
text in `docs/legal/terms-of-use.md`, copy it to the app's asset, change `TermsVersions.CURRENT`, rebuild the page,
and ship the app before (or with) the server. An app older than the server's current version cannot accept: it tells
the person to update.
