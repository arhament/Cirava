# Hosted environment (Phase 11e, docs/adr/0036)

One region, every part on a free allowance, secrets only in Secret Manager, the image built
from a commit. Nothing in this directory identifies a deployment: project ids, hosts, keys
and passwords live in `terraform.tfvars` (git-ignored) and in the providers.

## What it is

| Part | Service | Free allowance (as published on 2026-09-19 — check at sign-up) | Why this one |
|---|---|---|---|
| API | Google Cloud Run, request-based billing, scale to zero | 2 M requests, 360 000 GiB-s, 180 000 vCPU-s a month; HTTPS on `*.run.app` | HTTPS host for the passkey RP id and asset links without a domain; CPU only during requests, which is why the outbox dispatches inline (`CIRAVA_OUTBOX_DISPATCH_INLINE=true`) |
| Database | Neon PostgreSQL 17 (free plan) | 0.5 GiB storage, compute suspends when idle, 6 h point-in-time history; PostGIS available | Plain Postgres with the extension V001 needs; branches for a restore drill |
| Cache | Upstash Redis (free plan, TLS) | 256 MB, 500 000 commands a month | Rate limits and idempotency are small keys with TTLs |
| Push | Firebase Cloud Messaging | free | The only Android push; the backend talks to the HTTP v1 API directly with a service account (no Admin SDK) |
| Email | Brevo | 300 emails a day from a verified sender address, no domain needed | Sign-in codes without buying a domain |
| Alerts | Cloud Monitoring uptime check, log-based dead-letter alert, a $5 budget with emails at 20 % and 100 % | free within limits | The free-first constraint enforced before the first dollar |
| Images | Artifact Registry | 0.5 GB | Keeps the last five images, drops anything older than 30 days |

Cloud Run needs a billing account attached even for free-tier use; the budget alert is
there so that stays theoretical.

## What you create by hand (I cannot: accounts, terms, billing)

1. **Google Cloud project** with billing attached; note the project id and the billing account id.
   Install `gcloud`, run `gcloud auth login` and `gcloud auth application-default login`.
2. **Firebase project** on the same Google project; add an Android app with package
   `com.cirava.app`. From *Project settings → General* copy the four values for the phone build
   (`project_id`, `mobilesdk_app_id`, `current_key`, `project_number` — the same values
   `google-services.json` would carry) into `local.properties`:
   `CIRAVA_FIREBASE_PROJECT_ID`, `CIRAVA_FIREBASE_APP_ID`, `CIRAVA_FIREBASE_API_KEY`,
   `CIRAVA_FIREBASE_SENDER_ID`. Restrict the API key to the package and certificate. From
   *Service accounts* generate a private key (JSON): that document becomes the
   `fcm-service-account` secret.
3. **Neon** account → an API key.
4. **Upstash** account → a management API key (and the account email).
5. **Brevo** account → verify the sender address you will send codes from → an API key.
6. Install Terraform ≥ 1.6 (or run it from the `hashicorp/terraform` container as the
   validation below does).

## Order of operations

```bash
cp infra/cloud/terraform/terraform.tfvars.example infra/cloud/terraform/terraform.tfvars   # fill in; never commit
cd infra/cloud/terraform && terraform init && terraform apply -target=google_artifact_registry_repository.images
```

1. Build and push the image from a clean, committed tree:
   `infra/cloud/scripts/build-image.sh <project-id> [region]` → put the printed `image_tag` in `terraform.tfvars`.
2. `terraform apply` with `push_provider = "none"` the first time (the FCM secret has no version yet).
   It creates the database, the cache, the secrets (with the database and cache versions filled),
   the service account, the service, the migration job, the alerts and the budget. The service
   will not become ready yet: two secrets are still empty.
3. Add the secrets you own (values never touch a file in the tree):
   ```bash
   openssl rand -base64 48 | gcloud secrets versions add cirava-staging-auth-pepper --data-file=-
   printf '%s' "$BREVO_API_KEY" | gcloud secrets versions add cirava-staging-email-api-key --data-file=-
   gcloud secrets versions add cirava-staging-fcm-service-account --data-file=/path/to/service-account.json
   ```
