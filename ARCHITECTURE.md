# Cirava Architecture

Cirava is a Kotlin + Jetpack Compose Android application. This document describes the
architectural principles established for the project and the target package layout it
is meant to grow into. It is a living document — update it whenever a structural decision
changes, not just when a section becomes obviously wrong.

Decisions with lasting consequences are recorded in `docs/adr/`. If a choice here looks
arbitrary, the ADR explains what was tried and why this won.

## Principles

- **Single module today.** Everything lives in `:app`. Package boundaries below give the
  same separation multi-module builds provide, without the Gradle configuration overhead
  multiple modules impose on a project with no features yet. Module extraction is
  revisited once a real boundary (build time, ownership, reuse across apps) justifies it.
- **Unidirectional data flow, one direction of dependency.**

  ```
  UI (Compose)
    ↓ user events
  ViewModel (StateFlow<UiState>)
    ↓ invokes
  Use Case (domain)
    ↓ invokes
  Repository (interface, domain-owned)
    ↓ implemented by
  Local / Remote data sources (data layer)
  ```

  Dependencies only point downward. `domain` never imports `data` or `ui` types; `data`
  implements interfaces `domain` defines. UI never talks to a repository or data source
  directly — it goes through a ViewModel.
- **Create structure when it holds real code, not before.** A package boundary is
  documented here before it physically exists. It is created in the codebase the moment
  the first real class needs it — never as an empty stub "for appearance."

## Modules (Phase 11a–11b)

```
Cirava/
├── shared/    ← the portable core (ADR 0031): ids, value objects, state machines, policies,
│                domain events, outcomes and the one PermissionEvaluator + AuthorizationContext.
│                Pure Kotlin/JVM: no android.*, androidx.*, DI, transport, database or coroutines
│                (`:shared:verifyPortable` fails the build otherwise). Package names are unchanged
│                (`com.cirava.app.domain.*`), so the app's imports did not move. Test fixtures publish
│                `AuthorizationGolden`, the authorization contract as data, for the backend's tests.
├── app/       ← the Android application; depends on :shared. Everything with IO or a platform
│                edge stays here: repositories and gateway interfaces (Flow ports), services,
│                event adapters, codecs, data/, features/, navigation, UI.
├── backend/   ← the Ktor modular monolith (ADR 0032); depends on :shared, never on :app.
│                api/ (v1 routes, error envelope, idempotency, rate limits, body limit)
│                events/ (transactional outbox + dispatcher, ADR 0035)
│                persistence/ (PostgreSQL/PostGIS via plain JDBC + Flyway; Redis via Lettuce)
│                infrastructure/ (fail-closed config, OpenTelemetry with redaction, hashing)
│                auth/ (email codes, WebAuthn relying party, bearer sessions)  accounts/ (accounts, devices, audit,
│                deletion)  sessions/ (issue, refresh + rotation, revoke)  notifications/ (transactional email boundary)
│                circles/ (CircleStore rows → shared domain types, CircleAuthority = the shared evaluator over
│                rows, CircleService = one transaction per mutation with circle_events + outbox, ADR 0034)
│                location/ (LocationStore over PostGIS geography, LocationService = consent + validated publish under
│                the monotonic rule + snapshot decided per member by the evaluator + bounded trail + audit without
│                coordinates, RealtimeHub = WebSocket sessions, server-validated subscriptions, per-recipient fan-out,
│                Redis pub/sub bridge; ADR 0038, 0039), push/ (PushTokenStore, PushSender = FCM over HTTP v1 with the JDK's service-account JWT | local
│                recorder, PushFanOut = the outbox sink: a circle event → identifiers-only wake-ups to every phone it
│                concerns, ADR 0036), notifications/ (local sink | Brevo). Tests run against real PostGIS + Redis
│                in Testcontainers; `backend migrate` is the deliberate migration step of a hosted environment.
└── infra/     ← infra/local: docker compose (PostGIS, Redis, Jaeger) + the role init script.
               infra/cloud: Dockerfile, Terraform (Cloud Run + Neon + Upstash + Secret Manager + alerts + budget),
               the migrate job, grant and backup scripts, README with the free-tier limits (ADR 0036).
```

`shared/` also carries the `/v1` wire contract (`com.cirava.contract.v1`): the DTOs both
sides compile against, serialised with kotlinx-serialization (multiplatform, no
platform code), so a field cannot drift between the app and the server.

On the app side, `data/identity/BackendIdentityRepository` implements both
`IdentityRepository` and `AccountRepository` over `IdentityApi` (Ktor client with
OkHttp); it is the only holder of the refresh path and the only place a server
verdict about the session is applied (ADR 0033). It also exposes `SessionAccess`, the
one door every other backend-backed repository uses for an authenticated call.

Circles (ADR 0034): `data/circle/CachedCircleRepository` is the `CircleRepository`
every feature reads — a Keystore-encrypted cache of what the server last said, with a
`CircleSyncState`. `CircleSync` pulls the snapshot on session and foreground and turns
server history into local `CircleEvent`s once; `CircleCommands` is the screens' write
boundary with two implementations, `BackendCircleCommands` (server, idempotent per
attempt, answer applied to the cache) and `LocalCircleCommands` (the Phase 4 services,
when no backend is configured).

The backend's request path: CallId (`X-Request-Id`) → CallLogging (path + status,
MDC request id) → DefaultHeaders → ContentNegotiation (strict JSON) → OpenTelemetry →
BodyLimit → StatusPages (the one error envelope) → routing (`/health/*`, `/v1/*`), with
route-scoped rate limits and per-call idempotency where a route asks for them. One
`Backend` object owns the pool, the Redis client, the telemetry SDK and the clock; the
production module builds and closes it, tests build the same graph over containers.

The `domain/` packages below are drawn as one tree for readability; the model, policy
and evaluator files in them now live in `shared/`, the ports and services in `app/`.

## Package layout

