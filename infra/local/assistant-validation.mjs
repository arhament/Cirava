// Phase 19 (docs/adr/0049): the assistant on a live backend.
//
//   CIRAVA_BASE=http://127.0.0.1:8080 node infra/local/assistant-validation.mjs
//
// Signs a test account in through the in-memory mail sink (aborts if /v1/_local/mail is absent, so it
// cannot send real email) and checks what this deployment honestly says about its assistant:
//   - with no provider configured (the default): status says unavailable and asking is a 503 with
//     reason AssistantNotConfigured — no fabricated answer;
//   - with a provider configured: status says available, and a stranger asking about a circle they are
//     not in is a 404. Nothing here asks a real question, so this script never spends provider money.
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

async function signIn(tag) {
  const email = `ai-${tag}-${Date.now()}@example.com`;
  const device = { deviceId: `aivalid${tag}${Date.now()}`, name: 'assistant validator', platform: 'android', appVersion: '1.0' };
  const start = await req('POST', '/v1/auth/email/start', { body: { email, device } });
  const mail = await req('GET', `/v1/_local/mail?to=${encodeURIComponent(email)}`);
  if (mail.status !== 200) { console.error('no local mail sink: refusing to continue'); process.exit(1); }
  const code = JSON.stringify(mail.json).match(/\b\d{6}\b/)?.[0];
  const verify = await req('POST', '/v1/auth/email/verify', { body: { challengeId: start.json.challengeId, code, device } });
  return verify.json?.session?.accessToken;
}

const owner = await signIn('owner');
const stranger = await signIn('stranger');
check('signed in twice', !!owner && !!stranger);

const circle = await req('POST', '/v1/circles', { token: owner, idem: randomUUID(), body: { displayName: 'Assistant check', kind: 'Permanent' } });
const circleId = circle.json?.view?.circle?.circleId;
check('circle created', circle.status === 201 && !!circleId);

const status = await req('GET', '/v1/assistant/status', { token: owner });
check('status answers', status.status === 200, `${status.status} ${status.text.slice(0, 200)}`);
const question = { circleId, messages: [{ role: 'person', text: 'Where is everyone?' }], timeZone: 'Asia/Karachi' };

if (status.json?.available === false) {
  console.log('      this deployment has no assistant provider configured');
  const ask = await req('POST', '/v1/assistant/ask', { token: owner, body: question });
  check('asking is refused as not set up, not answered', ask.status === 503 && ask.json?.error?.reason === 'AssistantNotConfigured', `${ask.status} ${ask.text.slice(0, 200)}`);
  check('and no answer text was invented', ask.json?.text === undefined);
} else {
  console.log(`      this deployment has an assistant: ${status.json?.model}`);
  const ask = await req('POST', '/v1/assistant/ask', { token: stranger, body: question });
  check("a stranger's question about the circle is a 404", ask.status === 404, `${ask.status} ${ask.text.slice(0, 200)}`);
}

const unauth = await req('POST', '/v1/assistant/ask', { body: question });
check('asking without a session is refused', unauth.status === 401, `${unauth.status}`);

process.exit(checks.every(Boolean) ? 0 : 1);
