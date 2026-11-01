# Self-hosted Cirava (free)

One machine runs everything: the backend, PostgreSQL 17 + PostGIS, Redis, free HTTPS (Caddy with
Let's Encrypt), a TURN relay for calls (coturn) and nightly database dumps. No paid service.
The other way to host — Google Cloud Run with Neon and Upstash — is in `infra/cloud`; it is also
within free allowances but needs a card on the Google billing account.

## Where to run it

| Machine | Cost | Card | Notes |
|---|---|---|---|
| **Oracle Cloud "Always Free" VM** (Ampere A1, up to 4 cores / 24 GB) | free | asked for identity verification, not charged on Always Free | Recommended: always on, a fixed public IP, nothing at home exposed |
| **This PC** (Docker Desktop) | free | none | Must stay on; the router must forward the ports below; many home connections (CGNAT) cannot accept incoming connections at all — check first |

A name for the machine: a free **DuckDNS** subdomain (`yourname.duckdns.org`, sign in with
GitHub or Google). A bought domain (~US$10 a year) also works and looks better to users.

## Ports to open (firewall / router)

| Port | For |
|---|---|
| 80/tcp, 443/tcp | HTTPS and the Let's Encrypt challenge |
| 3478/udp and 3478/tcp | TURN/STUN |
| 49160–49200/udp | TURN media relay |

## Install

```sh
git clone <your copy of the repository> cirava && cd cirava/infra/selfhost
cp .env.example .env
sh scripts/generate-secrets.sh >> .env       # random passwords, pepper, TURN secret — keep .env private
nano .env                                     # fill every FILL: domain, ACME email, Brevo key and sender
docker compose up -d --build
docker compose logs -f backend                # wait for "Responding at"
curl https://YOUR_DOMAIN/health/ready         # {"status":"ok","components":{"database":"ok","redis":"ok"}}
```

Then build the app for it: in `local.properties` set `CIRAVA_RELEASE_BACKEND_BASE_URL=https://YOUR_DOMAIN`
and run `./gradlew :app:assembleRelease` (the build refuses anything but https).

## Passkeys

`well-known/assetlinks.json` names the upload key's fingerprint. Once the app is on Google Play
with Play App Signing, add the **app signing** key's SHA-256 from Play Console as well, and set
`CIRAVA_WEBAUTHN_ORIGINS` to the value `scripts/android-origin.sh <that fingerprint>` prints.

## Upgrades and backups

- Update: `git pull && docker compose up -d --build` (the `migrate` step applies new migrations first).
- Dumps land in `./backups` nightly, 14 kept. **Copy them off the machine** too; restore with
  `pg_restore -h … -U cirava_migrator -d cirava --clean <file>` (rehearsed in `infra/local/dr-restore-drill.sh`).

## Rehearse on a PC first

`docker-compose.localtest.yml` runs the same stack on `https://localhost:8443` with Caddy's local CA:
```sh
cp .env.example .env.localtest && sh scripts/generate-secrets.sh >> .env.localtest   # set CIRAVA_DOMAIN=localhost
docker compose --env-file .env.localtest -f docker-compose.yml -f docker-compose.localtest.yml up -d --build
```
