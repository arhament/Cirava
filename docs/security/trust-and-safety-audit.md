# Trust and safety audit (Increment A, 29 Nov 2026)

Starting point: `master` at `ed1dc13`; work on `feature/trust-and-safety`. The verified internal-testing candidate
(`D:\CiravaBackups\release-v6-5597c7e\`, versionCode 6) is not touched. Read with `blocking-policy.md` (the decisions)
and `docs/legal/terms-of-use-draft.md`.

## 1. Why this work exists

Google Play's User Generated Content policy (read from Google's page, answer 9876937, on 29 Nov 2026) applies to
content "visible to or accessible by at least a subset of the app's users"; private, invited groups are not exempt.
It requires: terms of use or a user policy accepted **before** a person creates or uploads content, defining what is
objectionable; moderation "reasonable and consistent with the type of UGC", including "an in-app system for
reporting and blocking objectionable UGC and users"; and, for features with **1:1 interaction such as direct
messaging, an in-app way to block users**. Apps that "continually fail to address user complaints" violate it. Cirava
has none of these today.

## 2. What people can put in front of other people

| Content | Who sees it | Where | Reportable target today |
|---|---|---|---|
| Direct messages (text only; no media or attachments by design, V011) | The other person | `MessagingService`, `messages` | None |
| Circle conversations (text) | The circle's active members | Same service, `ConversationKind.Circle` | None |
| Reactions, edits | Conversation members | Same | None |
| Display name | Circle-mates, a pending member's owner/admin, an emergency contact asked (ADR 0053) | `ProfileService.visibleNames` | None |
| Profile photo (since 29 Nov) | The same people as the name; re-encoded, no metadata | `profile_photos`, `/v1/people/{id}/photo` | None |
| Voice and video calls | The other person, live; nothing recorded | `CallService`; media end to end | None |
| Planner: gatherings, tasks, lists, birthdays, announcements | The circle | planner tables | None |
| Check-in notes, trip destination labels | The audience circle | safety, trips | None |
| Circle names | Members and invitees | circles | None |
| Location, battery, recent places | People with a grant | location cloud | Not content; consent-governed |
| AI assistant | Only the person asking; provider off in production | assistant | Not shared with others |

## 3. What exists and can be reused

- **One authorization point for interactions.** Every messaging action goes through `PermissionEvaluator` (shared
  module) with a context from `CircleAuthority.conversationContext`. Calls reuse it: `CallService.start` asks
  `MessagingService.directPartner`, which authorizes `SendMessage`. A block can be one more fact in that context, so
  sends, edits, reactions, direct-conversation start and calls are all refused at the same place.
- **Realtime cannot send.** The only WebSocket (`/v1/realtime`, `RealtimeHub`) is server to phone and carries nudges
  without content. All writes are HTTP calls through the services, so an open socket cannot bypass a block; a block
  only needs to stop new nudges and pushes, which follows from refusing the write.
- **Push carries no content.** The outbox event for a message has ids and a sequence only (`MessagingService.send`).
- **Visibility rules for names and photos** are one SQL predicate (`ProfileService.VISIBLE_TO`): a block can be added
  there once and both follow.
- **Location consent** is per grant (`location_grants`, `LocationService.grant/revoke`, audit `ShareRevoked`).
  Revoking is an existing, audited, reversible-by-the-person operation.
- **Account states**: `active`, `locked` (with `locked_at`, `locked_reason`), `pending_deletion`. Suspension can be
  `locked`: email-code and passkey sign-in already refuse it (`ACCOUNT_LOCKED`, "This account is paused."); whether existing sessions end is checked in Increment D.
- **Rate limiting**: `RateLimitPolicy` per route and subject (Redis), fail-closed by default.
- **Audit**: `audit_events` (security events per account, exported), `location_audit` (who viewed or was refused a
  location, never a coordinate). Both are append-only by convention.
- **Error vocabulary**: services return `NotFound` for "not yours to know about" (a 403 would confirm an id exists),
  `Denied(reason)` for "you may see this but not do that". Reasons are stable strings in `contract.v1`.
- **Privacy machinery**: `DataExportService` sections; `AccountService.purgeDueDeletions`; `PrivacyFlowTest` fails if
  a table is not in `docs/privacy/data-inventory.md`, or if a deleted account leaves traces not listed there.
- **Android**: message long-press already opens an action menu (`ConversationDetailScreen`); each conversation has a
  settings screen; the person screen has an action row; You → Privacy & data exists; dialogs and snackbars follow the
  design system (`core/design/component`).

## 4. What is missing

| Need | Missing |
|---|---|
| Terms of use | No text, no acceptance record, no enforcement, no link in the app or on the site |
| Report a person, message, photo, name | No table, endpoint, UI, evidence handling |
| Block / unblock / list | Nothing server-side or in the app |
| Moderation | No moderator role, no queue, no decision record, no audit of moderator actions, no admin surface of any kind |
| Evidence retention | A reported message is deleted with its sender's account (`messages.sender_id ON DELETE CASCADE`, V013) or by "delete for everyone"; a report must keep its own copy |
| Complaint channel | The privacy page gives an email; nothing says reports are reviewed or how |

## 5. What must change (and what must not)

- `PermissionEvaluator` context gains "is there a block between these two people" for direct interactions only;
  circle-level actions are decided by the policy in `blocking-policy.md`, not by default.
- `ProfileService.VISIBLE_TO` (photos only, per policy).
- `LocationService.grant` refuses a new grant from a blocker to the person they blocked; the block itself revokes the
  blocker's existing grants to them **only as the approved policy says**, through the existing revoke path (audited).
- `CallService`: a block ends a live call between the two.
- Must not change: circle membership, circle roles, safety alerts and check-ins to the circle, emergency contacts,
  the other person's own grants, message history the blocker already received.

## 6. Security risks found or to guard

| Risk | Where | Guard |
|---|---|---|
| A block enforced only on the phone | — | Server-side, in the evaluator and visibility predicate; phone only reflects it |
| Learning who reported you | Reports | Reporter id never in any response to anyone but moderators; no notification to the reported person that names a reporter |
| Reading evidence by id | Reports | Evidence only through moderator-authorized calls; random UUIDs; no public URL; not in logs |
| Message text in logs | Reports | Report bodies and evidence never logged (same rule as messages today) |
| Report flooding / harassment by report | Reports | Per-reporter rate limit, one open report per reporter and target item, reasons from a fixed list, free text capped |
| Discovering a block by probing | Messaging | The same refusal wording as for other "can't message" cases; but see policy: a person can infer it |
| Moderator surface exposed to the internet | Moderation | Not exposed on the public origin at all (policy decision M1) |
| Bypass via an older app | All | Enforcement is on the server; old apps get refusals they already handle (`Denied`/`NotFound`) |
| Suspended account keeps a session | Moderation | Locking revokes sessions (to verify in D) |
| Coordinated false reports | Moderation | No automatic action from report counts |

## 7. Abuse scenarios the design must handle

1. **Controlling partner in the same family circle** tracks and messages the victim. Victim blocks them: direct
   messages and calls stop; the victim's location stops reaching them (grant revoked, new grants refused); the victim
   stays in the circle (leaving is their separate choice) and their safety alerts still reach the circle (alerts carry
   no coordinates). The owner/admin can remove the person from the circle with existing tools.
2. **Harasser creates new direct conversations** after being blocked: the pair key makes it the same conversation, and
   starting or sending is refused.
3. **Harasser reports the victim repeatedly** (report abuse): rate limits, one open report per item, no automatic
   sanction, moderator sees reporter history.
4. **Harasser signs in on another phone or reinstalls**: the block is keyed to accounts, server-side.
5. **Harasser opens a new account**: blocks are per account; joining the victim's circle again needs an invitation
   from that circle (existing rule). Repeated new accounts are a moderation matter (reports name them).
6. **Abusive profile photo or name** in a shared circle: reportable; moderator can remove the photo and reset the name;
   blocking hides the photo from the blocked person, not from the blocker (the blocker may want to show it to a
   moderator) — see policy.
7. **Threat in a circle conversation**: reportable as a message; blocking does not hide circle messages by default
   (policy decision B5).

## 8. Dependencies

Terms acceptance gates content creation (messages, names, photos, planner, circle names, check-in notes), never
safety: SOS, check-ins, alerts, location sharing, sign-in, account deletion and data export stay open (policy T2).
Blocking depends on the evaluator change and on location grants; reporting depends on evidence capture in messaging
and profiles; moderation depends on reports and on account locking. Order: A (this) → B reporting → C blocking → D
moderation → E terms → F privacy and regression → G candidate.

## 9. Not in scope here, recorded

- External penetration testing (still not done).
- Reporting individual planner items: covered by "report this person" with a reason and context in Increment B; a
  per-item report is a follow-up if moderation shows the need.
- Legal review of the terms: the owner's.
