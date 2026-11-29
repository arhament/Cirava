# Blocking policy (approved by the owner, 29 Nov 2026)

**Status: approved.** The owner chose the recommended option for every decision below on 29 Nov 2026:

| Decision | Approved |
|---|---|
| B5 circle conversation messages | Unchanged for both |
| B9 blocker's location grants to the blocked person | Revoked as part of the block (listed in the dialog, audited); new grants refused while blocked |
| B11 blocked person's grant to the blocker | Unchanged (their consent) |
| B13 blocker's safety alerts | Still reach the whole audience circle, the blocked person included (alerts carry no coordinates) |
| B19 invitations from the blocked person to the blocker | Refused, generic wording |
| Q1 blocker sees the blocked person's photo | Yes (so they can report it) |
| M1 moderation surface | Server-only command run by the owner over SSH; no admin endpoint on the internet; the owner is the only moderator |
| R1 evidence retention | 180 days after a report is closed, also past an account deletion |
| T1–T4 terms | As proposed: everyone accepts before creating content; safety, reading, reporting, blocking, export and deletion never gated |

**Implementation (29 Nov 2026, branch `feature/trust-and-safety`):** `blocks` table (V029), `POST/DELETE/GET /v1/blocks`;
enforced in `MessagingService` (send, edit, react, start direct, calls through `directPartner`), `CallService.endBetween`,
`ProfileService` photo queries, `LocationService.grant` and `revokeAllTo`, `CircleService.invite`. Tests:
`BlockFlowTest`. Not deployed.

The original proposal text follows; where it says **(decide)**, the table above is the answer.

## Principles

