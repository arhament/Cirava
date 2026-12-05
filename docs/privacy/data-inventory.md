# Data inventory

Every table on Cirava's server (docs/adr/0051). `PrivacyFlowTest` fails if a table exists that is not
listed here, or one listed here does not exist. "Deletion" is what happens when an account is deleted
after its grace period (`AccountService.purgeDueDeletions`). "Export" is the section of
`GET /v1/account/export` that carries it, or why it is not exported.

What the phone keeps (encrypted with a Keystore key, wiped at sign-out) is listed at the end.

## Server tables

| Table | Holds | Whose | Kept | Deletion | Export |
|---|---|---|---|---|---|
| `accounts` | Email address, optional display name (visible to active circle-mates, to an owner or admin asked to confirm the person, and to somebody they asked to be their emergency contact; docs/adr/0053), state, deletion schedule | The person | Until deleted | Deleted (the root of every cascade) | `account` |
| `devices` | Device id, name, platform, app version, first/last seen | The person | Until deleted | Cascade | `devices` |
| `sessions` | Sign-in sessions: device, method, times; **hashes** of tokens | The person | Until revoked and expired | Cascade | `sessions` (no hashes) |
| `email_challenges` | Email address and a **hash** of the sign-in code | Whoever asked for a code | 10 min, then purged | Deleted for the account's email at purge | Not exported (a hash of a used code) |
| `webauthn_challenges` | Passkey ceremony challenges | The person | Minutes, then purged | Cascade | Not exported (single-use random bytes) |
| `passkey_credentials` | Passkey public key material, name, dates | The person | Until removed | Cascade | `passkeys` (name and dates only) |
| `audit_events` | Security events: sign-ins, revocations, deletion requests | The person | Until deleted | Cascade | `securityEvents` |
| `push_tokens` | Push delivery token per session | The person | Until the session ends | Cascade | `pushRegistrations` (platform and dates; the token is a delivery address only the push service can use) |
| `idempotency_keys` | Replayable responses to writes, keyed by account | The person | 24 hours | Deleted at purge where keyed by the account or mentioning it | Not exported (copies of responses already exported elsewhere) |
| `outbox_events` | Pending events: ids only, never content | Shared | 7 days after delivery; dead letters 30 days | Events naming the account deleted at purge | Not exported (delivery machinery) |
| `circles` | Circle name, kind, lifecycle, creator | The circle | Until 30 days after it is dissolved, then deleted with everything in it (memberships, invitations, history, planner, conversation, location permissions, automations) | Kept for the other members; the creator column set to the former-account marker (the nil UUID) | Via `circles` |
| `memberships` | Who is in a circle, role, state | The person and the circle | Until removed | Cascade | `circles` |
| `invitations` | Invitations: inviter, recipient, **hash** of the token | Inviter and circle | Until used, revoked or expired | Cascade (inviter or recipient) | `invitationsSent` (no hash) |
| `circle_events` | A circle's history: who joined, left, changed role | The circle | Until 30 days after the circle is dissolved | The person's id cleared (NULL) from events they took part in; the events stay as the circle's history | `circleEventsAboutYou` |
| `blocks` | Who a person blocked and since when (2026-11-29, `docs/security/blocking-policy.md`) | The blocker | Until unblocked | Cascade (either account) | `peopleYouBlocked` (never in the blocked person's export) |
| `moderation_actions` | Each moderation decision: report, account, action, the moderator's reason, who decided, when (2026-11-29); also `ContactViewed`, when the moderator read a reporter's email to reply in a danger case (recorded against the reporter, never exported). Never readable through the API | The reported account (decisions about them) | With their report: while it is open, and 180 days after it closes; records without a report 180 days; a suspension while the account stays suspended | Account id set to null; deleted with the 180-day rule | `moderationDecisionsAboutYou`: decisions on your own account (action, general reason, until, when); never dismissals, escalations, the report, reporter, evidence, moderator or private note (owner R-3, 29 Nov 2026) |
| `account_restrictions` | A time-limited restriction a moderator set: no new direct conversations, photo or name (2026-11-29) | The restricted account | Until it ends (removed by maintenance) | Cascade | Not exported (in force only for days; the person is told by email) |
| `terms_versions` | Each published version of the terms of use and whether it asks people again (2026-11-29) | Nobody (the service's own) | Always | Not affected | Not exported (public: `GET /v1/terms`) |
| `terms_acceptances` | Which version of the terms a person accepted, and when; nothing about the device (2026-11-29) | The person | While the account exists | Cascade | `termsAccepted` |
| `reports` | A report one person made about another: what (person, message, photo, name), why, optional details, a copy of the reported content (evidence), status. Read only by the moderator tool; never shown to the reported person (2026-11-29) | The reporter (the evidence is the reported person's content) | Open until reviewed; deleted 180 days after closing (owner, R1), also when either account was deleted meanwhile | Reporter and reported ids set to null; the report and its evidence stay until the 180 days end | `reportsYouMade` (not the evidence, never reports about you) |
| `profile_photos` | An optional profile photo: one 256-pixel square JPEG the server re-encodes (no camera metadata kept); seen by the same people as the display name (2026-11-29) | The person | Until replaced or removed | Cascade | `profilePhoto` |
| `location_grants` | Location consent: granter, recipient, times, revocation | Both people | Until revoked or expired | Cascade | `locationSharing` |
| `latest_locations` | The person's latest point, accuracy, activity, and battery level and charging (V026; seen only under the same grant as the point) | The person | Until they stop sharing, sign out or delete it | Cascade | `latestLocation` |
| `location_history` | The person's trail. Readable by a person they share with, only points since that grant began (2026-11-29); each read is audited | The person | 1 day (configurable), 400 points max | Cascade | `locationHistory` |
| `location_publications` | Per-device sequence cursor | The person | Until deleted | Cascade | Not exported (a counter) |
| `location_audit` | Who viewed or was refused a person's location, and who read their recent places (`HistoryViewed`); never a coordinate | The subject | Until deleted | Cascade as subject; unlinked as viewer | `locationAccessLog` |
| `trips` | A trip: destination label, state, ETA | The traveller | 60 min after it ends | Cascade | `trips` |
| `trip_shares` | Trip consent: which circle may see it | The traveller | With the trip | Cascade | `tripShares` |
| `gatherings` | Events: title, notes, time, venue | The host | Until cancelled + 30 days | Cascade | `gatheringsHosted` |
| `gathering_attendees` | Invitations and RSVPs | The attendee | With the gathering | Cascade | `gatheringResponses` |
| `gathering_shares` | Consent to be seen on the way to a gathering | The attendee | Until revoked or ended | Cascade | `gatheringShares` |
| `gathering_exceptions` | Moved or cancelled occurrences | The gathering | With the gathering | With the gathering | Via `gatheringsHosted` |
| `tasks` | Tasks: title, notes, assignee, due | The circle (creator named) | Until deleted | Cascade as creator; unlinked as assignee or completer | `tasks` |
| `shopping_lists` | Lists | The circle (creator named) | Until deleted | Cascade | `shoppingLists` |
| `shopping_items` | List items | The circle (adder named) | Until deleted | Cascade as adder; unlinked otherwise | `shoppingItems` |
| `birthdays` | Birthdays: name, date, note | The circle (adder named) | Until deleted | Cascade (adder or subject) | `birthdays` |
| `announcements` | Announcements | The author | Until expired | Cascade | `announcements` |
| `conversations` | Conversation kind, circle, lifecycle | The members | Until closed + 30 days | Kept for the other member; creator set to the former-account marker, direct pair key replaced by `former:<conversation id>` | Via `conversations` |
| `conversation_members` | Membership, read position | The person | With the conversation | Cascade | `conversations` |
| `messages` | Message text, times | The sender | Until deleted or the conversation is pruned | Cascade as sender; unlinked as deleter | `messagesYouWrote` |
| `message_reactions` | Reactions | The person | With the message | Cascade | `reactions` |
| `message_deliveries` | Delivery acknowledgements | The person | With the message | Cascade | Not exported (receipts of other people's messages) |
| `conversation_changes` | Change log for sync | The conversation | 30 days | Cascade | Not exported (sync machinery) |
| `safety_sessions` | Check-ins and journeys: note, deadline, state | The subject | 72 h after ending | Cascade | `safetySessions` |
| `safety_alerts` | Alerts: cause, state, resolution | The subject | 72 h after resolution | Cascade | `safetyAlerts` |
| `safety_acknowledgements` | Who acknowledged an alert | The acknowledger | With the alert | Cascade | `safetyAcknowledgements` |
| `safety_deliveries` | Whether an alert reached each member | The recipient | With the alert | Cascade | Not exported (delivery machinery about other people's alerts) |
| `emergency_contacts` | Contacts a person listed: name, phone, email, verification; for an email-only contact, the SHA-256 of the address the one-time notice went to and when (2026-12-05) | The owner | Until removed | Cascade as owner; a linked contact's account is unlinked (V019) | `emergencyContacts`, `listedYouAsContact` |
| `emergency_contact_deliveries` | Whether an alert reached a contact | The alert's subject | With the alert | With the contact | Not exported (delivery machinery) |
| `contact_email_tokens` | One random stop-link token per email sent to a contact who doesn't use Cirava, as a SHA-256, with the SHA-256 of that address; never the address (2026-12-05) | The contact (not a Cirava user) | 365 days, then purged by the maintenance pass | Not tied to an account: purged by age | Not exported (no account to export to) |
| `contact_email_stops` | Addresses (SHA-256 only) that asked Cirava to stop emergency emails, and when (2026-12-05) | The contact (not a Cirava user) | While the request stands; the stop page turns it back on | The contact, from the stop page | Not exported (no account to export to) |
| `driving_summaries` | Drives: times, duration, distance; never a route | The driver | 90 days | Cascade | `drivingSummaries` |
| `driving_presence` | Whether someone is in driving mode and the one circle they let see it; never where or how fast | The driver | Until changed; one row | Cascade | `drivingPresence` |
| `automations` | Rules: trigger, conditions, action | The owner | Until deleted | Cascade | `automations` |
| `automation_versions` | Each saved version of a rule | The owner | With the rule | With the rule | Via `automations` |
| `automation_executions` | When a rule ran and its outcome | The owner | 30 days | With the rule | `automationRuns` |
| `automation_cooldowns` | Last run time per rule | The owner | With the rule | With the rule | Not exported (a timestamp in `automationRuns`) |
| `calls` | Call state, times; session descriptions only while live | Both people | 30 days; descriptions erased at the end | Cascade | `calls` (no descriptions) |
| `assistant_tool_calls` | Which assistant tool ran, for whom, outcome; no content | The person | 30 days | Cascade | `assistantToolCalls` |
| `billing_purchases` | Play subscription purchases Cirava verified: product, state, expiry, family circle; the purchase token | The purchaser | Until the account is deleted (Google keeps its own order record) | Cascade | `membership` (no purchase token) |

## Accepted remainders after deletion

Columns where the deleted account's id or email may still be found after the purge, each with the reason
it is acceptable. `PrivacyFlowTest` fails on any trace not listed here.

(None.)

## On the phone

Kept in Keystore-encrypted stores, scoped to the signed-in account and wiped at sign-out: circles and
memberships, places, the location engine's latest fix, the location cloud cache, the person's sharing decision (per
account: not decided / on / paused, with precision and continuous; kept across sign-out, deleted with the account,
docs/adr/0054), trips, the planner
cache, messages and drafts and private labels, safety sessions and alerts, driving summaries (7 days),
automations, and which notifications were already shown. Profile photos of people this person may see are held in
memory only and dropped at sign-out (2026-11-29). Nothing on the phone is sent anywhere except through the routes
above, and one more: to put a street name on a person who is not at a saved place, the phone asks Android's geocoder
(on most phones, Google Play services) about that person's position, rounded to about 11 m (about 1 km when they share
approximately). Only positions this viewer is already allowed to see; no account id or name goes with it.
