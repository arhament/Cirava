# ADR 0032 — Backend foundation: Ktor, PostgreSQL/PostGIS, Redis, one contract

**Status:** Accepted (implemented in Phase 11b)
**Date:** 2026-09-18

## Context

Phase 11 (docs/ROADMAP.md §5, decisions D1–D6) needs a server that will become the
final authority for identity, membership and every protected operation, and that the
app on the Xiaomi can reach over the LAN today and over HTTPS from a free managed
runtime in 11e. Nothing about accounts or circles is in this sub-phase; 11b is the
ground the rest stands on, so its choices are the ones every later phase inherits:
the stack, the persistence rules, the request contract, the operational surface, and
how all of that is tested.

## Decision

1. **One deployable, modular by package.** `backend/` is a Ktor 3.6 application on
   Netty (`com.cirava.backend.ApplicationKt.module`), depending on `:shared` (ADR 0031)
   and never on `:app`. Packages are the future service boundaries — `api/`, `auth/`,
   `accounts/`, `devices/`, `sessions/`, `circles/`, `invitations/`, `authorization/`,
   `persistence/`, `events/`, `notifications/`, `infrastructure/` — and a package that
   needs its own process later is extracted, not rewritten. Java 17 target on the same
   Kotlin 2.2.10 the app uses; Ktor 3.6.0, kotlinx-serialization 1.11.0, coroutines
   1.11.0 are consumed as Kotlin-2.3-built libraries, which the 2.2.10 compiler reads;
   Kotlin-2.4-built libraries would not be, so upgrades move Kotlin first.

