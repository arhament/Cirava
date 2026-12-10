# Cirava production setup — what is done, and your steps (2026-11-01)

Everything here is free unless it says otherwise. Steps that need an account, a login, accepting
terms or a card are yours: I cannot do those. When a step says *send me*, put the value in the file
named — never in chat — and tell me it is there.

| # | Part | Free? | Status |
|---|---|---|---|
| 1 | Hosting + domain + HTTPS | Yes — Oracle Always Free ARM machine + Tailscale Funnel | **Live on Oracle since 2026-11-22** at `https://cirava.tail95a261.ts.net` (production, FCM, Brevo, TURN); the release app signed in with a passkey and an email code. See *Running on Oracle* |
| 2 | Release signing key | Yes | **Done** — `D:\CiravaSecrets\cirava-upload.jks`, signed release APK verified |
| 3 | Firebase (notifications) | Yes | **Wired end to end**: the server has its service-account key (production, `push=fcm`) and the release app registered its token with it (2026-11-21). A delivered notification between two phones is not yet tested |
| 4 | Google Maps / Places | Free monthly allowance; a billing account is already attached (free trial) | **App key restricted** and still accepted on the phone (map engine running, no authorization failure; the map screen is screenshot-protected by design); the unused open key deleted |
| 5a | Brevo (sign-in email) | Yes, 300 a day, no card | **Already configured** in `infra/local/local.env` |
| 5b | Twilio (SMS) | **No** — a small trial credit, then paid per message; trial sends only to numbers you verify | Optional: contacts who use Cirava are told in the app for free |
| 6 | TURN relay (calls) | Yes | **Running on the Oracle machine** (coturn, `140.245.1.16:3478`, answers STUN from the internet); a call between two phones is not yet tested |
| 7 | Anthropic (assistant) | **No** — usage is paid | Optional: the assistant stays off and says so |
| 8 | Google Play Console + billing | **No** — US$25 once to register; selling Plus needs a payments profile | Needed only to publish on Play |

## Running on Oracle (2026-11-22)

- Oracle Always Free account (login `itsarhamsentertainments@gmail.com`, tenancy `M92Arham786`, India West
  (Mumbai), two-step verification on). `infra/oracle/launch-a1.mjs` retried "Out of host capacity" until it got the
  **ARM machine `cirava`: VM.Standard.A1.Flex, 2 OCPU / 12 GB, public IP `140.245.1.16`** (Ubuntu 24.04). An API
  key for it is `D:\CiravaSecrets\oci-api-key.pem` with `~/.oci/config`; SSH is `D:\CiravaSecrets\cirava-server-ssh`
  (`ssh -i … ubuntu@140.245.1.16`).