4. Grant the application role once, as the owner (Neon's console shows the owner URL):
   `psql "$NEON_OWNER_URL" -f infra/cloud/scripts/grant-app-role.sql`
5. Migrate, deliberately: `gcloud run jobs execute cirava-backend-migrate --region <region> --wait`.
   The service never migrates at start in a hosted profile (`BackendConfig` refuses it).
6. Set `push_provider = "fcm"` and `terraform apply` again. `terraform output service_url` is the
   backend's origin; `GET <url>/health/ready` must answer `{"status":"ok",…}`.
7. Point the phone build at it: `CIRAVA_BACKEND_BASE_URL=https://…run.app` in `local.properties`
   (a release build refuses anything but https).

Every later release: commit → `build-image.sh` → new `image_tag` → migration job if the commit
added a `V###` file → `terraform apply`.

## Passkeys on the phone (the on-device ceremony, ADR 0033)

The RP id is the Cloud Run host (`rp_id`), and Android needs the app's signing certificate
published at `https://<host>/.well-known/assetlinks.json`, which the backend serves from
`CIRAVA_ANDROID_CERT_SHA256`. For the debug certificate:

```bash
keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android | grep SHA256
```

Put the `AA:BB:…` fingerprint in `android_cert_sha256`, and its base64url form in
`webauthn_origins` as `android:apk-key-hash:<base64url of the raw sha256 bytes>`
(`echo "AA:BB:…" | tr -d ':' | xxd -r -p | basenc --base64url | tr -d '='`). The release
certificate is added the same way when it exists. Then `BackendIdentityDeviceTest` and the
sign-in screen on the Xiaomi can run the real Credential Manager ceremony against the hosted
backend — the step ADR 0033 deferred to here.

## Backups and restore

Neon keeps point-in-time history for its retention window (6 h on the free plan). The copy you
own is `infra/cloud/scripts/backup.sh`: `pg_dump` through a container, encrypted with your GPG
key before it touches disk. Run it before every production migration. A restore drill is
`pg_restore` into a fresh Neon branch, then the backend's `migrate` against that branch must
report `migrated=0`.

## Validation done here

- `terraform init` + `terraform validate` + `terraform fmt -check` pass against the real
  provider schemas (google 6.50.0, kislerdm/neon 0.18.0, upstash 1.5.3) — see
  `.terraform.lock.hcl`. `terraform apply` needs the accounts above and has not been run.
- `CIRAVA_BACKEND_ONLY=true ./gradlew :backend:installDist` (the Dockerfile's build stage)
  builds without the Android module or SDK; `backend migrate` runs against the local stack and
  reports `migrated=0` on an up-to-date schema.
- The image itself (`docker build -f infra/cloud/Dockerfile .`) has **not** been built here — the
  developer machine's system disk had no room for the JDK and JRE base images on 2026-09-19 —
  so the Dockerfile is proven only through its build stage's Gradle invocation above. The first
  `build-image.sh` run is the first real build of it.

## Location cloud on this environment (Phase 12)

`CIRAVA_REALTIME_MODE=poll` is set in `main.tf`: on request-billed Cloud Run an open WebSocket
is one request for its whole life and the free allowance is about fifty connection-hours a
month, so phones poll the circle snapshot every 10 s while a map is open (a 304 when nothing
changed). Switch to `websocket` only on an always-on instance (`cpu_idle = false`,
`min_instance_count = 1`), which is not free. V005 adds the location tables; the migrate job
applies it. History defaults (1 day, 5-minute spacing, 400 points per account) were chosen for
Neon's 0.5 GiB. Before a Play release with continuous sharing: the Play Console
foreground-service type declaration for `location` (docs/adr/0040).

## Costs that are not free, deferred

A custom domain (the RP id is chosen so one can be added later without breaking passkeys —
ADR 0033), Google Maps Platform beyond its monthly credit (Phase 13), SMS (Phase 22).