```
com.cirava.app
├── core/
│   ├── design/        ← created — tokens, state primitives, components
│   ├── navigation/     ← created — CiravaNavHost (three nested graphs), RouteResolver
│   ├── security/       ← created — Secret (credential material that cannot be printed) [shared/]
│   ├── common/         ← not yet created — cross-cutting utilities once 2+ features need them
│   └── model/          ← not yet created — value types shared by 2+ features
├── data/
│   ├── identity/       ← created — SecureCredentialStore, KeystoreCredentialStore,
│   │                     LocalIdentityRepository, StoredSessionCodec
│   ├── circle/         ← created — LocalCircleRepository (in-memory, process-lifetime)
│   ├── location/       ← created — AndroidLocationDataSource (the only android.location
│   │                     caller), DeviceLocationRepository (the engine),
│   │                     LocalLocationShareRepository (in-memory grants)
│   ├── security/       ← created — KeystoreRecordFile (AES-GCM Keystore file, shared by
│   │                     session and places; ADR 0005, 0015)
│   ├── place/          ← created — KeystorePlaceRepository, StoredPlacesCodec
│   ├── map/            ← created — ManifestMapConfiguration (is a key present)
│   ├── notification/   ← created — AndroidNotificationDelivery (the only NotificationManager caller),
│   │                     SharedPreferencesNotificationPreferencesStore + codec
│   ├── safety/         ← created — KeystoreSafetyRepository (encrypted sessions+alerts, retention),
│   │                     StoredSafetyCodec, SharedPreferencesSafetyPreferencesStore + codec
│   ├── driving/        ← created — KeystoreDrivingRepository (encrypted summary record, retention),
│   │                     StoredDrivingCodec, AndroidDeviceInteractionSource (the only screen receiver)
│   ├── messaging/      ← created — KeystoreMessagingRepository (index + one encrypted record per
│   │                     conversation, deterministic recovery, retention, owner isolation), StoredMessagingCodec
│   ├── planner/        ← created — BackendPlannerGateway (the planner's one boundary),
│   │                     KeystorePlannerOutbox (encrypted offline queue), StoredOutboxCodec
│   ├── navigation/     ← created — BackendRoutePlanningGateway, BackendTripSharingGateway,
│   │                     GoogleNavigationBoundary (the ONLY file importing the Navigation SDK)
│   ├── onboarding/     ← created — OnboardingStateStore (non-sensitive flag)
│   ├── local/          ← not yet created — Room, if/when a feature needs it
│   └── remote/         ← not yet created — API clients, when a backend exists
├── domain/
│   ├── identity/       ← created — Session, SessionState, AuthAttemptState,
│   │                     SessionPolicy, IdentityRepository (see SECURITY.md)
│   ├── circle/         ← created — Circle, Membership + transitions, Invitation +
│   │   │                 transitions, CircleEvent, CircleRepository, CircleOutcome
│   │   └── service/    ← created — CircleAuthorization, CircleService,
│   │                     MembershipService, InvitationService (ADR 0006, 0008)
│   ├── permission/     ← created — Action, Resource, AuthorizationContext, Decision,
│   │                     PermissionEvaluator (ADR 0007)
│   └── location/       ← created — Coordinate, LocationSample, TimestampPolicy,
│       │                 LocationAvailability, LocationFreshness/FreshnessPolicy,
│       │                 CollectionMode, SamplingPolicy, LocationSystemStatus,
│       │                 LocationDataSource, LocationRepository, LocationTruth,
│       │                 LocationPresentationModel, LocationTelemetry (ADR 0009–0011)
│       └── share/      ← created — LocationShareGrant, GrantPolicy,
│                         LocationShareRepository, LocationSharingService (ADR 0012)
│   ├── map/            ← created — MapMarker, MapViewport, MemberLocation(+Source),
│   │                     MapAvailability/MapConfiguration, MapPresenter (ADR 0013)
│   ├── event/          ← created — CiravaEvent, EventKind/Category/Priority (incl. Safety, Urgent),
│   │                     CircleEventAdapter, SafetyEventAdapter, DrivingEventAdapter
│   ├── notification/   ← created — NotificationPolicy, DeliveryLedger, BudgetPolicy, Preferences,
│   │                     QuietPeriod, Notification + Templates, Target + Codec + Resolver,
│   │                     NotificationDelivery, RemotePushDelivery (+ PushWakeUp, PushState), NotificationService (ADR 0016–0018, 0036)
│   ├── safety/         ← created — SafetySession(+Kind, State, Transitions, Policy), SafetyAlert(+Cause,
│   │   │                 State, Transitions, DeliveryStatus), SafetyEvent, SafetyPreferences,
│   │   │                 SafetyRetentionPolicy, SafetyRepository, SafetySyncGateway (interface only)
│   │   └── service/    ← created — SafetyService (ADR 0019–0021)
│   ├── driving/        ← created — DrivingSession(+State, Transitions, AbandonPolicy), DrivingEvidence,
│   │   │                 MovementPolicy, DrivingEvidencePolicy, DrivingConfidence, DrivingShareGrant(+Policy),
│   │   │                 DrivingPreferences, DrivingRetentionPolicy, DrivingRepository, DeviceInteractionSource,
│   │   │                 DrivingSyncGateway (interface only)
│   │   └── service/    ← created — DrivingService (ADR 0023–0026)
│   ├── messaging/      ← created — Conversation(+Kind, Lifecycle, Membership, DirectPairKey), Message(+DeliveryState,
│   │   │                 Reaction, MessagePolicy), MessagingIndex/ConversationRecord/PendingOperation, retention,
│   │   │                 MessagingRepository, MessagingSyncGateway + RemoteMessagingDelivery (interfaces only)
│   │   └── service/    ← created — MessagingService, MessagingViews (ADR 0027–0030)
│   └── place/          ← created — Place, PlaceScope, PlaceSource, PlaceVisibility,
│       │                 PlaceRepository, PlaceService, PlaceOutcome (ADR 0015)
│       └── search/     ← created — provider-neutral search contract, error model,
│                         PlaceSearchCoordinator (cost policy); Google adapter in data/place/search (ADR 0014, 0042)
│   ├── navigation/     ← created — NavigationDestination, RoutePlan, Trip(+State, Transitions),
│   │                     TripProgress, Eta/EtaSnapshot, ArrivalPolicy, ReroutePolicy,
│   │                     TripShareGrant(+Policy), TripController, TripSharePublisher,
│   │                     NavigationBoundary, TripSharingGateway (ADR 0043)
│   └── planner/        ← created — Gathering(+TimeWindow, Venue, Visibility, Lifecycle, Phase),
│                         Recurrence(+Exception, Schedule), Attendee/Rsvp/RsvpSummary,
│                         GatheringShareGrant(+Policy), ArrivalVisibility/AttendeeArrival,
│                         GatheringNavigation (the event → trip handoff), Task, Shopping,
│                         Birthday, Announcement, PendingOperation/PlannerOutbox,
│                         PlannerGateway, TodayAssembler (ADR 0044)
├── di/                 ← created — Hilt modules (IdentityModule, CircleModule, LocationModule, MapModule, NotificationModule, SafetyModule, DrivingModule)
└── features/
    ├── onboarding/     ← created — OnboardingScreen
    ├── auth/           ← created — SessionGateViewModel, AuthEntryScreen, SessionScreen
    ├── circles/        ← created — CirclesViewModel (implements CirclesHost), overview,
    │                     create, detail, invite screens, CircleCopy
    ├── location/       ← created — LocationViewModel (implements LocationHost),
    │                     OwnLocationPresenter (shared derivation), LocationScreen, LocationCopy
    ├── map/            ← created — MapViewModel (MapHost), MapStateAssembler (pure), MapCopy,
    │                     MapScreen, GoogleMapAdapter (the ONLY file importing Google Maps types)
    ├── place/          ← created — PlacesViewModel (PlacesHost), list/create/detail screens;
    │   └── search/     ← Phase 13 — PlaceSearchViewModel (PlaceSearchHost), PlaceSearchScreen,
    │                     GoogleAttribution (the Places SDK's drawables only)
    ├── notifications/  ← created — NotificationsViewModel (NotificationsHost), PendingTargetStore,
    │                     settings screen, in-app banners
    ├── home/           ← not yet created
    ├── safety/         ← created — SafetyViewModel (SafetyHost), home / start check-in / alert / settings screens, SafetyCopy
    ├── driving/        ← created — DrivingViewModel (DrivingHost), home / settings screens, DrivingCopy
    ├── messaging/      ← created — MessagingViewModel (MessagingHost), conversations / detail / new /
    │                     conversation settings / messaging settings screens, MessagingCopy
    ├── navigation/     ← created — TripViewModel (TripHost), NavigationScreen (hosts NavigationView),
    │                     TripSection (the trip surface on the map), GuidanceCopy
    ├── planner/        ← created — PlannerViewModel (PlannerHost), TodayAssembler (pure),
    │                     Today / calendar / gathering detail / tasks / shopping / birthdays /
    │                     announcements screens, PlannerCopy
    └── profile/        ← not yet created
```

