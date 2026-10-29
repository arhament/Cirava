// Phase 18, 18-E (docs/adr/0048): a rule can start its author's own check-in, and nothing more.
//
//   CIRAVA_BASE=http://127.0.0.1:8080 node infra/local/checkin-automation-validation.mjs
//
// Signs a test account in through the in-memory mail sink (aborts if /v1/_local/mail is absent, so it
// cannot send real email), makes a circle, saves "when I start driving, check on me for an hour",
// publishes a DrivingStarted fact as that account's device, and reads the circle's safety state:
// exactly one running check-in and no alert. Publishes a second fact and checks nothing stacks.
import { randomUUID } from 'node:crypto';

const BASE = process.env.CIRAVA_BASE ?? 'http://127.0.0.1:8080';

async function req(method, path, { token, idem, body } = {}) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (idem) headers['Idempotency-Key'] = idem;
  const r = await fetch(BASE + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  const text = await r.text();
  let json; try { json = JSON.parse(text); } catch { json = undefined; }
  return { status: r.status, json, text };
}

const checks = [];
const check = (name, ok, detail = '') => { checks.push(ok); console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${ok ? '' : `  ${detail}`}`); };

const email = `e18-${Date.now()}@example.com`;
const device = { deviceId: `e18valid${Date.now()}`, name: '18-E validator', platform: 'android', appVersion: '1.0' };
const start = await req('POST', '/v1/auth/email/start', { body: { email, device } });
const mail = await req('GET', `/v1/_local/mail?to=${encodeURIComponent(email)}`);
if (mail.status !== 200) { console.error('no local mail sink: refusing to continue'); process.exit(1); }
const code = JSON.stringify(mail.json).match(/\b\d{6}\b/)?.[0];
const verify = await req('POST', '/v1/auth/email/verify', { body: { challengeId: start.json.challengeId, code, device } });
const token = verify.json?.session?.accessToken;
check('signed in', !!token);

const circle = await req('POST', '/v1/circles', { token, idem: randomUUID(), body: { displayName: '18-E check', kind: 'Permanent' } });
const circleId = circle.json?.view?.circle?.circleId;
check('circle created', circle.status === 201 && !!circleId);

const rule = await req('POST', '/v1/automations', {
  token, idem: randomUUID(),
  body: { automationId: randomUUID(), circleId, trigger: { type: 'startsDriving' }, conditions: [], action: { type: 'startCheckIn', minutes: 60 }, cooldownSeconds: 0 }
});
check('check-in rule saved', rule.status === 201, `${rule.status} ${rule.text.slice(0, 200)}`);

const fact = () => req('POST', '/v1/facts', { token, body: { factId: randomUUID(), kind: 'DrivingStarted', at: new Date().toISOString() } });
const f1 = await fact();
check('fact accepted', f1.status >= 200 && f1.status < 300, `${f1.status} ${f1.text.slice(0, 200)}`);

const safety = async () => (await req('GET', `/v1/circles/${circleId}/safety`, { token })).json;
let s = await safety();
check('exactly one check-in is running', s?.sessions?.filter(x => x.state === 'Active').length === 1, JSON.stringify(s?.sessions?.map(x => x.state)));
check('and nobody was alarmed', (s?.alerts ?? []).length === 0);

await fact();
s = await safety();
check('a second trigger stacks nothing', s?.sessions?.length === 1, `sessions=${s?.sessions?.length}`);

process.exit(checks.every(Boolean) ? 0 : 1);