1. **Direct interaction stops; shared-circle life does not break.** Cirava is a family-safety app. A block ends what
   one person does *to* another (messages, calls, seeing their photo, seeing their location by the blocker's grant). It
   does not remove anybody from a circle, change roles, or silence the circle's safety tools.
2. **The blocker's safety comes first.** Anything that tells the blocked person where the blocker is stops, unless
   the blocker deliberately shares again after unblocking.
3. **No silent destruction.** Every change a block makes is listed in the confirmation dialog before it happens, is
   audited, and can be undone by the blocker (by unblocking and, for location, sharing again).
4. **Server-authoritative.** The phone only reflects decisions the server makes; old apps, other phones and direct API
   calls meet the same refusal.
5. **Not a moderation tool.** A block does not report anybody, and nobody but the blocker learns about it. Reporting is
   separate and offered next to Block.

## Decision table

"Blocker" = A, who blocked; "blocked" = B. Both may share circles.

| # | Interaction | Before | After A blocks B | Notes |
|---|---|---|---|---|
| 1 | B sends A a direct message | Allowed if they share a circle | **Refused** (server) | Existing direct conversation stays readable to both as history; no new messages, edits or reactions from either |
| 2 | A sends B a direct message | Allowed | **Refused** while the block stands | So a block cannot be used to have the last word; A unblocks to talk |
| 3 | B starts a new direct conversation with A | Allowed | **Refused**; the pair key makes it the same conversation anyway | |
| 4 | B calls A / A calls B | Allowed in a direct conversation | **Refused**; a call ringing or live between them **ends** when A blocks | |
| 5 | Circle conversation messages | Both read and write | **(decide B5)** Recommended: **unchanged** for both (circle life); A may report B's circle messages | Alternative: hide B's circle messages from A only (A then misses context the circle sees; B can still read A's) |
| 6 | B sees A's profile photo | Yes, in shared circles | **No** (B sees A's initials) | Server: photo list and photo fetch exclude it |
| 7 | A sees B's profile photo | Yes | **Yes** (unchanged) | A may need to report it; A can hide it by not looking — see open question Q1 |
| 8 | B sees A's display name | Yes, in shared circles | **Yes** (unchanged) | Needed for circle membership lists, tasks, safety alerts; hiding it in a shared circle would be confusing and reveal the block anyway |
| 9 | B sees A's location (A's grant to B) | Yes, if A granted it | **(decide B9)** Recommended: **A's grants to B are revoked** as part of the block, listed in the dialog | Alternative: keep A's grants and only warn ("Sam can still see your location — stop?"). Revoking is the safer default for a victim; it is not silent because the dialog lists it |
| 10 | New location grant A → B | Possible | **Refused** while blocked | After unblocking, A shares again by choice; nothing is restored automatically |
| 11 | A sees B's location (B's grant to A) | Yes, if B granted it | **(decide B11)** Recommended: **unchanged** (it is B's consent, and A may be the one who needs to know where B is) | Alternative: hide B from A's map while blocked (A can still unblock to see) |
| 12 | B's battery, recent places of A | With A's grant | Stops with #9 | Same grant |
| 13 | A's safety alerts (SOS, missed check-in) | Reach the audience circle, B included if a member | **Unchanged: still reach B** | Alerts carry no coordinates (ADR 0019); a person in danger must not have help silently withheld. **(decide B13)** Alternative: exclude B — then the dialog must say so |
| 14 | B's safety alerts to A | Reach A | **Unchanged** | A is never cut off from someone's emergency without choosing to leave the circle |
| 15 | Emergency contacts | Per person | **Unchanged** | If B is A's listed emergency contact, the dialog says so and links to the contact list; nothing is removed automatically |
| 16 | Circle membership, roles, removal | Owner/admin rules | **Unchanged**. An owner/admin may still remove either person with the existing tools | Blocking is never a reason the server removes anyone |
| 17 | Planner items, check-in notes in a shared circle | Visible to the circle | **Unchanged** (circle content) | Reportable through "report this person" with context |
| 18 | Notifications from B to A | Messages, calls, circle activity | Message and call notifications stop with #1/#4; circle activity notifications unchanged | Pushes carry no content |
| 19 | B searching for or inviting A | Invitations are to an account by circle owners | **(decide B19)** Recommended: B cannot invite A to a circle B owns (refused, generic wording) | |
| 20 | B discovers the block | — | Not told. Refusals use the same wording as other "can't message" cases ("You can't message this person right now"). **Honestly: B can infer it** (messages stop working; A's photo turns to initials; A's location disappears) | We do not claim the block is undetectable |
| 21 | Report alongside block | — | The block dialog offers "Also report" (optional); reporting never blocks automatically | |
| 22 | Unblock | — | Direct messaging and calls allowed again; B sees A's photo again; **location stays off** until A shares again | Dialog states it |
| 23 | Data | — | One row (blocker, blocked, created); listed in A's export ("people you blocked"); **not** in B's export | Deleted with either account |

## The confirmation dialog (wording to refine in Increment C)

> **Block Sam?**
> Sam won't be able to message or call you, and won't see your photo.
> **You'll stop sharing your location with Sam** in your circles. *(only if #9 applies)*
> You both stay in your shared circles. Safety alerts still work for everyone in them.
> Sam isn't told. [ ] Also report Sam
> **Block** · Cancel

## Open questions for the owner

- **B5** circle messages: unchanged (recommended) or hidden for the blocker?
- **B9** blocker's location grants: revoke on block (recommended) or keep with a warning?
- **B11** blocked person's grant to the blocker: unchanged (recommended) or hidden while blocked?
- **B13** blocker's safety alerts: still reach the blocked person (recommended) or exclude them?
- **B19** invitations from the blocked person: refused (recommended)?
- **Q1** should the blocker also stop seeing the blocked person's photo? Recommended: no (they may need to report it).

## Moderation (for Increment D) — proposal

- **M1 surface**: no public admin endpoint. Moderation runs **on the server only**: a `cirava-moderate` command inside
  the backend container (reached by the owner over SSH), backed by service code with tests. It lists reports, shows a
  report and its evidence, records decisions with a reason, and applies actions. Every action is written to a
  `moderation_actions` table (who, what, when, why) that ordinary users can never read. Alternative: moderator API
  endpoints behind a moderator role and reachable only on the tailnet, not through the public Funnel; more code and
  more exposure, useful once there is more than one moderator.
- **Moderators**: the owner only, named in the server's configuration, not a database flag a bug could set.
- **Actions**: dismiss; warn (an in-app notice to the person, no reporter named); remove a profile photo or reset a
  display name; restrict (cannot start direct conversations or upload a photo, for a set time); suspend (`locked`,
  sessions ended, reversible); escalate (marks for outside help; Cirava does not contact authorities itself — the
  owner decides). **No automatic action from report counts.**
- **Evidence retention**: a report keeps a copy of exactly what was reported (the message text and its time and
  sender, the photo version, the name at the time) for **180 days after the report is closed**, then deleted; kept
  past an account deletion for that period because a deleted sender could otherwise erase evidence of a threat. The
  reporter's identity is kept for the same period and shown only to the moderator. **(decide R1: 180 days)**

## Terms of use (for Increment E) — proposal

- **T1 who must accept**: every account, new and existing, before creating content others see.
- **T2 what is gated** (server-enforced): sending messages, reactions and edits; setting a display name or photo;
  creating circles, planner items, check-in notes. **Never gated**: signing in, reading, location sharing, safety
  sessions, SOS and alerts, emergency contacts, account deletion, data export, reporting and blocking (a person must
  always be able to protect themselves).
- **T3 existing users**: on next open they see the terms with Accept; until then everything in "never gated" works and
  content creation shows the terms instead of failing silently.
- **T4 versions**: the server holds the current version; a material change raises the required version and asks
  again; a minor change does not.