Each `features/<name>` package, when created, holds its own `ui/` (screens + ViewModel)
and stays free of other features' types. Cross-feature navigation happens through routes
registered in `core/navigation`, not direct imports between feature packages.

## The location engine (Phase 5)

```
LocationScreen ──▶ LocationViewModel (LocationHost)
                       │ setMode(Idle | ForegroundUse), refreshSystemStatus()
                       ▼
               LocationRepository ◀── DeviceLocationRepository (one per process)
                       │ updates(SamplingPlan): Flow<LocationEvent>
                       ▼
               LocationDataSource ◀── AndroidLocationDataSource ── android.location
```

- **Mode is intent; the listener is reality.** `DeviceLocationRepository.reconcile` is the
  only place the two meet: a listener exists exactly when the mode is `ForegroundUse`
  *and* the system grants permission *and* location services are on. Every mode change
  and every status refresh re-runs it, so a permission granted mid-screen starts
  collection without the screen knowing how.
- **Collection follows the screen.** `LocationViewModel` keeps "the person tapped Start"
  apart from "the screen is visible" and requests `ForegroundUse` only when both hold.
  Neither survives process death. There is no background mode, no foreground service,
  no WorkManager, no alarm (ADR 0010).
- **The platform stays behind one class.** `AndroidLocationDataSource` is the only file
  that imports `android.location`. It uses the platform fused provider and
  `LocationRequest` on API 31+ and GPS/NETWORK on 28–30; the API 28–30 path is compiled
  and unit-tested, not hardware-verified. Play Services location is deliberately not a
  dependency (ADR 0009). Swapping providers means replacing this class.
- **Truth is derived, never stored.** `LocationTruth.derive(state, now, policy, need)` is
  a pure function the ViewModel re-runs every second from the injected `Clock`, so a
  position that stops updating visibly ages. `LocationCopy.present` turns it into a
  vendor-neutral `LocationPresentationModel`; a future map consumes only that.
- **Consent is a separate object.** `LocationShareGrant` lives in `domain/location/share`
  and is consulted by `PermissionEvaluator` for `Action.ViewLocation` and by nothing
  else. No role reaches it (ADR 0012).

## The map and places (Phase 6)

```
OwnLocationPresenter ──┐
PlaceRepository (visible to me) ─┼─▶ MapViewModel ─▶ MapScreenState(markers, viewport, availability)
MemberLocationSource (Allowed only) ┘         ▼
                                       MapScreen ─▶ GoogleMapAdapter ─▶ maps-compose
```

