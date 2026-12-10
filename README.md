# Cirava

A private safety, location and coordination app for families and friends. It answers one question,
*"are the people I care about okay?"*, without the surveillance and anxiety family-tracking apps usually
bring. It also has a **Google Gemini** assistant that answers using only facts it has checked.

## What it does

- **Honest live location.** Every position shows its age and accuracy ("Last known position, 18 min ago")
  instead of a confident dot.
- **Circles** for family and friends. Visibility works both ways, and an audit log shows who looked at
  your location.
- **Trips with ETA**, a family planner (events and tasks), messaging, voice and video calls, and safety
  check-ins and alerts.
- **Gemini assistant.** Ask "Where is everyone?", "Is anyone running late?" or "What's planned this week?"

## How it uses the Gemini API

The assistant runs on the backend through Gemini's `generateContent` API with function calling
(default model `gemini-3.5-flash-lite`). The code is in
[`GeminiAssistantModel.kt`](backend/src/main/kotlin/com/cirava/backend/assistant/GeminiAssistantModel.kt).

1. The phone sends the question. The backend offers Gemini a small set of tools: circle members, latest
   locations, trips, safety state, events and tasks.
2. Every tool call runs **as the person asking**, through the app's normal authorization rules, so Gemini
   can never see anything that person couldn't.
3. Gemini never receives coordinates, addresses, phone numbers or messages. It gets states and freshness,
   such as "updated 4 minutes ago".
4. The facts come back to the phone as **cards** built from the app's own data, so a wording mistake by
   the model can't change a number.
5. Gemini can only *propose* adding a task. Nothing happens until the person taps Confirm.

Design notes: [ADR 0049](docs/adr/0049-assistant-tools-and-provider-boundary.md) (assistant) and
[ADR 0055](docs/adr/0055-gemini-assistant-provider.md) (Gemini).

## Project layout

| Folder | What it is |
|---|---|
| `app/` | Android app: Kotlin, Jetpack Compose, Hilt, Google Maps / Places / Navigation SDKs, WebRTC |
| `backend/` | Kotlin + Ktor server: PostgreSQL/PostGIS, Redis, the assistant |
| `shared/` | Domain code shared by the app and the backend |
| `infra/` | Docker Compose for local and self-hosted runs, plus validation scripts |
| `docs/` | Architecture decisions (`docs/adr`), operations, privacy, security |

## Run it locally

You need JDK 17+, Android Studio, and Docker Desktop.

**1. Database and cache**

```
docker compose -f infra/local/docker-compose.yml -p cirava-local up -d postgres redis
```

**2. Backend with Gemini**

Copy `infra/local/local.env.example` to `infra/local/local.env`. Git ignores this file, so it is never
committed. Add these lines:

```
CIRAVA_ASSISTANT_PROVIDER=gemini
GEMINI_API_KEY=<your key from aistudio.google.com/apikey>
```

Then build and start the backend:

```
./gradlew :backend:installDist
bash infra/local/run-backend.sh
```

It listens on port 8080. Sign-in codes stay in memory: read them at
`http://127.0.0.1:8080/v1/_local/mail?to=<email>`.

**3. Android app**

In `local.properties` (also git-ignored), set:

```
MAPS_API_KEY=<a Google Maps key restricted to this app>
CIRAVA_BACKEND_BASE_URL=http://<this PC's LAN address>:8080
```

Then run `./gradlew :app:assembleDebug` and install the APK on a phone on the same network.

## Keys and secrets

This repository contains **no API keys or passwords**. Every key lives in a git-ignored file
(`infra/local/local.env`, `local.properties`, `infra/selfhost/.env`) or in the server's environment.
The Gemini key is used only by the backend: it is sent in a request header, never in a URL, and never
logged. `infra/local/release-apk-audit.mjs` fails a release build if a backend key ends up in the APK.

## Tests

```
./gradlew :backend:test
```

The full backend suite (480 tests) needs Docker. It includes the Gemini adapter's tests against a local
stand-in for the API.
