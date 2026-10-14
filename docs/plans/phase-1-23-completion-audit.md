# Cirava — Phase 1–23 completion audit

Taken from the repository at `4c734ef`, not from the roadmap's claims or from any conversation
summary. Every "status" below was established by reading source, migrations, routes and test results.

Method, so the numbers can be rechecked:

```bash
git log --oneline -1                                   # 4c734ef
find app/src/main -name '*.kt' | wc -l                 # 225 files, 31,154 lines
find shared/src/main -name '*.kt' | wc -l              #  85 files, 10,707 lines
find backend/src/main -name '*.kt' | wc -l             #  58 files, 12,292 lines
ls backend/src/main/resources/db/migration/            # V001..V015
grep -rhoE '(get|post|put|patch|delete)\("[^"]*"' backend/.../api/   # the /v1 surface
```

A concept with **0 files in `src/main`** is not "partially built". It does not exist.

---

## 1. The matrix

Legend — **D** done and integrated · **P** partial · **X** absent · **O** owner-run (needs something
outside this repository).

| Phase | Area | Android | Shared | Backend | DB | Integrated | Tests | Verdict |
|---|---|---|---|---|---|---|---|---|
| 1 | Foundation, DI, navigation, build | D | D | D | V001 | D | yes | **D** |
| 2 | Product/UX foundation, design system | D | — | — | — | D | unit + device | **D** |
| 3 | Identity, email auth, sessions | D | D | D | V002 | D | yes | **D** |
| 3 | Passkeys (WebAuthn) | D | D | D | V002 | D | yes | **O** — RP id is `localhost` |
| 4 | Circles, membership, invitations | D | D | D | V003 | D | yes | **D** |
| 5 | Location engine, sampling, privacy | D | D | D | V005 | D | yes | **D** |
| 6 | Maps, Places, saved places | D | D | — | — | D | device | **D** |
| 7 | Notifications, FCM, routing | D | D | D | V004 | D | yes | **D** |
| 8 | Safety foundation (sessions, alerts) | D | D | D | V012 | D | yes | **D** |
| 9 | Driving foundation, summaries | D | D | D | V014 | D | yes | **D** |
| 10 | Messaging — local, cache, queue | D | D | D | V011/V013 | **P** | yes | **P** — gap B |
| 11 | Production backend, outbox, limits | — | — | D | all | D | yes | **D** |
| 12 | Cloud location, realtime fanout | D | D | D | V005 | D | yes | **D** |
| 13 | Production maps/places config | D | — | D | — | D | device | **D** |
| 14 | Navigation, trips, ETA, arrival | D | D | D | V006/V009 | D | yes | **D** |
| 15 | Planner, gatherings, venue picker | D | D | D | V007/V008/V010 | D | yes | **D** |
| 16 | Server messaging + safety gateway | **P** | D | D | V011 | **P** | yes | **P** — gap B |
| 17 | Activity classification | D | D | D | V014 | D | yes | **D** |
| 17 | Automation engine + builder + rows | D | D | D | V015 | D | yes | **D** |
| 17 | Automation fact producers | **P** | **P** | **P** | — | **P** | partial | **P** — gap C |
| 18 | SOS | X | X | X | X | X | none | **X** |
| 18 | Emergency contacts | X | X | X | X | X | none | **X** |
| 18 | Check-ins | D | D | D | V012 | D | yes | **D** (already built in 8) |
| 18 | Trip monitoring / missed arrival | X | X | X | X | X | none | **X** |
| 18 | Route deviation | X | X | X | X | X | none | **X** |
| 18 | Geofence arrival/departure | X | **P** | X | X | X | none | **X** |
| 19 | AI assistant + tool layer | X | X | X | X | X | none | **X** |
| 20 | Voice / video / WebRTC | X | X | X | X | X | none | **X** |
| 21 | Privacy centre, export, deletion | X | X | X | X | X | none | **X** |
| 22 | Production deployment, Play Store | X | — | X | — | X | none | **O** |
| 23 | Premium, entitlement, Play Billing | X | X | X | X | X | none | **X** |