- It holds the tailnet name **`cirava`**, so `https://cirava.tail95a261.ts.net` (and the passkeys tied to it) moved
  with it. Stack in `~/cirava/selfhost`: `docker compose -f docker-compose.yml -f docker-compose.funnel.yml -f
  docker-compose.oracle.yml up -d`. The backend runs from a prebuilt install (`prebuilt/app`, built on the PC with
  `./gradlew :backend:installDist`); the TURN relay is on. Nightly database dumps land in `~/cirava/selfhost/backups`
  and, every 6 hours, `scripts/upload-backups.sh` (cron, `/etc/cron.d/cirava-backup-upload`) copies new ones to
  the private Object Storage bucket **`cirava-backups`** (Always Free 20 GB) through a write-only link that cannot
  read or delete (`infra/oracle/backup-bucket.mjs`; link in `D:\CiravaSecrets\backup-upload-url.env` and the
  server's `.env`, expires 2029-11-21). Download a dump from the console (*Storage → Buckets → cirava-backups*)
  to restore with `pg_restore`.
- Checked 2026-11-22: after `sudo reboot` everything (Docker, all containers, Tailscale, Funnel, the relay's
  firewall rules) came back by itself in ~47 s. SSH takes keys only; Ubuntu security updates install
  automatically.
- Standby: an AMD micro (`cirava-micro`, `130.210.84.2`, 1 GB) served Cirava for a night while ARM capacity was
  out; its backend is stopped and it keeps a copy of the data. It is free too; delete it once the ARM machine has
  run cleanly for a while.
- Brevo allows the sending addresses you authorised: `140.245.1.16` (ARM), `130.210.84.2` (micro), your home IP.
- Moving to another machine: copy the kit, `.env` (with `TURN_PUBLIC_IP`/`TURN_PRIVATE_IP`) and `secrets/fcm.json`
  (owner 999:999), restore a `pg_dump -Fc`, then rename the old machine in Tailscale and give the new one the
  hostname `cirava` and `tailscale funnel --bg http://127.0.0.1:8081`.

## Running on this PC (2026-11-21, now off)

Before Oracle, the server ran on this PC; its containers are stopped (volumes kept). Notes from that time:
published with **Tailscale Funnel** (free, no card; works behind this connection's carrier-grade NAT).

- Address: `https://cirava.tail95a261.ts.net` (Tailscale account: your Google sign-in; machine `cirava`).
  Funnel forwards it to Caddy on `127.0.0.1:8081` (`tailscale funnel --bg http://127.0.0.1:8081`, persists).
- Stack: in `infra/selfhost`, `docker compose -f docker-compose.yml -f docker-compose.funnel.yml up -d`; profile
  **production**, push **fcm** (`secrets/fcm.json`, git-ignored), email **brevo**; settings in the git-ignored
  `.env`. No TURN relay in this mode: calls use public STUN.
- Release app: `CIRAVA_RELEASE_BACKEND_BASE_URL=https://cirava.tail95a261.ts.net` in `local.properties`, signed
  with the upload key. Verified on the phone over mobile data: email sign-in, notification token, passkey.
- **What keeps it reachable (your settings):** the PC never sleeps while plugged in; Docker Desktop *Start Docker
  Desktop when you sign in* is on; the PC is on a network with working **IPv4** (home Wi-Fi). The Infinix hotspot
  gave IPv6 only; Docker's containers speak IPv4, so the server could not send email or notifications there.
- **Brevo blocks new IP addresses.** When the home connection's public IP changes, Brevo emails "Verify a new IP"
  and sign-in codes stop until you click *Yes, authorize the new IP address* (or turn IP blocking off under
  *Settings → Security → Authorised IPs*).
- If sign-in says "temporarily unavailable" after a network change: `docker exec cirava-caddy-1 wget -qS -O
  /dev/null https://api.brevo.com/v3/account` should answer (401 is fine). If it times out, restart Docker Desktop.

## 1. Hosting elsewhere (pick one)

**A. Oracle Cloud Always Free (recommended).**
1. Sign up at cloud.oracle.com (card asked for verification only; choose a home region near your users).
2. Create a VM: *Compute → Instances → Create*, shape **VM.Standard.A1.Flex** (Ampere), 2 OCPU / 12 GB,
   image **Ubuntu 24.04**, add your SSH key, keep the public IP.
3. In the VM's subnet *Security List*, add ingress rules: TCP 80, 443, 3478; UDP 3478, 49160–49200.
4. Get a name: sign in at duckdns.org, create `yourname.duckdns.org`, point it at the VM's public IP.
5. On the VM: install Docker (`curl -fsSL https://get.docker.com | sh`), copy the repository, then follow
   `infra/selfhost/README.md`. **Send me** the domain; I set `CIRAVA_RELEASE_BACKEND_BASE_URL` and build.

**B. This PC — ruled out (checked 2026-11-02).** The first hop after the router is `100.114.96.1`, in
the carrier-grade NAT range (100.64.0.0/10): the ISP shares one public address among many customers, so
nothing on the internet can reach a server here, whatever the router forwards. Use A.

Publishing on Play, in order, with every answer: `docs/store/publish-checklist.md`.

## 2. Release signing key — done

- Key: `D:\CiravaSecrets\cirava-upload.jks`, password in `D:\CiravaSecrets\release-signing.properties`,
  copy in `D:\CiravaBackups\signing\`. **Your step:** copy both files to a USB drive or a private cloud
  folder, and the password into a password manager. Read `D:\CiravaSecrets\README.txt`.
- Fingerprints (public): SHA-1 `31:08:05:82:21:7B:E0:F5:02:DB:55:CB:44:5F:EB:E1:33:D0:05:A2`,
  SHA-256 `86:AB:C2:57:36:02:FF:39:59:99:97:E4:89:9D:D8:C2:E5:72:75:BA:66:67:1F:97:9D:AB:0F:CF:40:D8:D2:79`.
- When you publish on Play, enrol in **Play App Signing** (default): Google then holds the final key and
  this one only uploads — recoverable if lost.

## 3. Firebase (free)

1. console.firebase.google.com → *Add project* → name "Cirava" (Analytics off is fine).
2. *Add app → Android*, package **`com.cirava.app`**, then *Add fingerprint* for **both** SHA-1s: the
   release one above and the debug one (`./gradlew :app:signingReport`, or ask me).
3. *Project settings → General* → from the Android app copy into `local.properties`:
   `CIRAVA_FIREBASE_PROJECT_ID`, `CIRAVA_FIREBASE_APP_ID`, `CIRAVA_FIREBASE_API_KEY`, `CIRAVA_FIREBASE_SENDER_ID`.
4. *Project settings → Service accounts → Generate new private key* → save the JSON as
   `D:\CiravaSecrets\fcm-service-account.json`. **Tell me**; I wire both sides and test a locked-phone
   notification. (On the server it becomes `CIRAVA_PUSH_PROVIDER=fcm`, and `CIRAVA_PROFILE=production`.)

## 4. Google Maps / Places

In console.cloud.google.com → *APIs & Services → Credentials*, open the key the app uses:
- *Application restrictions → Android apps*: add package `com.cirava.app` with the **release SHA-1**
  above (keep the debug one); later add Play's app-signing SHA-1 from Play Console.
- *API restrictions*: Maps SDK for Android, Places API (New), Navigation SDK if used.
- The server's Routes key: restrict by your server's IP once it has one.
A billing account with a card is required by Google for Maps Platform even within the free allowance;
set a budget alert (*Billing → Budgets*) of a few dollars.

## 5. Email and SMS

- **Brevo:** already set up for development. For the server, copy the same two values into
  `infra/selfhost/.env` (`CIRAVA_EMAIL_API_KEY`, `CIRAVA_EMAIL_FROM_ADDRESS`) — I can do it once the
  server exists. Make sure the sender address is verified in Brevo (*Senders, domains & dedicated IPs*).
- **Twilio (optional, paid):** sign up, buy or use the trial number, then put `TWILIO_ACCOUNT_SID`,
  `TWILIO_AUTH_TOKEN`, `TWILIO_FROM` in the server's `.env` with `CIRAVA_SMS_PROVIDER=twilio`.

## 6. TURN — built in

coturn runs in the kit with the secret `generate-secrets.sh` makes; the backend hands phones short-lived
credentials. Nothing to sign up for. Open the ports listed in step 1.

## 7. Assistant (optional): Gemini (free tier) or Anthropic (paid)

**Gemini:** aistudio.google.com → *Get API key* → create a key → `GEMINI_API_KEY` and
`CIRAVA_ASSISTANT_PROVIDER=gemini` in the server's `.env`. The default model is `gemini-3.5-flash-lite`.
On the free tier, Google uses the content to improve its products, so turn on billing for the key before
real people's questions go through it (docs/adr/0055).

**Anthropic:** console.anthropic.com → API key → set a monthly spend limit → `ANTHROPIC_API_KEY` and
`CIRAVA_ASSISTANT_PROVIDER=anthropic` in the server's `.env`.

Either key goes on the server only, never in the app or `local.properties`.

## 8. Google Play Console (US$25 once)

play.google.com/console → developer account (identity verification) → create the app `com.cirava.app`
→ upload `app-release.aab` (I build it) to *Internal testing* → add testers. Selling Cirava Plus needs a
payments profile, the products `cirava_plus` and `cirava_plus_family`, a service account with
financial access and a Pub/Sub topic — `docs/adr/0052` lists each. Until then the app says plans are not
on sale and gives everything free.

**Free alternative to Play:** share the signed APK directly (testers install it from a file); no
billing, no store listing, and updates must be installed by hand.

## Done in your Google account (2026-11-01)

- Firebase added to the existing Google Cloud project **Cirava (`cirava-509311`)**, Google Analytics **off**
  (Cirava does not track people; it would share usage data with Google).
- Android app `com.cirava.app` registered (App ID `1:121296987361:android:9bbf014b0b0621b66103a0`,
  sender ID `121296987361`) with release and debug SHA-1 and SHA-256.
- **API key 2** (the key the app uses for Maps) was usable by any application; it is now restricted to
  `com.cirava.app` (release and debug signatures) and `com.cirava.app.releasecheck` (debug).
- **Maps Platform API Key** (ends `n1rU0`), unused by Cirava and open to any application, was **deleted**
  (2026-11-01; restorable for 30 days under *Credentials → Restore deleted credentials*).
- Left as Firebase made it: *Browser key (auto created by Firebase)*, 25 Firebase APIs, no application
  restriction. Cirava does not use it; restrict it to your website once one exists, or delete it.

- **A dedicated key for the app's Firebase use**, "Cirava Android (Firebase)": Android apps only (the three
  entries above), and only the Firebase Installations and FCM Registration APIs. Its four values are in the
  git-ignored `local.properties`; `google-services.json` is kept in `D:\CiravaSecrets` (Cirava does not use it).
- **Why not the key in google-services.json:** Firebase assigned the app the server's *Cirava Routes Backend*
  key (ends `v-M3g`). Shipping it would expose the server key in every APK, and it cannot register for
  notifications anyway (Routes API only). Once the server has a fixed IP, restrict that key to the IP.

## Keeping Google Maps Platform at $0 after the free trial (2026-11-27)

The free trial ends **24 December 2026** (read in the console on 24 November: $300 of $300 left, $0 spent). After that
the Maps key stops working unless the billing account is upgraded. Upgrading does not cost anything by itself: Google
keeps the unused credit until the trial's end date, and every Maps Platform service has a **free amount every month**
that continues after the trial. Cirava stays at $0 as long as it stays under those amounts, and a **daily quota** is
the one thing that makes sure of it: when a quota is reached that service refuses requests until the next day, and
nothing is charged. A budget alert only sends an email.

What Cirava calls, priced from Google's global price list (read 2026-11-27,
[pricing](https://developers.google.com/maps/billing-and-pricing/pricing)):

| Service | Google's SKU | Free each month | Then, per 1,000 | Cirava's use |
|---|---|---|---|---|
| Map on the phone | Maps SDK | **Unlimited** | — | Every map screen |
| Place search suggestions | Autocomplete Session Usage / Autocomplete Requests | Unlimited when the search ends in a place / 10,000 | — / $2.83 | Place search |
| The chosen place | Up to release 1.0 (5): **Place Details Enterprise + Atmosphere**: the name was a Pro field, and a Pro field that *ends an autocomplete session* is billed at this SKU (seen in the billing report, 28 Nov). From the next release: **Place Details Essentials** (the name is taken from the chosen suggestion; only id, location and address are fetched) | **1,000** → **10,000** | $25.00 → $5.00 | Each place picked from search |
| Turn-by-turn in the app | Navigation SDK: Navigation Request | **1,000** | $25.00 | Each trip started with guidance |
| Routes from the server | Compute Routes Pro (traffic) | 5,000 | $10.00 | **Not used**: the server has no Routes key; trips open the phone's maps app |

Free amounts are per billing account per month, added up across its projects.

### Done 27 November 2026

The owner upgraded the billing account on 27 November. Read back afterwards in the console:

- **Account:** *Paid account*, $0.00 spent this month. The welcome credit carried over: $300.00 left, usable until
  24 December 2026.
- **Daily caps** (each read back from the Quotas page after saving): Places GetPlaceRequest **150**,
  AutocompletePlacesRequest **300**, the eight other Places requests **0**; Navigation SDK *Set Destination* **30**,
  *Set Destination with Route Token* **0**; Routes ComputeRoutes **0**, ComputeRouteMatrix **0**.
- **Budget "Cirava US$1 alarm":** the whole billing account, monthly, US$1, emails to billing admins at 50%, 90% and
  100% of actual spend, counted **before** credits, so it fires even while the credit pays.
- **Not available for Maps:** Google's new *spend cap enforcement* (a budget that pauses a service) covers only Cloud
  Run, Cloud Run Functions, Gemini API and Vertex AI, one service at a time. The daily caps are the stop for Maps.
- **Firebase *Browser key* deleted** (27 Nov, on the owner's yes): unrestricted, 25 APIs, and used by nothing: its last five characters are in neither the release APK, the server's settings nor `local.properties`. Restorable until 27 December under *Credentials → Restore deleted credentials*. Three keys remain: *API key 2* (the app's Maps key, Android-restricted), *Cirava Android (Firebase)* (Android-restricted, 2 APIs) and *Cirava Routes Backend* (Routes only, capped at 0 a day).

### Checked again, 28 November 2026 (read from the console, not from notes)

| What | Read | Verdict |
|---|---|---|
| Places per-day quotas | GetPlaceRequest 150 (30 since the change below), AutocompletePlacesRequest 300; GetPhotoMedia, LookupMedia, LookupReviewPosts, LookupUserContentSummary, SearchMedia, SearchNearby, SearchReviewPosts, SearchText **0** | As set. **GetPlaceRequest is too high** (below) |
| Navigation SDK per-day | Set Destination 30, Set Destination with Route Token 0 | As set |
| Routes API per-day | ComputeRoutes 0, ComputeRouteMatrix 0 | As set |
| Maps SDK for Android per-day | Map Loads, **Paid Map Loads**, **Street View Requests**: all **Unlimited** | Not capped. Cirava sets no map ID and shows no Street View, so it should never produce either; nothing stops them either |
| Projects on billing account 014E4E-3699D2-4614C2 | `cirava-509311` (the app); `cirava-509611` ("Cirava"); `project-2097c112-…` ("My First Project") | **The two others share Maps' free amounts.** Each has about 30 Maps services enabled and its own "Maps Platform API Key" with **no application restriction** and 35 APIs. Neither key is used by Cirava (their last five characters are in no APK, server setting or `local.properties`); no requests shown |
| Budget "Cirava US$1 alarm" | Whole billing account (3 projects), all services, monthly, $1, 50/90/100% of actual spend, savings **not** subtracted, email to billing admins and users | As set. Billing admins: one, the owner's Gmail address |
| App's Maps key ("API key 2") | Android apps: `com.cirava.app` with SHA-1 `31:08:05:…:05:A2` and `4B:E8:49:…:9A:68`, `com.cirava.app.releasecheck` with `4B:E8:…`; **35 APIs** allowed | Restricted to the app. The API list is wider than the three Cirava calls (Maps SDK for Android, Places API (New), Navigation SDK); the others are disabled in this project, so nothing bills through them today |
| "Cirava Android (Firebase)" | Same Android apps; FCM Registration API and Firebase Installations API only | As intended |
| "Cirava Routes Backend" | No application restriction; Routes API only | Harmless while Routes is capped at 0; used by nothing (not on the server) |
| On the Xiaomi, release 1.0 (5), after the browser key was deleted | Cold start 1.8 s; Maps SDK initialised, no authorization failure, the saved place drawn on the map; place search "Centaurus" → suggestions; picking "Centaurus Mall" → full address returned (not saved); server accepted the phone's push address 2 s after start (`PUT /v1/push/token` 204); no crash | Works |
| Billing report, November 1–27, by SKU | Maps SDK 184 · Autocomplete Session Usage 24 · **Place Details Enterprise + Atmosphere 6** · Autocomplete Requests 1; every line **$0.00**; total $0.00 | $0, but it shows the place pick's real SKU |

**Applied 28 November 2026, on the owner's yes, each read back from the console afterwards:**

1. **Place details cap: GetPlaceRequest 150 → 30 a day** (930 a month, under the 1,000 free of Enterprise + Atmosphere). The
   app-side change (take the name from the suggestion, fetch only Essentials fields) is made in the source on 28 Nov
   and ships in the next release; until that release is the one people have, keep the cap at 30. After it, the cap can
   go up (300 a day is under the 10,000 free of Essentials): that is a console change, made only on the owner's yes, and
   the first billing report after the release should show *Place Details Essentials*, not *Enterprise + Atmosphere*.
2. **The two other projects taken off the billing account**: "My First Project" (`project-2097c112-…`) and the second
   "Cirava" (`cirava-509611`). The billing account now has one project, `cirava-509311`. Reversible under
   *Billing → Account management*. Their unrestricted keys still exist but can no longer reach anything billable.
3. **Maps SDK for Android: Paid Map Loads 300 a day, Street View Requests 0 a day.** (Map Loads stay unlimited: the
   mobile Maps SDK SKU is free without limit.)
4. **The app's Maps key ("API key 2") narrowed from 35 APIs to 3**: Maps SDK for Android, Navigation SDK, Places API (New);
   its Android restriction is unchanged. **The unused "Cirava Routes Backend" key is not deleted**: the console accepted
   the delete twice and the key stayed, with no error shown. It can only call Routes, which is capped at 0 a day, so it
   cannot cost anything; delete it by hand if wanted. It is also in `D:\CiravaSecrets\google-services.json`, which
   Cirava does not use.

**After the changes, on the Xiaomi (release 1.0 (5), 28 Nov 06:41 PKT):** cold start 1.7 s; map drawn with no
authorization failure; place search suggestions; picking a place returned its details; the server accepted the
phone's push address 1 s after start; no crash.

A read-only check of the finalized SKU report is scheduled for 30 November 2026, 10:00 PKT (task `cirava-google-billing-sku-check`).

### The daily caps to set, straight after upgrading

Each is under a 31st of the free monthly amount, so a whole month at the cap is still free.

| API (Quotas page) | Quota | Set to | A month at the cap |
|---|---|---|---|
| Places API (New) | GetPlaceRequest per day | **150** | 4,650 < 5,000 |
| Places API (New) | AutocompletePlacesRequest per day | **300** | 9,300 < 10,000 |
| Places API (New) | GetPhotoMedia, LookupMedia, LookupReviewPosts, LookupUserContentSummary, SearchMedia, SearchNearby, SearchReviewPosts, SearchText per day | **0** | Cirava never calls them |
| Navigation SDK | its requests or destinations per day | **30** | 930 < 1,000 |
| Routes API | ComputeRoutes per day | **0** (or disable the API) | Unused |

What a cap means for people: on a busy day the 151st place picked, or the 31st guided trip, is refused until midnight
Pacific time; Cirava then says the search or guidance is unavailable. With a handful of testers this will not happen;
if it does, it is visible in the Quotas page and the cap can be raised knowingly, with its price.

### Also before or at the upgrade

- **The Firebase browser key** (auto-created, 25 Firebase APIs, no restriction) is not used by Cirava. Delete it, or
  restrict it, so it cannot be used by anybody against this project.
- **Routes API**: disable it (or cap it at 0) while nothing uses it.
- **A budget of US$1** on the billing account with emails at 50%, 90% and 100%: an alarm, not a stop.
- After the first month, *Billing → Reports*, grouped by SKU, should read $0 for every line.

### Harder stops, if ever wanted

A budget can trigger a small function that switches billing off for the project. That is a real stop, but it stops the
map, search and guidance for everybody until billing is switched on again, and it is more machinery to keep working.
With the caps above there is nothing for it to catch; it is not set up.

## Paid items, and what to avoid

| Item | Cost | Advice |
|---|---|---|
| Google Cloud free trial on `cirava-509311` | $300 credit, ends about 2026-12-23 | **Upgrade shortly before it ends** — Maps, Places, Navigation and Routes stop when a trial ends un-upgraded. Upgrading costs nothing by itself; the caps below keep usage inside the free allowance. Add a budget alert (~$5) under *Billing → Budgets & alerts*. |
| Firebase Cloud Messaging | free on every plan | Use it |
| Google Maps / Places | free monthly allowance | Fine for a small app now that the key is restricted |
| Google Play Console | US$25 once | Only to publish on Play; share the signed APK until then |
| Twilio SMS | paid per message | Not recommended yet — Cirava users are alerted free in the app |
| Anthropic API | paid per use | Not recommended yet — the assistant says it is not set up |
| A bought domain | ~US$10 a year | Optional — a free DuckDNS name works |
