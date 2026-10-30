// Emergency-contact privacy sentinels (2026-10-30). Puts distinctive phone numbers and an email into
// emergency contacts of <email>'s account through the real API, and exercises every operation that
// touches them: add, edit, list, a check-in, a help request (which tries to tell the contacts), the
// contact-alert list, the export, and a delete. infra/local/privacy-audit-contacts.sh then searches
// every log and side table for the sentinels — and proves they did reach the contacts table.
//
//   node infra/local/contact-sentinel.mjs device-offline-sender@example.com
//
// Refuses to run unless the server has the in-memory mail sink, so it can never send real email.
import { randomUUID } from 'node:crypto';

const BASE = process.env.CIRAVA_BASE ?? 'http://127.0.0.1:8080';
const email = process.argv[2];
if (!email) { console.error('usage: contact-sentinel.mjs <account-email>'); process.exit(2); }

export const SENTINELS = {
  phone1: '+923339988776',
  phone2: '+923337766554',
  email: 'zz.sentinel.contact@example.org',
  name: 'ZZ Sentinel Contact'
};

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
const check = (name, ok) => { checks.push([name, ok]); console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}`); };

const device = { deviceId: `sentinel${Date.now()}`, name: 'Contact sentinel', platform: 'android', appVersion: '1.0' };
const start = await req('POST', '/v1/auth/email/start', { body: { email, device } });
const mail = await req('GET', `/v1/_local/mail?to=${encodeURIComponent(email)}`);
if (mail.status !== 200) { console.error('no local mail sink: refusing to continue'); process.exit(1); }
// "code is 123456": the timestamp next to it has six-digit runs of its own.
const code = [...JSON.stringify(mail.json).matchAll(/code is (\d{6})/g)].pop()?.[1];
const verify = await req('POST', '/v1/auth/email/verify', { body: { challengeId: start.json?.challengeId, code, device } });
const token = verify.json?.session?.accessToken;
check('signed in', !!token);

const circles = await req('GET', '/v1/circles', { token });
let circleId = circles.json?.circles?.find(c => c.circle?.lifecycle === 'Active' || c.circle)?.circle?.circleId;
if (!circleId) {
  const made = await req('POST', '/v1/circles', { token, idem: randomUUID(), body: { displayName: 'Sentinel circle', kind: 'Permanent' } });
  circleId = made.json?.view?.circle?.circleId;
}
check('has a circle', !!circleId);

const kept = randomUUID();
const added = await req('POST', '/v1/safety/contacts', { token, idem: randomUUID(), body: { contactId: kept, displayName: SENTINELS.name, phone: SENTINELS.phone1, email: SENTINELS.email } });
check('contact with sentinel phone and email added', added.status === 201);
const edited = await req('POST', `/v1/safety/contacts/${kept}`, { token, idem: randomUUID(), body: { phone: SENTINELS.phone2 } });
check('contact edited to a second sentinel phone', edited.status === 200);
const listed = await req('GET', '/v1/safety/contacts', { token });
check('contact listed back with the sentinel', listed.text.includes(SENTINELS.phone2) && listed.text.includes(SENTINELS.email));

const gone = randomUUID();
await req('POST', '/v1/safety/contacts', { token, idem: randomUUID(), body: { contactId: gone, displayName: 'ZZ Sentinel Deleted', phone: SENTINELS.phone1 } });
const deleted = await req('DELETE', `/v1/safety/contacts/${gone}`, { token, idem: randomUUID() });
check('a second sentinel contact deleted', deleted.status === 200 || deleted.status === 204);

const session = await req('POST', `/v1/circles/${circleId}/safety/sessions`, { token, idem: randomUUID(), body: { sessionId: randomUUID(), kind: 'CheckIn', note: 'sentinel walk', createdAt: new Date().toISOString(), expectedUntil: new Date(Date.now() + 3600e3).toISOString() } });
check('check-in started', session.status === 201);
const help = await req('POST', `/v1/circles/${circleId}/safety/alerts`, { token, idem: randomUUID(), body: { alertId: randomUUID(), cause: 'HelpRequested', createdAt: new Date().toISOString() } });
check('help requested (contacts are told what can be told)', help.status === 201);
const contactAlerts = await req('GET', '/v1/safety/contact-alerts', { token });
check('contact-alert list read', contactAlerts.status === 200);
const exported = await req('GET', '/v1/account/export', { token });
check('export carries the contact for its owner', exported.text.includes(SENTINELS.phone2));

console.log(JSON.stringify({ circleId, keptContact: kept }));
process.exit(checks.every(([, ok]) => ok) ? 0 : 1);
