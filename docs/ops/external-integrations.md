# External integrations: what the owner sets up

**State on 2026-11-24.** Live: hosting (Oracle Always Free + Tailscale Funnel, not the GCP plan in row 1), release
signing, passkeys, Firebase (accepted by Google for the owner's phone; not yet seen on a phone), Brevo, Maps SDK and
Places, the TURN relay (relay to relay over UDP and TCP measured on the server, 0% loss; not yet between two
phones). Off: SMS, the assistant, Routes (no server key, so Cirava trips say they are unavailable and directions open
in the phone's maps app), Play Billing. Not done: penetration test, legal review.

Each row needs an account, terms accepted, often billing, and a secret that only the owner may create and hold. Secrets go in the
hosting platform's secret manager — never in the repository, never in an APK. The backend refuses to
start in staging/production with a missing or development value (`BackendConfig.validate`).

| # | Integration | Owner creates | Cirava setting(s) | Built and tested here |
|---|---|---|---|---|
| 1 | **Hosting, domain, HTTPS** | A domain; a GCP project (Cloud Run + Cloud SQL Postgres 17/PostGIS + Memorystore Redis) per `infra/cloud` | `CIRAVA_DB_*`, `CIRAVA_REDIS_URI`, `CIRAVA_HTTP_BEHIND_TLS=true`, `CIRAVA_PROFILE=production`; app `CIRAVA_RELEASE_BACKEND_BASE_URL=https://…` | Local stack; restore drill; failure drills; load baseline |
| 2 | **Release signing, Play App Signing** | Upload keystore (kept off this repo); enrol in Play App Signing | `CIRAVA_RELEASE_STORE_FILE/PASSWORD`, `CIRAVA_RELEASE_KEY_ALIAS/PASSWORD` | `releaseCheck` build proven on the phone |
| 3 | **Passkeys** | `assetlinks.json` at `https://<domain>/.well-known/` naming the app's signing SHA-256 | `CIRAVA_WEBAUTHN_RP_ID=<domain>`, `CIRAVA_WEBAUTHN_ORIGINS` | Server ceremony tests; device check blocked on a real HTTPS RP |
| 4 | **Firebase Cloud Messaging** | Firebase project; Android app registered; a service account | App `CIRAVA_FIREBASE_*`; backend `CIRAVA_PUSH_PROVIDER=fcm`, `CIRAVA_FCM_SERVICE_ACCOUNT_JSON` | `FcmPushSender` against a stand-in |
| 5 | **SMS** | Twilio account, a sending number or Messaging Service, PK sender registration if required | `CIRAVA_SMS_PROVIDER=twilio`, `TWILIO_ACCOUNT_SID`, `TWILIO_AUTH_TOKEN`, `TWILIO_FROM` | `TwilioSmsProvider` (new) + `TwilioSmsProviderTest` against a mock Twilio |
| 6 | **TURN relay** | coturn on a VM (or a managed TURN service), with `use-auth-secret` | `CIRAVA_TURN_URLS`, `CIRAVA_TURN_SECRET`, `CIRAVA_ICE_STUN_URLS` | HMAC credentials tested; calls proven on one network only |
| 7 | **Assistant model: Gemini or Anthropic** | Gemini: a Google AI Studio API key (free tier, or billing enabled for real users' data). Anthropic: a Console account, an API key and a spend limit | `CIRAVA_ASSISTANT_PROVIDER=gemini` + `GEMINI_API_KEY`, or `=anthropic` + `ANTHROPIC_API_KEY`; optional `CIRAVA_ASSISTANT_MODEL` | Assistant flow against a scripted model; both adapters against local API stand-ins (docs/adr/0055) |
| 8 | **Google Maps Platform** | API keys restricted by app (package + debug and Play signing SHA-1) for Maps/Places/Navigation SDK; a server key restricted by IP for Routes | App `MAPS_API_KEY`; backend `CIRAVA_ROUTES_API_KEY` | Map renders with the debug key; release SHA-1 not yet added |
| 9 | **Google Play Billing** | Products `cirava_plus`, `cirava_plus_family`; license testers; a service account with financial and order permissions; a Pub/Sub topic + push subscription | `CIRAVA_BILLING_PROVIDER=play`, `CIRAVA_PLAY_SERVICE_ACCOUNT_JSON`, `CIRAVA_PLAY_RTDN_SECRET`, later `CIRAVA_BILLING_ENFORCED=true` | `BillingFlowTest` against a controlled Play API (docs/adr/0052) |
| 10 | **Email** | Brevo account, verified sender domain | `CIRAVA_EMAIL_PROVIDER=brevo`, `CIRAVA_EMAIL_API_KEY`, `CIRAVA_EMAIL_FROM_ADDRESS` | Local sink; production refuses the sink |
| 11 | **Privacy policy, legal** | Legal entity, a public policy URL, review of `docs/privacy/*`, an account-deletion web link | Play Console fields | Drafts written from the data inventory |
| 12 | **Penetration test** | An external tester against a hosted staging environment | — | Internal reviews only |

## Order

Hosting (1) → signing (2) → passkeys (3) and FCM (4) → Play internal testing track → Billing (9) with
license testers → SMS (5), TURN (6), Anthropic (7) as each is wanted → penetration test (12) → legal (11)
→ production track.

Once an integration is live, prove it with its procedure in docs/ops/device-acceptance.md before calling it done.