2. **PostgreSQL 17 + PostGIS 3.5 is the only authority.** Plain, parameterised JDBC
   through HikariCP behind a small `Db.transaction { tx -> … }` API — no ORM, no
   query DSL — so every statement is reviewable SQL and every write is inside an
   explicit transaction. Server-generated ids and UTC `timestamptz` are the record;
   the client's clock is never trusted. Schema changes are forward-only Flyway
   migrations (`db/migration/V###__name.sql`), checksum-validated on every start, with
   `clean` disabled. **Two roles from the first migration:** `cirava_migrator` owns
   the schema and runs migrations; `cirava_app` is the pool's identity and can only
   read and write rows (no DDL, no TRUNCATE; read-only on the migration ledger and on
   PostGIS's `spatial_ref_sys`). The superuser is never the application. A compromised
   process cannot rewrite the schema.

3. **Redis is transient by construction.** Rate-limit counters, one-time challenges
   (11c), short-lived caches and cross-instance fan-out. Losing every key is a
   slowdown, never a lost fact; nothing is read from Redis as a source of truth, and
   locally it runs with persistence off to make that impossible to forget.

4. **Transactional outbox** (ADR 0035): the event about a state change is written in
   the same transaction as the change; a dispatcher delivers it with bounded backoff
   and dead-letters what keeps failing. Redis pub/sub is never the durable path.

5. **The request contract every client is written against.**
   - `/v1` prefix; additive changes only; a breaking change is `/v2` beside it.
   - Explicit DTOs on the wire (kotlinx-serialization, `ignoreUnknownKeys = false` so a
     misspelt field is a 400, never a silently dropped one); never a domain object.
   - One error envelope for every failure: `{"error":{"code","message","requestId"}}`
     with codes `Unauthorized`, `Forbidden`, `NotFound`, `Conflict`, `ValidationFailed`,
     `PayloadTooLarge`, `RateLimited`, `Unavailable`, `InternalError`. No stack traces,
     driver or framework messages, and no difference in wording that reveals whether
     an account exists. Unknown routes and methods answer the same `NotFound`.
   - `X-Request-Id`: accepted when well-formed (8–64 `[A-Za-z0-9-]`), minted otherwise,
     always echoed, in every log line (MDC) and every error body.
   - Idempotency on meaningful mutations: `Idempotency-Key` (8–128 chars) scoped to
     the actor, stored in PostgreSQL with the request hash; a retry with the same
     request replays the stored response, a different request under the same key is
     `Conflict`, an in-flight first attempt is `Conflict`, and a failed attempt
     releases the key so the retry can run. 24 h retention, purged.
   - Rate limits in Redis, fixed window, keyed by policy name and the SHA-256 of the
     subject (never the raw address or account id). Writes fail closed when Redis is
     unreachable (`Unavailable`, `Retry-After: 5`); reads may fail open. The anonymous
     subject is the socket peer; only behind the platform proxy (`behindTls`) is the
     **last** `X-Forwarded-For` entry trusted, because everything before it is
     client-supplied.
   - A declared body over the ceiling (256 KiB default) is refused before it is read.
   - Security headers on every response: `X-Content-Type-Options: nosniff`,
     `Cache-Control: no-store`, `Referrer-Policy: no-referrer`, `Server: cirava` (no
     framework banner), and HSTS when behind TLS. Production is HTTPS only; cleartext
     exists for the local profile alone.

6. **Configuration fails closed.** `BackendConfig` resolves `application.yaml` then
   environment overrides once at start; secrets come only from the environment (or an
   injected secret file in 11e), never from a committed file. `CIRAVA_PROFILE`
   `staging`/`production` refuses the development password, plain HTTP, migrations at
   start and a localhost database URL, and exits before serving. `toString()` redacts
   the password so a config dump cannot leak it.

7. **Operational surface.** `/health/live` (the process answers) and `/health/ready`
   (PostgreSQL and Redis answer within 2 s each, else 503 naming the component —
   never a URL, version or credential). OpenTelemetry traces and metrics over
   OTLP/gRPC to whatever the environment names (Jaeger locally); HTTP server spans
   carry method, route, status and duration, and a redacting exporter strips
   `url.query`, `url.full`, `client.address`/`port`, `network.peer.*` and
   `user_agent.original` before export. Outbox counters
   (`cirava.outbox.dispatched/failures/dead_lettered`). Structured JSON logs
   (logstash encoder) with the request id; call logging records method, path and
   status only — never a query string or a body — and skips health probes.

8. **Local stack, LAN-reachable, secrets local.** `infra/local/docker-compose.yml`
   runs PostGIS, Redis and Jaeger bound to `127.0.0.1`; the backend binds `0.0.0.0:8080`
   so the Xiaomi reaches it on the LAN. The address is configuration
   (`CIRAVA_BACKEND_BASE_URL` on the app side, when 11c wires it), never a committed
   value. The development password is a documented local-only value that the
   production profile rejects.

9. **Tests are the acceptance.** Every backend integration test runs against real
   PostgreSQL/PostGIS and Redis in Testcontainers, provisioned by the same init script
   as the local stack, with migrations as the migrator and the pool as `cirava_app` —
   so the suite also proves the grants. Docker is required; a missing daemon fails
   the suite rather than skipping it. Covered in 11b: migrations (clean, no-op,
   tampered checksum refused, PostGIS geodesic distance, constraints, indexes, role
   privileges), outbox (atomic rollback, ordering and batches, backoff and
   dead-letter, lease across concurrent dispatchers, abandoned lease recovery,
   120 events × 4 dispatchers delivered exactly once), idempotency (state machine,
   scoping, release, expiry and purge, 16 concurrent claims → one owner, and the HTTP
   helper end to end), rate limits (limit, TTL, hashing, fail-closed vs fail-open on a
   dead Redis, 429 with `Retry-After` over HTTP, forwarded-address trust), the API
   contract (health shapes, degraded readiness, envelope on 404/405/400/413/415/500
   without internals, request ids, headers, HSTS), configuration (defaults, overrides,
   every production refusal, redaction), telemetry redaction, and authorization
   parity (`AuthorizationGolden` on the backend classpath). 49 tests, all green.

## Alternatives considered

- **Exposed / an ORM** — rejected for this phase: an extra API surface between the
  reviewer and the SQL, and a Kotlin-version coupling the shared module does not need.
  Plain JDBC with parameter binding is enough for the row shapes 11c/11d add.
- **Redis as the idempotency or outbox store** — rejected: a cache eviction would turn
  a safe retry into a double write.
- **Trusting the first `X-Forwarded-For` entry** — rejected: it is whatever the client
  sent and would let anyone choose their own rate-limit bucket.
- **Skipping integration tests when Docker is absent** — rejected: a skipped
  database test is not evidence.

## Consequences

- 11c and 11d add tables, routes and services inside this shape; nothing here needs
  to change for them. Authentication attaches an actor to the call
  (`ActorKeyAttribute`) and rate limits then key by account id instead of address.
- The local database can be reset with `docker compose down -v`; a changed migration
  before it is ever committed needs exactly that, and after it is committed it is a
  new migration, never an edit.
- Android is unaffected: `:app` does not depend on `:backend`; the Android build and
  both JVM suites pass unchanged.
