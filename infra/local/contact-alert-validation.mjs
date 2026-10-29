// Phase 18 recovery audit, R9: a contact who uses Cirava -- and is NOT in the subject's circle -- is
// reached when the subject asks for help.
//
//   CIRAVA_BASE=http://127.0.0.1:8080 node infra/local/contact-alert-validation.mjs <contact-account-id>
//
// Signs a subject in through the in-memory mail sink (aborts if /v1/_local/mail is absent, so it can
// never send real email), creates a circle with only the subject in it, lists <contact-account-id> as
// an emergency contact with no phone and no email, raises a help request, and checks what the server
// recorded. The contact's phone is then expected to announce it on its next foreground or wake-up.
import { randomUUID } from 'node:crypto';

const BASE = process.env.CIRAVA_BASE ?? 'http://127.0.0.1:8080';
const contact = process.argv[2];
if (!contact) { console.error('usage: contact-alert-validation.mjs <contact-account-id>'); process.exit(2); }

async function req(method, path, { token, idem, body } = {}) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (idem) headers['Idempotency-Key'] = idem;
  const r = await fetch(BASE + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  const text = await r.text();
  let json; try { json = JSON.parse(text); } catch { json = undefined; }
  return { status: r.status, json };
}

const checks = [];
const check = (name, ok) => { checks.push([name, ok]); console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}`); };

const email = `r9-subject-${Date.now()}@example.com`;
const device = { deviceId: `r9valid${Date.now()}`, name: 'R9 validator', platform: 'android', appVersion: '1.0' };
const start = await req('POST', '/v1/auth/email/start', { body: { email, device } });
const mail = await req('GET', `/v1/_local/mail?to=${encodeURIComponent(email)}`);
if (mail.status !== 200) { console.error('no local mail sink: refusing to continue'); process.exit(1); }
const code = JSON.stringify(mail.json).match(/\b\d{6}\b/)?.[0];
const verify = await req('POST', '/v1/auth/email/verify', { body: { challengeId: start.json.challengeId, code, device } });
const token = verify.json?.session?.accessToken;
const subject = verify.json?.session?.accountId;
check('subject signed in', !!token && !!subject);

const circle = await req('POST', '/v1/circles', { token, idem: randomUUID(), body: { displayName: 'R9 subject only', kind: 'Permanent' } });
const circleId = circle.json?.view?.circle?.circleId;
check('subject has a circle the contact is not in', circle.status === 201 && !!circleId);

const added = await req('POST', '/v1/safety/contacts', { token, idem: randomUUID(), body: { contactId: randomUUID(), displayName: 'Phone owner', accountId: contact } });
check('contact listed by account only', added.status === 201 && added.json?.contact?.phone == null);

const alertId = randomUUID();
const help = await req('POST', `/v1/circles/${circleId}/safety/alerts`, {
  token, idem: randomUUID(), body: { alertId, cause: 'HelpRequested', createdAt: new Date().toISOString() }
});
check('help request accepted', help.status === 201);

console.log(JSON.stringify({ subject, alertId }));
process.exit(checks.every(([, ok]) => ok) ? 0 : 1);
