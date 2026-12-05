# Play Console data-safety answers

Written from `data-inventory.md` and the code (re-checked 2026-11-02: display names, driving presence,
Firebase and Brevo configured, public deletion page; 2026-11-29: profile photos, battery level, recent places,
the on-phone geocoder). Submitting the form is the owner's act; re-check it
before every release that adds a table, a permission or a provider.

**"Shared"** in Play's sense excludes transfers to a *service provider* that processes data on Cirava's
behalf (Firebase Cloud Messaging, Brevo, Google Maps Platform, the hosting provider). None of today's
providers uses the data for its own purposes on Cirava's instructions, so nothing below is "shared".
Re-answer if an assistant or SMS provider is turned on.

## Overview

| Question | Answer | Why |
|---|---|---|
| Does the app collect or share any of the required user data types? | Yes | Location, email, messages and more (below) |
| Is all user data collected by the app encrypted in transit? | Yes | Release builds are HTTPS-only (network security config; the build refuses a non-HTTPS address); production `BackendConfig` refuses to run without TLS |
| Do you provide a way for users to request that their data is deleted? | Yes | In the app (You → Account & security → Delete my account; 7-day grace, then removed — `PrivacyFlowTest`) and on the web: `https://DOMAIN/account-deletion` |
| Account deletion URL (separate field) | `https://DOMAIN/account-deletion` | Served by `infra/selfhost/site` |
| Independent security review (MASA) | No | Optional; not done |

## Data types

| Category / type | Collected | Shared | Processed ephemerally | Required or optional | Purposes |
|---|---|---|---|---|---|
| Location — Approximate location | Yes | No | No | Optional | App functionality |
| Location — Precise location | Yes | No | No | Optional | App functionality |
| Personal info — Name | Yes | No | No | Optional | App functionality (a person's own display name; names of emergency contacts they add) |
| Personal info — Email address | Yes | No | No | Required | Account management, App functionality (emergency contacts' emails), Security (sign-in codes) |
| Personal info — Phone number | Yes | No | No | Optional | App functionality (emergency contacts' numbers) |
| Financial info — Purchase history | Yes | No | No | Optional | App functionality (which membership was bought; only once Plus is on sale) — answer **No** until then |
| Photos and videos — Photos | Yes | No | No | Optional | App functionality (a person's own profile photo, shown to their circles) |
| Messages — Other in-app messages | Yes | No | No | Optional | App functionality |
| App activity — App interactions | Yes | No | No | Required | App functionality, Security (sign-ins, who viewed your location, safety alerts) |
| App activity — Other user-generated content | Yes | No | No | Optional | App functionality (tasks, lists, birthdays, announcements, gatherings, check-in notes, trips, automations) |
| App activity — Other actions | Yes | No | No | Optional | App functionality (drive summaries: times and distance; whether someone is driving) |
| Device or other IDs | Yes | No | No | Required | App functionality (device id per install; push token) |

Reports (2026-11-29): the report, the reporter's optional words and a copy of the reported message, name or photo are
"App activity — Other user-generated content" and "Messages" / "Photos" already declared above; purpose **App
functionality** and **Fraud prevention, security and compliance**. Blocks are "App activity — App interactions",
same purposes. Owner to confirm the added purpose on those rows.

Battery level and charging (sent with each position, seen under the same grant) is not one of Play's data types;
it is part of the location feature and described in the privacy policy.

Not collected: audio and video (calls are end-to-end between phones; a relay passes encrypted packets
it cannot read), files, contacts book, calendar, health, web history, installed apps,
diagnostics or crash logs (no crash reporting in the app), advertising ID.

## Providers (service providers, not "sharing")

| Provider | What it receives | Configured |
|---|---|---|
| Firebase Cloud Messaging (Google) | A push token; data-only wake-ups with ids, never content (`FcmPushSender`) | App: yes. Server: needs the service-account key |
| Brevo | Email address and the sign-in code; an emergency contact's email address with the owner's name and email, in the notice and alert emails to contacts who don't use Cirava (never a location; branch of 5 Dec 2026) | Yes |
| Google Maps Platform | Map tiles, place searches and navigation from the phone; route requests from the server | Yes (restricted keys) |
| Android geocoder (Google Play services on most phones) | A rounded position of a person the viewer may already see, to name the street; nothing else | Yes (no key; part of Android) |
| Hosting provider | Stores the server's database | When the server exists |
| TURN relay (ours, coturn) | Encrypted call media it cannot read | Built into `infra/selfhost` |
| Anthropic (assistant) | The question and reduced circle information — never coordinates, ids, messages or contact details | **No** — re-answer before enabling |
| SMS provider | A contact's phone number and the alert text | **No** — re-answer before enabling |
