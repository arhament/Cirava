# Play Console data-safety answers (draft)

**Draft for the owner** (docs/adr/0051). Written from `data-inventory.md` and the code as of Phase 21,
not from intentions. Submitting the form is the owner's act; re-check it against the inventory before
every release that adds a table, a permission or a provider.

## Overview

| Question | Answer | Why |
|---|---|---|
| Does the app collect or share user data? | Yes | Location, messages, contacts entered by the user, and more (below) |
| Is all collected data encrypted in transit? | **Yes, in production only** | The API is HTTPS-only in staging and production (`BackendConfig` refuses otherwise). Local development uses HTTP on a LAN and is not a release build. |
| Can users request that data be deleted? | Yes | In the app: Privacy & data → Delete my account (7-day grace, then everything is removed — proven by `PrivacyFlowTest`). Location trail can be deleted on its own. |
| Independent security review? | No | — |

## Data types collected

"Shared" means sent to a third party. Cirava's own server is not a third party.

| Category / type | Collected | Shared | Optional | Purpose | Notes |
|---|---|---|---|---|---|
| Location — precise | Yes | No | Yes | App functionality | Only while the person shares, only to people they granted; trail kept 1 day |
| Location — approximate | Yes | No | Yes | App functionality | When the OS grants only approximate |
| Personal info — email address | Yes | **Yes** (email delivery provider, when configured) | No | Account management | Brevo sends sign-in codes in production |
| Personal info — name | Yes | No | Yes | App functionality | Emergency contacts' names the user types; no profile name exists (R11) |
| Personal info — phone number | Yes | **Yes** (SMS provider, when configured) | Yes | App functionality | Emergency contacts' numbers; no SMS provider is configured today |
| Messages — other in-app messages | Yes | No | Yes | App functionality | Conversation text |
| Audio | **No** | No | — | — | Call audio goes phone to phone and never reaches the server |
| Photos and videos | **No** | No | — | — | Call video likewise |
| App activity — other user-generated content | Yes | No | Yes | App functionality | Tasks, lists, events, announcements, automations, check-in notes |
| App activity — in-app interactions | Yes | No | No | Security, app functionality | Sign-in and security events |
| Device or other IDs | Yes | **Yes** (Firebase Cloud Messaging) | No | App functionality | Push token per session, when push is configured |
| Diagnostics | No | No | — | — | Server telemetry carries no user content (OpenTelemetry, ids only) |
| Financial info — purchase history | Yes, **only once membership is on sale** | No | Yes | App functionality | Which Plus subscription a person bought, its state and expiry, from Google Play (docs/adr/0052). Payment details stay with Google; Cirava never sees a card |

## Providers that receive data, when configured

| Provider | What it receives | Configured today |
|---|---|---|
| Firebase Cloud Messaging (Google) | A push token and a wake-up with a target id; never content | No |
| Brevo | The email address and the sign-in code | No (local sink in development) |
| Google Maps Platform | Map tiles and place searches from the phone; route requests from the server (coordinates of origin and destination) | Maps key on the phone; Routes key on the server optional |
| Anthropic (assistant) | The question, the person's own labels for members, and reduced tool results — never coordinates, account ids, messages or contact details | **No** — off until the owner configures it |
| SMS provider | Contact's phone number and alert text | No |
| TURN relay (calls) | Encrypted media packets it cannot read | No |

When the assistant or SMS is enabled, the rows above for "shared" must be re-answered.
