# Real-device acceptance tests

Each test below needs something this machine cannot supply: a hosted HTTPS server, a second phone, a
real journey, or a provider account (docs/ops/external-integrations.md). None has been run. Record a
result only from what happened. A screen that says "sent" is not evidence that something arrived. Use
the server-side check named in each test.

Conventions:
- **A** is the owner's phone and **B** a second Android phone, each signed in to a different test
  account in the same circle.
- "Server check" means the backend log or the API, read on the PC.
- Save screenshots and the `adb logcat -d` output in a dated folder.

## 1. Passkeys
**Needs:** hosting with HTTPS, `assetlinks.json` at `https://<domain>/.well-known/`,
`CIRAVA_WEBAUTHN_RP_ID`, and a build signed with the key named in assetlinks.
1. On A: You → Account & security → Passkeys → Add a passkey. Approve with the fingerprint.
2. Sign out, then sign in with "Use a passkey".
3. On another phone with no passkey, confirm that the email code still works.

**Pass:** sign-in succeeds with no email code, and the server's security history shows a passkey
sign-in. **Fail:** any "relying party" or "domain" error. Check assetlinks against the signing
SHA-256.

## 2. Maps and Places with release signing
**Needs:** a Maps API key restricted to the package and to the Play signing SHA-1.
1. Install the Play-signed build from the internal track.
2. The map renders tiles. Places → search "school" returns results.

**Pass:** tiles and results appear. **Fail:** a grey map. Fix the key restriction; never remove it.

## 3. Trip watch arrival
**Needs:** a real trip of at least 1 km.
1. On A: set a destination, start a trip, and choose "tell my circle when I arrive".
2. Travel there with the phone locked.

**Pass:** B is told of the arrival within a few minutes of reaching the place, and the server log shows
the arrival fact. Note the delay.

## 4. Route deviation
1. As in test 3, then leave the route by more than the configured distance for several minutes.

**Pass:** an alert "went well off their route" reaches B, and A can mark it okay. It must not fire
on a short detour.

## 5. Location sharing while moving
1. A shares its location with B, then A walks or drives for 15 minutes with the phone locked and the
   app swiped away.

**Pass:** B's map updates A's marker with "Live" or recent freshness throughout, and the freshness
label is honest when updates pause.

## 6. Notifications on a locked phone (FCM)
**Needs:** Firebase configured (`CIRAVA_PUSH_PROVIDER=fcm`).
1. Lock B with the screen off for 10 minutes.
2. A sends a message, then asks for help.

**Pass:** both notifications arrive on B's lock screen. The help request uses the safety channel
and is not silenced by Do Not Disturb if the person allowed that. Server check: the push provider
accepted both.

## 7. Two-device calls, same Wi-Fi
1. A calls B; B answers. Talk for 1 minute, then switch to video.

**Pass:** both people hear and see each other. Hanging up on either side ends the call on both.

## 8. Calls across networks (TURN)
**Needs:** `CIRAVA_TURN_URLS` and `CIRAVA_TURN_SECRET`.
1. A on Wi-Fi, B on mobile data. Repeat test 7.

**Pass:** media flows. The TURN server's log shows a relayed allocation. Without TURN, expect a
failure that the call screen says honestly.

## 9. Assistant (Anthropic)
**Needs:** `CIRAVA_ASSISTANT_PROVIDER=anthropic`, `ANTHROPIC_API_KEY` and a spend limit.
1. Ask: "Is anyone on their way home?", "Add milk to the shopping list".

**Pass:** answers state only facts that Cirava holds (compare with the map and planner). The
shopping item is only proposed until you confirm it. Ask about someone who shares nothing: the answer
must say it doesn't know, never guess.

## 10. SMS to an emergency contact
**Needs:** Twilio (`CIRAVA_SMS_PROVIDER=twilio`), with a contact's number that you own.
1. Add yourself as an emergency contact by phone number on A, then ask for help.

**Pass:** the text arrives. It never claims emergency services were contacted. The contact status
on A changes from "not reached" to sent. Server check: a Twilio message SID is logged without the
number.

## 11. Play Billing
**Needs:** products `cirava_plus` and `cirava_plus_family`, a license tester account, the service
account and RTDN.
1. As the license tester, buy Plus. Then cancel it in Play.

**Pass:** the server grants the entitlement after verifying with Play, and the RTDN for the
cancellation is received. Safety features work identically with and without Plus.

## 12. TalkBack walkthrough
Follow docs/a11y/talkback-walkthrough.md. Only the owner turns TalkBack on.