- **The map renders; it never decides.** `MapPresenter` (pure, `domain/map`) is the only
  producer of `MapMarker`s: the own marker exists only when Phase 5's presentation has a
  coordinate; a member marker only when the evaluator's decision is `Allowed` and the
  reading is not stale; a place marker only for a place `PlaceVisibility` lets this
  person see. `GoogleMapAdapter` is the single file that imports vendor types (ADR 0013).
- **No key, no map — honestly.** `ManifestMapConfiguration` reads whether a key was
  injected at build time; `NotConfigured` skips map initialisation and the screen says
  so while location and places keep working. The non-map creation path ("Save here as
  a place") is what makes places usable on such a build and under TalkBack.
- **Places are private, encrypted user content.** `KeystorePlaceRepository` writes the
  whole list through `KeystoreRecordFile` (the Phase 3 mechanism, generalised), fails
  closed on corruption, and never repairs (ADR 0015).
- **Search is a contract; the provider is one file.** `domain/place/search` defines the
  data-source interface, error model and the cost policy (`PlaceSearchCoordinator`),
  tested against a fake. Phase 13 binds `data/place/search/GooglePlacesDataSource`
  (Places SDK for Android (New)) when the build has a key, and
  `UnavailablePlaceSearchDataSource` otherwise (ADR 0014, 0042).

### Phase 13 — the production map

```
OwnLocationPresenter ─────────────┐
PlaceRepository (visible to me) ──┤
MemberLocationSource (Phase 12) ──┼─▶ MapViewModel ─▶ MapStateAssembler (pure) ─▶ MapScreenState
RemoteLocationRepository.observeAll ┤        scope · camera mode · selection · pick
CircleRepository, LocationCloudService ┘
                                        MapScreen ─▶ GoogleMapAdapter (markers, CameraTarget, loaded)
```

- **Scope.** Everyone who shares with this person, or one circle — where the circle view
  keeps only the people the server listed for that circle, so a grant given elsewhere
  never leaks into it.
- **Nobody vanishes silently.** `MapPresenter.hidden` lists the people in scope who are
  not drawn with the one reason the viewer may know (stale with its age, not sharing
  with you, nothing received yet, stopped sharing); the screen shows them beside the
  drawn ones. A stale reading is never drawn as a position.
- **A problem dates the picture.** A failure to reach the server becomes a note
  ("showing what was last confirmed 5 min ago — you're offline"); valid local state is
  never erased by it.
- **Camera is a policy.** `CameraMode` → `MapCameraPolicy` → `CameraTarget`; a person
  exploring the map is never overridden by data (`domain/map/MapCamera.kt`, tested).
- **Meaningful places.** `PlaceKind` (Home / School / Work singular per owner, Custom
  unbounded; `PlaceRules`, enforced by `PlaceService`); a provider-sourced place keeps
  the confirmed name and kind, the coordinate, the address and the provider id.

## Events and notifications (Phase 7)

```
services (authorized) ─▶ CircleRepository.events ─┐
IdentityRepository.sessionState (Expired/Revoked) ─┼─▶ NotificationService
                                                    │     ├─ CircleEventAdapter → CiravaEvent (addressed, immutable)
                                                    │     ├─ NotificationPolicy.decide(event, PolicyContext) → NotificationDecision(reason)
                                                    │     └─ deliver: AndroidNotificationDelivery │ in-app banners │ deferred (quiet hours)
tap ─▶ MainActivity(singleTop) ─▶ PendingTargetStore ─▶ NotificationTargetResolver ─▶ route │ unavailable │ sign-in
```

- **Event ≠ notification.** `domain/event` holds the facts; `domain/notification` holds
  the decisions. The policy is pure and has no Android import (ADR 0016).
- **Nothing polls.** The service subscribes to the in-process event stream and the
  session state; the activity writes `AppForegroundState`; deferred events wait in
  memory. There is no WorkManager or alarm. Two services exist: Firebase's
  `CiravaMessagingService` (ADR 0036) and the location foreground service
  `ContinuousSharingService` (ADR 0040), which holds the foreground state and its
  notification while the engine collects under `CollectionMode.ContinuousSharing`.
  The location cloud (`data/location/cloud`, ADR 0038): `LocationCloudService` runs the
  publishing loop (session + switch + server grant + provider → `RemoteLocationUploadPolicy`
  → `/v1/location/publish`, one held point while offline) and the viewing loop (snapshot,
  then the OkHttp WebSocket or a 10 s poll by the server's `/v1/meta` mode);
  `RemoteLocationRepository` is the Keystore-encrypted, account-scoped cache of visible
  members' latest points and the map's `MemberLocationSource`; `LocationProviderSelector`
  chooses Play's fused client or the platform client behind `LocationDataSource` (ADR 0037).
  Firebase's `CiravaMessagingService` (ADR 0036): a push is a wake-up with an event id and a circle
  id, never content; the service fetches the circle snapshot through `CircleSync.refresh`
  within the platform's budget, and the fact enters this same pipeline as a local event.
  `data/push/PushGateway` implements `RemotePushDelivery`: it registers the platform's
  token for the session through `PushApi`, re-registers on rotation and new sessions with
  backoff, and reports `PushState` honestly (no Firebase settings on the build → unavailable,
  said so on the account screen).
- **Privacy is in the templates and the delivery** (ADR 0017); **authorization is in
  the resolver** (ADR 0018). Delivery knows nothing about Compose navigation; the
  navigation host owns `routeFor(target)`.
- **Preferences** are plain SharedPreferences behind `NotificationPreferencesStore`
  with a versioned codec — settings, not secrets.

## Safety (Phase 8)

```
SafetyService (authorized, locked) ─▶ SafetyRepository (Keystore file, retention) ─▶ .events ─┐
  ├─ start / confirmOkay / cancel / requestHelp / acknowledge / resolve                        ├─▶ NotificationService
  └─ evaluateDeadlines(now)  ◀── every read · foreground · safety-screen ticker (1 s)          │     └─ SafetyEventAdapter → CiravaEvent(Safety, …Urgent)
SafetySyncGateway ── interface only, no binding: nothing reaches another phone (BACKEND REQUIRED)
tap ─▶ NotificationTarget.OpenSafetyAlert(id) ─▶ NotificationTargetResolver (ViewSafety, now) ─▶ alert │ unavailable │ sign-in
```

- **Two aggregates.** `SafetySession` (`Active → Completed | Cancelled | Missed`) and
  `SafetyAlert` (`Open → Acknowledged → Resolved`), both with exhaustive transition
  tables and self-checking invariants (ADR 0019). A check-in confirmation completes a
  session; it is not a record.
- **Deadlines are evaluated, not scheduled.** `SafetySessionPolicy` derives `Missed`
  from the clock on every read; `SafetyService.evaluateDeadlines` records it once and
  raises the alert. Triggers: every read the screens make, the app coming to the
  foreground, the safety screens' ticker. No alarm, no WorkManager, no service; a miss
  found late carries `missedObservedAt` and the UI states the gap (ADR 0020).
- **Authorization is the same evaluator.** Six safety actions on
  `Resource.SafetyResource(circleId, subject)`; subject-only for start/end/resolve,
  audience (active members of the chosen circle) for view/acknowledge; no role read.
- **No position anywhere in safety data.** Alerts link to the map; visibility there is
  the location-sharing grant's decision (ADR 0012).
- **Persistence** is the ADR 0015 shape: `KeystoreSafetyRepository` + `StoredSafetyCodec`
  under alias `cirava.safety.v1`, fail-closed, with `SafetyRetentionPolicy` (7 days /
  50 records, INITIAL DEFAULTS) applied on load and write (ADR 0021).
- **Notifications** ride the Phase 7 pipeline: `EventCategory.Safety`,
  `EventPriority.Urgent` (audience-facing help request / missed check-in only),
  channel `cirava.safety` (HIGH) for alerts, `safety:<circleId>` grouping,
  `safetyEnabled` switch for routine activity only (ADR 0022).
- **Honesty is structural.** Every audience delivery is
  `DeliveryStatus.AwaitingRemoteCapability`; `SafetyCopy.REMOTE_LIMITATION` and
  `EMERGENCY_LINE` appear on every surface that implies reaching someone. Nothing calls
  emergency services; nothing claims delivery.

## Driving (Phase 9)

```
"Start driving" ─▶ DrivingService.startSession ─▶ DrivingRepository (Keystore record, retention) ─▶ .events ─┐
      │                    ├─ attaches, only while Active:                                                       ├─▶ NotificationService
      │                    │    LocationRepository.state.latest ─▶ DrivingEvidence (window, in memory) ─▶ EvidenceSummary   │     └─ DrivingEventAdapter → CiravaEvent(Driving) to grant holders
      │                    │    DeviceInteractionSource (screen receiver) + AppForegroundState ─▶ InteractionSummary
      │                    └─ evaluate(): Abandoned after 2 h unobserved — on reads, foreground, screen ticker
      └─ the driving screen is a location-visible screen: LocationHost.screenStarted/startCollecting, as the map
DrivingEvidencePolicy.assess(session, window, now) ─▶ DrivingAssessment(confidence, reasons)  ← "What Cirava can see right now"
DrivingShareGrant (subject → circle) ─▶ PermissionEvaluator ViewDriving (consent-gated, role-blind)
DrivingSyncGateway ── interface only, no binding: nobody else's phone is told (BACKEND REQUIRED)
```

- **Two aggregates, both summaries.** `DrivingSession` (`Active → Completed | Abandoned`)
  holds counts and a peak movement bucket, never a sample; `DrivingShareGrant` is
  consent for one circle. No position exists anywhere in the driving domain (ADR 0025).
- **Evidence is the Phase 5 truth, re-read.** `DrivingEvidence` keeps a sample's
  capture time, accuracy mode, mocked flag, source and platform speed; freshness is
  computed at assessment time. Stale, mocked, approximate or speedless samples can only
  lower a claim (ADR 0023).
- **The policy is pure and explains itself.** `MovementPolicy` buckets; `DrivingEvidencePolicy`
  answers `Unknown · NotDriving · PossibleDriving · LikelyDriving · UserStarted` with
  `EvidenceReason` codes. No sensors, no model, no cloud.
- **No background.** Observation only while the driving screen is open; abandonment
  instead of background ending; no new permission, service or alarm (ADR 0024).
- **Interactions are counts** from two permission-free facts, observed while a session
  is active and the preference allows; the receiver's registration is symmetric with
  the session (ADR 0026).
- **Notifications ride the Phase 7 pipeline**: `EventCategory.Driving`, two kinds,
  routine priorities on the General channel, `drivingEnabled` switch (prefs codec v3),
  `OpenDriving` target, addressed only to the grant's audience.
- **Safety stays authoritative.** The driving screen shows the active check-in
  read-only and links to Safety; nothing in driving mutates safety state.

## Messaging (Phase 10)

```
Circles (CircleRepository) ──reconcile on every read, write and circle event──▶ ConversationMembership intervals (join-forward)
"Send" ─▶ MessagingService.send: MessagePolicy.validate ─▶ PermissionEvaluator SendMessage ─▶ MessagingRepository
              (conversation record first, then index; LocalPending) ─▶ Optional<MessagingSyncGateway>  ← EMPTY on this build
                                                                          └─ absent → AwaitingRemote ("Waiting to send"); never Sent
RemoteBatch ─▶ MessagingService.ingest: sequence order · re-authorize · dedup by id · interval · settle own sends ─▶ .events
                                                                                                            └─ MessageReceived ─▶ NotificationService
                                                                                                                 └─ MessagingEventAdapter → CiravaEvent(Messaging) to members who can open it now
Direct conversation: StartDirectConversation on a MemberResource (shared active circle) · one per DirectPairKey · no search
Sign-out / revocation ─▶ repository.wipe() (files + key); Expired ─▶ unbind; a different owner ─▶ fresh store
```

- **Conversations rest on circles** (ADR 0027): one per circle, reconciled from circle
  membership with no second join; one per pair for direct conversations, only between
  active co-members of an active circle. Membership is an interval; history is
  join-forward and never backdated; a terminal membership purges the cache at once.
- **Authorization is the one evaluator** (ADR 0028): a conversation rule before the
  circle gate, `Resource.circleId` nullable only for `ConversationResource`, roles
  never read, every read re-authorized at read time (screens, adapter, resolver).
- **Persistence is the Phase 5–9 pattern, many records** (ADR 0029): index + per-
  conversation files under one alias with distinct associated data; the index is the
  authority; one recovery rule per fault; strict codec; retention on load and write;
  owner-bound; sign-out wipes files and key.
- **The sync boundary is real and empty** (ADR 0030): `MessagingSyncGateway` and
  `RemoteMessagingDelivery` through `@BindsOptionalOf`; stable operation ids; bounded
  manual retries; ingestion the only producer of `MessageReceived`; delivery states are
  acknowledgements, not hopes.
- **Notifications ride the Phase 7 pipeline**: `EventCategory.Messaging`, prefs codec
  v4 (`messagingEnabled`), General channel, "New message · In Family." / "New Cirava
  message", muted-conversation and open-conversation suppression, `OpenConversation`
  target re-authorized on tap.
- **The ViewModel reads through the service** on every store revision, session change,
  selection and a one-minute ticker while a messaging screen is visible; the detail
  screen reports the open conversation so a message for it is never also a banner.

## Navigation, trips and ETA (Phase 14)

```
Place / map point / member  ─▶ NavigationDestination (records how it was chosen; knows a stale member snapshot)
        │
        ▼  RoutePlanningGateway
BackendRoutePlanningGateway ─▶ POST /v1/routes:plan ─▶ RouteService (validate · hash-keyed Redis cache · limiter)
        │                                                      └─▶ GoogleRoutesProvider (4-field mask, CIRAVA_ROUTES_API_KEY — SERVER ONLY)
        ▼
RoutePlanSet(primary, alternatives) ─▶ Trip (replaceable route, stable id and shares)
        │
        ├─ DeviceLocationRepository.requestMode("trip", …)   ← the Phase 12 engine, a named demand, no new service
        │        └─▶ every fix ─▶ TripController.onLocation
        │                 ├─ TripProgressCalculator ─▶ TripProgress (measured *along* the route)
        │                 ├─ Eta ─▶ EtaSnapshot(arrivalAt, source: PlannedDuration|LiveRoute|Derived)
        │                 ├─ ArrivalPolicy ─▶ Approaching | Arrived | Uncertain (accuracy-widened, hysteresis, sticky)
        │                 └─ ReroutePolicy ─▶ Reroute | Hold(reason)   ← the only thing that may buy a route
        │
        ├─ NavigationBoundary ─▶ GoogleNavigationBoundary ─▶ Navigation SDK 7.9.0 (the Android-restricted key)
        │        └─ NavigationScreen hosts NavigationView with an explicit lifecycle; arrival is one more witness
        │
        └─ TripSharePublisher ─▶ TripSharingGateway ─▶ /v1/trips · /progress · DELETE /shares/{circle}
                 │                                          └─▶ TripService ─▶ trips + trip_shares (V006: label, state, ETA — no geometry)
                 │                                                    └─▶ RealtimeHub: trip · tripEnded  (the Phase 12 hub, no second stack)
                 ▼
        TripShareGrant (traveller → circle → *this trip*) ─▶ PermissionEvaluator ViewTrip on Resource.TripResource
```

- **Routing is a server capability, guidance a device one** — and that split is forced, not
  chosen: Google's Routes API takes IP restrictions only, so a routing key cannot be
  protected inside an APK. Two credentials, two homes, never merged (ADR 0043).
- **The Navigation SDK replaced the Maps SDK in place.** It ships
  `com.google.android.gms.maps.*` itself, so `play-services-maps` is gone and `maps-compose`
  builds against the SDK's bundled classes. `GoogleMapAdapter`, `MapCamera`, `MapMarker` and
  the Compose surface were **not** rewritten — the payoff of one vendor file per provider.
- **Seven types, one job each.** `NavigationDestination`, `RoutePlan`, `Trip`, `TripProgress`,
  `EtaSnapshot`, `ArrivalAssessment`, `RerouteDecision` — all pure, all in `shared`, all
  taking `now` as an argument, so a whole journey is a unit test. A reroute swaps the route
  and keeps the trip, its id and its shares: that is why the two are separate types.
- **Nothing buys a route on a fix.** A reroute needs a 120 m deviation sustained 30 s, a
  lapsed 2-minute cooldown and an unspent per-trip budget of 8. The ETA is derived on the
  device between route purchases and carries its `EtaSource` so a guess is never dressed as
  a live route.
- **Arrival is decided, not guessed.** Accuracy-widened radius, repeated confirmations, a
  stationary requirement, sticky once arrived, driving/walking presets. Driving *past* the
  destination does not complete a trip.
- **Consent is per trip.** `TripShareGrant` is one traveller, one circle, one trip —
  role-blind, revocable, optionally expiring. A location grant does not imply it and it does
  not imply a location grant, because a trip discloses a *destination*. `Resource.TripResource`
  carries the trip id so the rule itself checks that the grant in hand is for the journey
  being asked about.
- **The server holds a label, a state and an ETA.** No coordinate, polyline or trail has a
  column or a field; route geometry stays on the device that planned it. A finished trip is
  dropped after an hour — a trip is a live thing, not a history.
- **Revocation is immediate**, and a failure to share is never reported as sharing:
  `TripSharePublisher` rolls back a refused share or revocation and says so. Nothing is
  shared by default, and an audience is chosen per trip, never inherited.

## Events and the family planner (Phase 15)

```
Gathering (one row + a typed Recurrence, expanded on read; V007)
   │
   ├─ RecurrenceSchedule.expand(window) ─▶ occurrences        ← never materialised as rows
   │        └─ RecurrenceException                            ← "just that one Tuesday"
   │
   ├─ Attendee / Rsvp ──────────── answering the invitation   ┐ two decisions,
   └─ GatheringShareGrant ───────── being seen on the way      ┘ two controls, never merged
            │
            ▼
   PermissionEvaluator ViewGatheringArrival on Resource.GatheringAttendeeResource
            │
            ▼
   ArrivalVisibility.resolve(authorized, tripState, eta, etaFreshEnough)
            └─▶ NotStarted | EnRoute | Arrived | NotSharing | Unavailable      (never "late")

Venue ─▶ GatheringNavigation.destinationOf(gathering, linkToGathering = <the consent>)
            └─▶ NavigationDestination(source = Event, gatheringId) ─▶ the Phase 14 trip flow
                     └─▶ StartTripRequest.gatheringId ─▶ trips.gathering_id (V009, one way only)
                              └─▶ TripStore.tripsToGathering ─▶ the arrival line above

Tasks · Shopping · Birthdays · Announcements ─▶ one EventCategory.Planner, one preference
PlannerOutbox (encrypted, collapsing, bounded) ─▶ replayed on the device's own ids
Reminders ─▶ the existing 5-minute maintenance pass (FOR UPDATE SKIP LOCKED + reminder_sent_at, V008)
Realtime ─▶ RealtimeServerFrame.Planner(circleId, kind, id) on the Phase 12 hub — ids, never content
```

- **The gathering is Cirava's own object**, not a projection of a third-party calendar. Google
  Calendar integration is deliberately not a dependency; a family must be able to plan with no
  third party involved (ADR 0044).
- **One row, one rule, expanded on read.** Monthly occurrences are computed from the seed and
  never chained, because chaining makes a 31st clamp to the 28th and stay there.
- **Attending is not being followed there.** `Rsvp` and `GatheringShareGrant` are separate, and
  the grant is per *gathering* — the fourth grant of the same shape as 0012, 0025 and 0043, and
  none of them substitutes for another.
- **Five arrival states, because the distinctions are the product.** `NotSharing` (a choice) is
  not `Unavailable` (a gap) is not `NotStarted` (ordinary). Nothing computes or shows "late".
- **Event → place → navigation is a handoff.** The planner computes no route, owns no trip and
  starts no journey; the venue becomes a `NavigationDestination` and Phase 14 takes over
  unchanged. The destination is named after the *venue*, never the gathering title, because a
  trip's label is shown to the trip's audience.
- **The gathering link exists only where the consent does**, and travels one way: it is absent
  from `SharedTripDto`, so a circle watching a trip never learns which gathering it is for.
- **A trip to a gathering is reported with no circle audience — and only then.** Otherwise an
  unwatched journey is not uploaded at all. Even then no `trip_shares` row is created; the
  gathering's grant decides who may look.
- **Reminders are the server's**, on the pass that already exists. No `SCHEDULE_EXACT_ALARM`, no
  second scheduler, and a flat phone does not silently miss one.
- **One evaluator, thirteen new actions, replayed against real rows** by
  `CircleAuthorityParityTest`, so the app's rules and the server's cannot diverge silently.
- **Offline changes are kept encrypted and replayed by id.** Every operation carries the id the
  device generated and every keyed server write is idempotent, so a draining queue cannot make
  two dinners. Editing is deliberately not queueable.
- **Birthdays are typed in.** Cirava does not ask for the Contacts permission to learn four
  dates a year.

## Messaging synchronisation and the safety gateway (Phase 16)

```
Phone A                                 server (authority)                        Phone B
──────────────────────────────────────────────────────────────────────────────────────────────
compose
  ↓ clientMessageId + operationId       UNIQUE (conversation, client_message_id)
MessagingService.send ────────────────▶ allocate sequence under the row lock
  │  local first, AwaitingRemote        insert message + one change-log row
  │                                     + outbox event (ids, a sequence, no words)
  │                                            │
  │                                            ├─▶ RealtimeHub.publishMessaging  ─ by account,
  │                                            │      kind + sequence + id, never a body
  │                                            │            ↓
  │                                            │      SocketMessagingDelivery
  │                                            │            ↓ pull(stored cursor)
  │                                            └─▶ PushFanOut ─ FCM wake-up ─▶ same nudge
  ▼                                                                                   ↓
DeliveryState.Sent  ◀── the server's 2xx                                    ingest(batch)
DeliveryState.Delivered ◀── POST /acknowledge, and nothing else ◀───────────  acknowledge

offline: message rests Failed(retryable) ─▶ drain() on session ─▶ replayed by operationId
                                            oldest first, never collapsed
catch-up: GET /conversations/{id}/sync?after=<cursor> ─ one log, one cursor, every kind of change

Safety:  SafetyService (device) ─▶ SafetySyncGateway ─▶ /v1/circles/{id}/safety/*
                                        ↓                     safety_sessions / safety_alerts
         the five-minute pass notices a missed deadline    (identifiers, times, states — no coordinate)
```

- **The server owns identity and order; the phone's encrypted store becomes a cache plus a queue.**
  Two devices cannot agree on an order neither assigned, and a message that exists only on the phone
  that typed it is not a message anybody received.
- **Idempotency is a constraint**, not a convention: `UNIQUE (conversation_id, client_message_id)`.
  A retry returns the message that already exists with the sequence it already had, and the response
  says `duplicate` rather than leaving it to be inferred.
- **The wire speaks the client's own ids**, scoped by conversation. The server's id never leaves it;
  a read position stores the server's id internally and is translated at the boundary.
- **One append-only change log** is the cursor's spine — a kind, a message id, an account id, a time.
  Catching up is one indexed query against one cursor, and pruning the log throws away bookkeeping
  rather than conversation.
- **Delivery states have real sources, and `DeliveryTransitions` makes it structural.** Nothing
  reaches `Sent` except from an unsent state; `Delivered` only from `Sent`; neither goes backwards.
  FCM acceptance, a published frame and a dispatched outbox row set nothing.
- **Realtime for messaging is delivered by account.** The one place the existing architecture did not
  reach: every other frame is circle-addressed and a direct conversation has no circle. Safe because
  a frame is a nudge — the phone reads the conversation afterwards, authorised.
- **FCM wakes a phone for a new message and nothing else.** An edit or a reaction reaches a connected
  device over realtime and a disconnected one on its next sync.
- **Messaging keeps its own offline queue**, because the planner's collapses by key and two messages
  are two intents. What it gained is a **drain**: a session becoming usable empties it, oldest first,
  replayed by operation id. A dead network ends the drain; a refusal about one message is stepped over.
- **Ownership is the rule's answer.** `Resource.MessageResource` carries the sender and the evaluator
  refuses somebody else's message — the third application of `TripResource`'s principle (0043, 0044).
- **A refusal meaning "not yours at all" is reported as absent**, because a 403 on a direct
  conversation's id is a disclosure about two people.
- **The safety gateway is real**, and the server now notices a missed check-in — until Phase 16 only
  the subject's own device could, so a flat battery meant nobody was told at all. The miss records
  when it was *observed*, not when the deadline passed.
- **Safety holds no coordinate**, anywhere, and safety is not inserted into `messages`.
- **Messages are not dropped for age**; the change log is pruned after thirty days and a conversation
  nobody is in is closed, then dropped thirty days later.
- **Cirava does not claim end-to-end encryption**, and the contract says so: the server can read
  message bodies because it has to in order to store, order and deliver them.

## State management

- ViewModels expose a single `StateFlow<UiState>` per screen (sealed class or data class
  representing everything the screen needs to render). No exposed `MutableStateFlow`,
  no multiple ad-hoc flows per screen.
- Compose collects with `collectAsStateWithLifecycle()` (from `lifecycle-runtime-compose`,
  already a dependency) so collection stops when the screen is backgrounded.
- One-off events (navigation, snackbars) use a separate `Channel`/`SharedFlow`, never
  folded into the state object, to avoid re-firing on configuration change.

## Dependency injection

Hilt is wired at the application root (`CiravaApplication`, `@HiltAndroidApp`) and on
`MainActivity` (`@AndroidEntryPoint`). Modules bind one implementation per domain
interface (`IdentityModule`, `CircleModule`, `LocationModule`) and provide the injected
`Clock`, application scope and the policy defaults. ViewModels are `@HiltViewModel` and
obtained with `viewModel()`; `hilt-navigation-compose` has not been needed.

## Navigation philosophy

A single `CiravaNavHost` (`core/navigation/CiravaNavHost.kt`) owns one `NavHost` with
three nested graphs: `onboarding`, `auth`, `main`. The start graph is chosen by the pure
`RouteResolver` from `SessionState` and the onboarding flag; the launch gate
(`SessionGateViewModel`) waits for the stored session to be evaluated before rendering
anything, so the app never shows a provisional screen and then corrects itself. When
`SessionState` changes underneath the user (sign-out, expiry), the host navigates to
the matching graph with the back stack cleared. The host takes state and callbacks, not
a ViewModel, so it is testable with no DI.

## Testing philosophy

- JVM unit tests (`app/src/test`) cover ViewModels and use cases — pure Kotlin, no
  Android framework dependency, fast.
- Instrumented/Compose UI tests (`app/src/androidTest`) cover screen behavior that needs
  a real or simulated Android environment.
- A test is written when there is real logic to verify. No tests are added that merely
  assert placeholder/stub behavior — a passing test on fake code is worse than no test,
  because it looks like coverage that doesn't exist.

## Security & privacy (first-class, not an afterthought)

Cirava handles location and identity data for a safety product. These principles apply
from the first feature onward, even though no sensitive-data code exists yet.

**Committed product guarantees** (see `docs/adr/0003-consent-symmetric-visibility.md`):

- **Symmetric visibility by default** — if someone can see your location, you can see
  theirs. Configurable per circle, but symmetry is the default state.
- **An undisableable view audit log** — every member always sees who viewed their
  location and when. No tier, role, or circle owner can turn this off.
- **No covert tracking mode, ever.** Anyone being located always has a persistent,
  visible indication of it. This closes the app's worst abuse vector.
- **No sale of user data** — not to brokers, insurers, or as "aggregated" segments.

These are architectural constraints, not settings: a location read is an authorized,
logged operation, never a cache lookup.

Supporting principles:

- **No direct data access from UI/ViewModel.** All location, identity, and social-graph
  ("circles") data crosses an explicit repository interface. Nothing in `features/*` or
  `ui/` touches Room, DataStore, or a network client directly.
- **Explicit authorization boundary.** Any use case that reads or writes another person's
  data (a circle member's location, a shared trip) must go through an authorization check
  in the domain layer before reaching the repository — not something enforced only by a
  backend that a client-side bug could bypass in the UI.
- **Encrypted local storage.** Sensitive persistence uses an Android Keystore-backed
  AES-GCM key over an app-private file (`data/identity/KeystoreCredentialStore`), never
  plain `SharedPreferences` or an unencrypted database. `EncryptedSharedPreferences` is
  deprecated and is not used — see `docs/adr/0005-credential-storage.md`.
- **No secrets in source control.** API keys, signing credentials, and tokens live outside
  the repository (local `local.properties`/environment/secret manager), never hardcoded.
- **No logging of raw personal data.** Location coordinates, phone numbers, and precise
  timestamps of a person's movement are never written to logs or crash reports in
  plaintext.
- **`core/security`** (created) is the home for the auth/session boundary
  and shared encrypted-storage helpers once the first feature needs them — centralizing
  security-sensitive code instead of scattering it per-feature.