### What the absences actually are

```
Sos|SOS                      0 files in src/main
EmergencyContact             0
CheckIn|Checkin              0   (safety uses SafetySessionKind.CheckIn -- the feature exists
                                  under another name and is DONE; see below)
Assistant|AiTool             0
WebRtc|WebRTC|CallSession    0
DataExport|AccountDeletion   0
Entitlement|Billing|Subscription  0
Geofence                     3   (a LocationSource enum value and two guards -- no evaluator)
RouteDeviation|Deviation     0
```

**Check-ins are the one pleasant surprise.** Phase 18 lists them as outstanding, but
`SafetySessionKind.CheckIn`, `SafetyAlertCause.MissedCheckIn`, `SafetyEvent.SessionMissed` and the
`/v1/safety/sessions` routes were all built in Phase 8 and are tested. Phase 18 needs the *geofence*
arrival that completes them, not the check-in itself. The roadmap is stale here, not the code.

---

## 2. Category A — must-repair defects in existing work

**Gap B — the Android app cannot create a server conversation.** The server exposes
`POST /v1/circles/{circleId}/conversation` and `POST /v1/conversations/direct/{accountId}`.
`MessagingSyncGateway` has exactly three operations — `send`, `pull`, `acknowledge` — and
`MessagingService.openCircleConversation` mints a local `ConversationId(UUID.randomUUID())` the server
has never heard of. Every message into such a conversation is correctly refused with
`ConversationUnavailable`. Circle messaging from the phone has never worked end to end, and no test
crosses the seam: the app's screens use `FakeMessagingSyncGateway`, the backend tests drive HTTP
directly, and the two-account validation drives HTTP directly.

**Gap C — five automation triggers have no fact producer.** `EntersPlace`, `LeavesPlace`,
`StartsDriving`, `StopsDriving` and `BecomesActivity` are modelled, serialisable, matched by the
engine and accepted at the API, and **nothing publishes their facts**. The `FactKind` enum's own
comment says "Only kinds with a real producer exist — a fact nothing emits is a promise to users that
nothing keeps", and seven of its values break that rule. There is no device→server fact ingest
endpoint at all. `LocationCloudService` already computes activity transitions and exposes them as
`transitions: SharedFlow<ActivityTransition>` — **with no consumer**, which is the mirror image of the
"engine with no producer" defect this project has now hit five times.

**Gap A — passkeys are owner-blocked.** RP id `localhost`, no HTTPS origin, no `assetlinks.json`
served from a real domain, no release signing. Nothing in the ceremony is weakened; the dependency is
external.

**Gap D — continuous sharing while moving is unmeasured.** Condition D measured a stationary phone,
which the plan now says in those words.

## 3. Category D — duplicate systems

None found. Searched for second implementations of location, trip, navigation, notification,
messaging, automation, circle, safety and activity: each has exactly one authoritative owner. This is
the one structural thing the project has consistently got right, and the directive's instruction not
to create duplicates is therefore a preservation requirement, not a repair.

## 4. The recurring defect shape, and where it has not yet been checked

Five instances so far: `onFact`, `onMembershipEnded`, `onMemberLeft`, `publishGatheringFacts` (all
methods whose only callers were tests), and `transitions` (a producer whose only consumer is a test).
The cold-start wipe in `MessagingService` and `CircleSync` is the same family: a seam nobody crossed.

Every remaining cross-component seam should be checked by grepping for callers in `src/main` only.

## 5. Honest scope statement

Phases 1–17 are built. Phases 18–23 are six phases of which five contain no implementation at all —
SOS, emergency contacts, trip monitoring, route deviation, geofencing, an AI assistant with a tool
layer, WebRTC media, a privacy centre with real export and deletion, a production deployment with a
real domain and secrets, and Play Billing with server-side entitlement.

That is not a session's work and will not be presented as one. The order below is dependency-driven:
gap C first because Phase 18's geofence arrival and Phase 19's AI tools both consume facts, gap B
second because it unblocks three steps of an acceptance gate already written.
