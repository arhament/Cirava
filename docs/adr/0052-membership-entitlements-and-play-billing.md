# ADR 0052 — Membership: server-side entitlements and Google Play Billing

- **Status:** Accepted (Phase 23, 2026-10-30)
- **Context:** Phase 23 asks for a subscription model that never paywalls basic safety, Play Billing, a
  server-side entitlement service, grace periods and family plans. Cirava's other phases already decided
  that a phone's word is never a fact (location, calls, deletion); membership is money and follows suit.

## Decisions

1. **Safety is never a Plus feature.** Free, for everyone, forever: location sharing, check-ins, asking
   for help, safety alerts and emergency contacts, driving mode, messages, calls, places, trips, the
   planner, and every data right. A lapsed membership stops nothing that keeps a person safe.
   `BillingFlowTest.aFreePerson_withEnforcementOn_hasEverySafetyFeature` pins it, and no safety route
   reads `BillingService`.

2. **Plus is two things that cost Cirava money or are pure convenience:** the assistant (every question
   is paid to a model provider; ADR 0049) and more than three automation rules. Only *creating* a fourth
   rule is gated: rules a person already has keep running when Plus ends, because a rule may be
   "start a check-in when I drive" and silently stopping it would be a safety regression.

3. **The server decides, from Play.** The app sends a purchase token after Play reports a purchase; the
   server calls the Play Developer API (`purchases.subscriptionsv2.get`) as a service account, checks
   the product, checks that `obfuscatedExternalAccountId` is `BillingIdentity.obfuscate(account)` (set by
   the app at purchase; a SHA-256, so Google never learns the account id), stores the result and
   acknowledges the purchase (Play refunds anything unacknowledged after three days). A token another
   account holds, or one bound to another account, is refused (409).

4. **Play's states map to access** (`BillingService.entitles`): `active` and `in_grace_period` (Play is
   retrying a failed payment) — yes; `canceled` — yes until the paid time ends; `on_hold`, `paused`,
   `pending`, `expired` — no. A renewal we were not told about is believed for 3 days past the old expiry
   (`RENEWAL_LEEWAY`); after that, reading entitlements asks Play once (at most every 10 minutes).

5. **Real-time developer notifications prompt; they do not decide.** Play's Pub/Sub push reaches
   `POST /v1/billing/rtdn?token=<secret>`. The body names a token; the server re-reads that token from
   Play. A wrong secret is a 404; Play being down is a 503 so Pub/Sub retries.

6. **Family plan.** `cirava_plus_family` covers the buyer and the first six active members (by join
   time) of one active circle the buyer owns. The buyer chooses the circle at purchase and can move or
   clear it (`PUT /v1/billing/family`).

7. **Enforcement is off until the owner turns it on.** `CIRAVA_BILLING_ENFORCED=false` (the default):
   everyone has every Plus feature, the API says `source: not_enforced`, and the app says "Cirava isn't
   charging for Plus yet". Turning it on without `CIRAVA_BILLING_PROVIDER=play` is refused at start: a
   gate nobody can pass would take features away from everyone.

8. **Data rights.** `billing_purchases` is in the inventory, exported as `membership` without the
   purchase token (a credential), and deleted with the account. Google keeps its own order record.

## What is verified, and what is not

- Verified: 12 backend tests against a Play API the test controls (binding, refusal, states, grace,
  cancellation, missed renewal, family coverage and its limit of six, notifications, safety under
  enforcement); 8 app unit tests (prices from Play, Plus only when the server says so, pending payments,
  restoring a purchase the server has not seen, an unreachable server).
- **Not verified: a real purchase.** That needs a Play Console app with the two subscription products,
  license testers, a service account with *View financial data* and *Manage orders*, and a Pub/Sub topic
  — all owner actions. Until then the Membership screen honestly says plans aren't on sale.

## Owner steps to sell Plus

1. Play Console → Monetize → Subscriptions: create `cirava_plus` and `cirava_plus_family`, each with a
   monthly base plan, a grace period (Play's default 7 days) and account hold.
2. Create a service account; in Play Console → Users and permissions, grant it *View financial data* and
   *Manage orders and subscriptions*. Put its JSON in `CIRAVA_PLAY_SERVICE_ACCOUNT_JSON` (secret manager).
3. Pub/Sub: a topic Play may publish to, and a push subscription to
   `https://<api host>/v1/billing/rtdn?token=<CIRAVA_PLAY_RTDN_SECRET>`; set the topic in Play Console →
   Monetization setup.
4. Add license testers; buy with a test card; check the Membership screen says Plus and the server row.
5. Only then set `CIRAVA_BILLING_PROVIDER=play` and, when ready to charge, `CIRAVA_BILLING_ENFORCED=true`.
