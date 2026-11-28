# Publishing Cirava on Google Play — the checklist (2026-11-02)

Every step in order, with what is already done and the exact answers to give. `DOMAIN` is the server's
name once it exists (for example `yourname.duckdns.org`). Steps marked **You** need your account, your
identity or a payment; everything else is done or is mine once you send the detail it names.

## 0. Before Play: the server (blocking)

The release app has no server until one is hosted; nothing else matters until then.

| Step | Who | State |
|---|---|---|
| A free always-on machine: Oracle Cloud Always Free (card asked for verification only). This PC cannot host — its connection is behind carrier-grade NAT (`100.114.96.1` after the router, checked 2026-11-02) | **You** | To do — `docs/ops/free-setup-guide.md` §1 |
| A name for it: a free DuckDNS subdomain pointed at the machine's public IP | **You** | To do |
| Your public operator name and contact email (shown on the privacy and deletion pages and on Play) | **You** — tell me | To do |
| Deploy `infra/selfhost`, HTTPS, `/privacy`, `/account-deletion`, assetlinks | Me, once I can reach the machine | Kit verified on a rehearsal stack |
| Firebase service-account key on the server (notifications while the app is closed) | You download it, or tell me to | To do |
| Release build pointed at `https://DOMAIN`, signed with the upload key | Me | Ready to build |

## 1. Developer account — **You**

play.google.com/console → create a developer account (personal or organisation) → US$25 once →
identity verification. A **personal account created after November 2023 must run a closed test with at
least 12 testers, opted in for 14 days in a row, before it can apply for production.** Start recruiting
testers (family and friends with Android phones and a Google account) now; it is the longest step.

## 2. Create the app

| Field | Answer |
|---|---|
| App name | Cirava |
| Default language | English (United States) |
| App or game | App |
| Free or paid | Free (membership, if ever sold, is in-app) |
| Declarations | Developer Program Policies and US export laws — **You** accept |

## 3. Set up your app (Dashboard → "Set up your app")

| Section | Answer |
|---|---|
| Privacy policy | `https://DOMAIN/privacy` |
| App access | "All or some functionality is restricted" → instructions: *Sign in with any email address you can read; Cirava emails a 6-digit code. Create a circle under Circles to try sharing, planning and messages. A second account (a second email) shows the other side of sharing and safety alerts.* No password exists to provide |
| Ads | No, the app contains no ads |
| Content rating | Category: *All other app types*. Violence, sexuality, language, controlled substances, gambling: No. **Users can interact or exchange content: Yes** (messages, calls). **Shares user location with other users: Yes**. Digital purchases: No (until Plus is on sale) |
| Target audience | 13–15, 16–17, 18 and over. **Not** under 13; do not opt into Designed for Families (`docs/privacy/children-and-families.md`) |
| News app | No |
| Data safety | `docs/privacy/play-data-safety.md`, row by row |
| Government app | No |
| Financial features | None |
| Health | None |
| Account deletion URL (inside Data safety) | `https://DOMAIN/account-deletion` |

## 4. Permission declarations (App content)

| Declaration | Answer | Needs |
|---|---|---|
| Foreground service — *location* | Continuous location sharing that the person starts, with a Stop action in its notification; used so the people they chose keep seeing them with the screen off | A short video: start sharing → notification → Stop. **You** record it on the phone (unlisted YouTube link) |
| Foreground service — *microphone*, *camera* | A voice or video call in progress | A short video of a call |
| Full-screen intent | Calling: an incoming voice or video call over the lock screen | — |
| Location permission | Foreground, and **background** for continuous sharing the person turned on (docs/adr/0054, 2026-11-28) | Background-location declaration + video before release (`play-requirements-2026-11-24.md`) |

## 5. Store listing

| Field | Source |
|---|---|
| Short and full description | `docs/store/listing-draft.md` (leave out the Plus paragraph) |
| App icon 512 × 512 | `docs/store/graphics/icon-512.png` |
| Feature graphic 1024 × 500 | `docs/store/graphics/feature-graphic.png` |
| Phone screenshots (2–8) | To take on the phone when it is free (the map screen blocks screenshots by design, so circles, safety, messages, planner and privacy) |
| Category | Lifestyle |
| Contact email | Your public contact address |
| Website | `https://DOMAIN` |

## 6. Testing tracks

1. **Internal testing** (up to 100 testers, no review wait): upload `app-release.aab`, accept **Play App
   Signing** (Google keeps the final key; ours becomes the upload key). Then copy the *App signing key
   certificate* SHA-1 and SHA-256 from *Test and release → App integrity* and send them to me: I add them
   to `assetlinks.json`, the Maps and Firebase key restrictions and `CIRAVA_WEBAUTHN_ORIGINS`. Without
   that, maps and passkeys fail on Play-installed copies.
2. **Closed testing**: at least 12 testers opted in for 14 days (personal accounts), then *Apply for
   production* and answer Google's questions about the test.
3. **Production**: staged rollout (start at 20%).

## 7. After release

- Membership (Plus) stays off: the app says plans are not on sale and gives everything free. Selling it
  later needs a payments profile and the steps in `docs/adr/0052`.
- Human checks still open: a TalkBack walkthrough (`docs/a11y/talkback-walkthrough.md`), a real
  two-phone journey (`docs/ops/device-acceptance.md`), legal review of the privacy policy, and a
  penetration test against the hosted server.
