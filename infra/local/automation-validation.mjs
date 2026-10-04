// Automation, exercised end to end between two accounts against a running backend.
//   CIRAVA_BASE=http://127.0.0.1:8080 node infra/local/automation-validation.mjs
//
// This is the gate for the one property the whole subsystem exists to guarantee: **a rule is an
// intent, never a grant**. Two real accounts, a real circle, a real rule, a real event — and then
// the authorization is taken away and the same event happens again.
//
// What it proves that a unit test cannot: that a fact reaches the engine from the product rather
// than from a test harness. Before Phase 17 Checkpoint H nothing in the running server called
// `onFact` except the scheduled pass, so every assertion below about a rule firing would have
// failed while every unit test stayed green.
//
// It is NOT two Android devices: it proves the server and the wire, not two phones, and a gate that
// records it must say so. Sign-in reads the code from the in-memory mail sink and ABORTS if
// /v1/_local/mail is absent, so this can never send real email.
import { randomUUID } from 'crypto';

const BASE = process.env.CIRAVA_BASE || 'http://127.0.0.1:8080';
const SENTINEL = 'ZZAUTOSENTINEL'; // never appears in the product; privacy-audit-automation.sh greps for it
const results = [];
let failures = 0;

function check(name, ok, detail = '') {
  results.push({ name, ok, detail });
  if (!ok) failures++;
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? '  -- ' + detail : ''}`);
}
function die(msg) { console.error('ABORT: ' + msg); process.exit(2); }

async function req(method, path, opts = {}) {
  const { token, body, idem } = opts;
  const headers = {};
  if (token) headers['Authorization'] = `Bearer ${token}`;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (idem) headers['Idempotency-Key'] = idem;
  const r = await fetch(BASE + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  const text = await r.text();
  let json = null;
  try { json = text ? JSON.parse(text) : null; } catch { /* keep text */ }
  return { status: r.status, json, text };
}

const device = (n) => ({ deviceId: `p17auto${n}`, name: `Automation validator ${n}`, platform: 'android', appVersion: '1.0' });

async function signIn(label, email, n) {
  const start = await req('POST', '/v1/auth/email/start', { body: { email, device: device(n) } });
  if (start.status !== 202) die(`${label} start returned ${start.status}: ${start.text.slice(0, 200)}`);
  const mail = await req('GET', `/v1/_local/mail?to=${encodeURIComponent(email)}`);
  if (mail.status !== 200) die(`${label}: the mail sink is not present (HTTP ${mail.status}) -- refusing to continue`);
  const last = mail.json[mail.json.length - 1];
  if (!last) die(`${label}: no message in the sink`);
  const code = (last.text.match(/\b(\d{6})\b/) || [])[1];
  if (!code) die(`${label}: no code in the sink message`);
  const verify = await req('POST', '/v1/auth/email/verify', { body: { challengeId: start.json.challengeId, code, device: device(n) } });
  if (verify.status !== 200) die(`${label} verify returned ${verify.status}: ${verify.text.slice(0, 200)}`);
  return { token: verify.json.session.accessToken, accountId: verify.json.session.accountId, email };
}

async function circleWith(owner, ...others) {
  const created = await req('POST', '/v1/circles', {
    token: owner.token, idem: randomUUID(), body: { displayName: 'Automation gate', kind: 'Permanent' }
  });
  if (created.status !== 201) die(`circle create returned ${created.status}: ${created.text.slice(0, 200)}`);
  const circleId = (created.text.match(/"circleId":"([^"]+)"/) || [])[1];
  if (!circleId) die('no circleId in the create response');
  for (const other of others) {
    const inv = await req('POST', `/v1/circles/${circleId}/invitations`, {
      token: owner.token, idem: randomUUID(), body: { recipientAccountId: other.accountId }
    });
    if (inv.status !== 201 && inv.status !== 200) die(`invite returned ${inv.status}: ${inv.text.slice(0, 200)}`);
    const accepted = await req('POST', '/v1/invitations/accept', {
      token: other.token, idem: randomUUID(), body: { token: inv.json.token }
    });
    if (accepted.status !== 200) die(`accept returned ${accepted.status}: ${accepted.text.slice(0, 200)}`);
  }
  return circleId;
}

/** A gathering, hosted by whoever asks for it, starting far enough ahead not to be "starting soon". */
async function gathering(host, circleId) {
  const id = randomUUID();
  const startsAt = new Date(Date.now() + 6 * 3600_000).toISOString();
  const endsAt = new Date(Date.now() + 8 * 3600_000).toISOString();
  const created = await req('POST', `/v1/circles/${circleId}/gatherings`, {
    token: host.token,
    body: {
      gatheringId: id, title: 'Automation gate dinner', startsAt, endsAt, zone: 'Asia/Karachi',
      venue: null, recurrence: null, visibility: 'Circle', invite: []
    }
  });
  if (created.status !== 201) die(`gathering create returned ${created.status}: ${created.text.slice(0, 200)}`);
  return id;
}

async function executionsOf(actor, automationId) {
  const r = await req('GET', `/v1/automations/${automationId}/executions`, { token: actor.token });
  if (r.status !== 200) return { status: r.status, outcomes: [] };
  return { status: r.status, outcomes: (r.json.executions || []).map((e) => e.outcome) };
}

async function main() {
  const probe = await req('GET', '/health/live');
  if (probe.status !== 200) die(`the backend at ${BASE} is not answering (HTTP ${probe.status})`);
  const sinkProbe = await req('GET', '/v1/_local/mail?to=probe@example.com');
  if (sinkProbe.status !== 200) die('the in-memory mail sink is absent: start the backend with CIRAVA_EMAIL_PROVIDER=local');

  // The routes must exist before anything below means anything. A 404 would otherwise make several
  // of the checks pass vacuously — "nobody else can read it" is trivially true of an address that is
  // not mounted, and that is how a stale `installDist` once produced a 10/16 that looked like a
  // partial pass rather than a backend without the feature in it.
  const mounted = await req('GET', '/v1/automations', { token: (await signIn('probe', `auto-probe-${Date.now()}@example.com`, 9)).token });
  if (mounted.status === 404) {
    die('POST/GET /v1/automations is not mounted on this backend: run `./gradlew :backend:installDist` and restart it');
  }

  const stamp = Date.now();
  const owner = await signIn('owner', `auto-owner-${stamp}@example.com`, 1);
  const member = await signIn('member', `auto-member-${stamp}@example.com`, 2);
  check('two accounts signed in through the in-memory sink', !!owner.token && !!member.token);

  const circleId = await circleWith(owner, member);
  check('a circle exists with both accounts in it', !!circleId);

  // ---- a rule that is allowed to run -----------------------------------------------------------

  // The rule belongs to the MEMBER, not the circle's owner: an owner cannot leave their own circle
  // without transferring it first, and the whole point of this gate is to watch somebody leave.
  const ruleId = randomUUID();
  const created = await req('POST', '/v1/automations', {
    token: member.token, idem: randomUUID(),
    body: {
      automationId: ruleId, circleId,
      trigger: { type: 'gatheringCancelled' },
      conditions: [],
      action: { type: 'announce', text: "Dinner is off " + SENTINEL },
      cooldownSeconds: 0
    }
  });
  check('a circle rule can be created by an ordinary member', created.status === 201, `HTTP ${created.status} ${created.text.slice(0, 160)}`);

  const listed = await req('GET', `/v1/circles/${circleId}/automations`, { token: member.token });
  check('the rule is listed for its circle', listed.status === 200 && listed.text.includes(ruleId), `HTTP ${listed.status}`);

  // A real event: the host cancels a real gathering. Nothing here calls the engine directly.
  const first = await gathering(owner, circleId);
  const cancelled = await req('DELETE', `/v1/gatherings/${first}`, { token: owner.token, idem: randomUUID() });
  check('a gathering can be cancelled by its host', cancelled.status === 200, `HTTP ${cancelled.status} ${cancelled.text.slice(0, 160)}`);

  const ranHistory = await executionsOf(member, ruleId);
  check('the rule has an execution record at all', ranHistory.status === 200 && ranHistory.outcomes.length > 0, ranHistory.outcomes.join(','));
  // This is the assertion that would have failed before Checkpoint H wired a fact source: the rule
  // existed, the trigger matched, and nothing ever told the engine the gathering was cancelled.
  check('the rule actually RAN while it was authorized', ranHistory.outcomes.includes('Executed'), ranHistory.outcomes.join(','));

  // ---- the same rule, after its authorization is gone ------------------------------------------

  const left = await req('POST', `/v1/circles/${circleId}/leave`, { token: member.token, idem: randomUUID() });
  check('the member can leave the circle', left.status === 200, `HTTP ${left.status} ${left.text.slice(0, 160)}`);

  const before = (await executionsOf(member, ruleId)).outcomes.filter((o) => o === 'Executed').length;
  const second = await gathering(owner, circleId);
  const cancelledAgain = await req('DELETE', `/v1/gatherings/${second}`, { token: owner.token, idem: randomUUID() });
  check('the trigger still happens after the member has left', cancelledAgain.status === 200, `HTTP ${cancelledAgain.status}`);

  const afterHistory = await executionsOf(member, ruleId);
  const after = afterHistory.outcomes.filter((o) => o === 'Executed').length;
  // The property the whole subsystem exists for: the rule is still there, its trigger still fires,
  // and it must not act, because the permission it needed has gone.
  check('the rule did NOT act again once its authorization was gone', after === before, `executed ${before} -> ${after}`);
  // And the stop is visible rather than silent. This check used to look for a refusal *row*, which
  // is what the server produced while the leave route did not switch the rule off: each later fact
  // was recorded against a rule the person's own list still showed as enabled. Now leaving disables
  // it (ADR 0046 §53, disabled rather than deleted), a disabled rule is not a candidate, and nothing
  // further is recorded — so the thing to assert is what a person can actually see.
  const mine = await req('GET', '/v1/automations', { token: member.token });
  check('the rule is still listed after leaving, rather than vanishing', mine.status === 200 && mine.text.includes(ruleId), `HTTP ${mine.status}`);
  check('the rule is visibly switched OFF, not left looking healthy', mine.status === 200 && !mine.text.includes('"enabled":true'), mine.text.slice(0, 200));
  check('the history gained nothing after the rule was switched off', afterHistory.outcomes.length === ranHistory.outcomes.length, afterHistory.outcomes.join(','));

  // ---- a rule cannot be made in a circle you are not in ---------------------------------------

  const intruder = await req('POST', '/v1/automations', {
    token: member.token, idem: randomUUID(),
    body: {
      automationId: randomUUID(), circleId,
      trigger: { type: 'gatheringCancelled' }, conditions: [],
      action: { type: 'announce', text: "Still here " + SENTINEL }, cooldownSeconds: 0
    }
  });
  check('a rule cannot be created in a circle the author has left', intruder.status === 403 || intruder.status === 404, `HTTP ${intruder.status}`);

  // ---- a personal rule needs no circle, and is nobody else's ----------------------------------

  const personalId = randomUUID();
  const personal = await req('POST', '/v1/automations', {
    token: owner.token, idem: randomUUID(),
    body: {
      automationId: personalId, circleId: null,
      trigger: { type: 'gatheringCancelled' }, conditions: [],
      action: { type: 'remindMe' }, cooldownSeconds: 0
    }
  });
  check('a personal rule is accepted with no circle at all', personal.status === 201, `HTTP ${personal.status} ${personal.text.slice(0, 160)}`);

  const peeking = await req('GET', `/v1/automations/${personalId}/executions`, { token: member.token });
  check("somebody else cannot read a personal rule's history", peeking.status === 403 || peeking.status === 404, `HTTP ${peeking.status}`);


  // ---- a real passkey challenge, so the privacy audit has something to look for ----------------

  // Registration options store a challenge server-side. No credential is created and nothing on a
  // phone is involved: the point is to put a genuine challenge in `webauthn_challenges` so the audit
  // can assert it appears there and nowhere else. The RP host does not exist yet, so a ceremony
  // cannot be completed — a challenge can still be issued and burned.
  const options = await req('POST', '/v1/auth/passkeys/register/options', { token: owner.token, idem: randomUUID(), body: {} });
  check('passkey registration options can be requested', options.status === 200 || options.status === 201, `HTTP ${options.status} ${options.text.slice(0, 160)}`);
  const challengeB64 = options.json?.optionsJson
    ? (JSON.parse(options.json.optionsJson).challenge || '')
    : (options.text.match(/"challenge":"([^"]+)"/) || [])[1] || '';
  check('the options carry a challenge', challengeB64.length > 16, `${challengeB64.length} chars`);
  // Written where the audit will read it. The value never leaves this file otherwise.
  if (challengeB64) {
    const fs = await import('fs');
    fs.writeFileSync(process.env.CIRAVA_CHALLENGE_OUT || 'cirava-challenge.txt', challengeB64);
  }

  // ---- the history says nothing it should not --------------------------------------------------

  const historyRes = await req('GET', `/v1/automations/${ruleId}/executions`, { token: member.token });
  check('the history stays readable by the rule owner after they left', historyRes.status === 200, `HTTP ${historyRes.status}`);
  const historyText = historyRes.status === 200 ? historyRes.text : '';
  check('an execution record carries no message or announcement text', !historyText.includes(SENTINEL), historyText.slice(0, 160));
  // ISO instants carry fractional seconds, so timestamps come out before the test: the "12.123456"
  // inside "2026-10-03T10:59:12.123456Z" is not a coordinate, and a scan that insists it is will be
  // switched off by whoever next watches it fail for no reason.
  const withoutTimes = historyText.replace(/\d{4}-\d{2}-\d{2}T[0-9:.]+Z?/g, '<time>');
  check('an execution record carries no coordinate', !/-?\d{1,3}\.\d{4,}/.test(withoutTimes), withoutTimes.slice(0, 160));

  console.log('');
  console.log(`${results.length - failures}/${results.length} checks passed`);
  if (failures > 0) {
    console.log('');
    console.log('Failed:');
    results.filter((r) => !r.ok).forEach((r) => console.log(`  - ${r.name}${r.detail ? '  -- ' + r.detail : ''}`));
  }
  process.exit(failures === 0 ? 0 : 1);
}

main().catch((e) => die(e && e.stack ? e.stack : String(e)));
