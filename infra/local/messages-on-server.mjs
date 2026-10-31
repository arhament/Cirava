// What the server holds for <email>'s conversations (2026-10-31): signs in through the local mail
// sink (refuses without it) and prints every message body matching <pattern>, per conversation, so a
// device test can check the server rather than trust a screen.
//
//   node infra/local/messages-on-server.mjs device-offline-sender@example.com ZZSYNC
const BASE = process.env.CIRAVA_BASE ?? 'http://127.0.0.1:8080';
const [email, pattern = ''] = process.argv.slice(2);
if (!email) { console.error('usage: messages-on-server.mjs <email> [pattern]'); process.exit(2); }

async function req(method, path, { token, body } = {}) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  const r = await fetch(BASE + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  const text = await r.text();
  let json; try { json = JSON.parse(text); } catch { json = undefined; }
  return { status: r.status, json };
}

const device = { deviceId: `serverread${Date.now()}`, name: 'Server read', platform: 'android', appVersion: '1.0' };
const start = await req('POST', '/v1/auth/email/start', { body: { email, device } });
const mail = await req('GET', `/v1/_local/mail?to=${encodeURIComponent(email)}`);
if (mail.status !== 200) { console.error('no local mail sink: refusing to continue'); process.exit(1); }
const newest = [...(mail.json ?? [])].sort((a, b) => (a.sentAt < b.sentAt ? 1 : -1))[0];
const code = newest?.text.match(/code is (\d{6})/)?.[1];
const verify = await req('POST', '/v1/auth/email/verify', { body: { challengeId: start.json?.challengeId, code, device } });
const token = verify.json?.session?.accessToken;
if (!token) { console.error('sign-in failed'); process.exit(1); }

const list = await req('GET', '/v1/conversations', { token });
for (const c of list.json?.conversations ?? []) {
  const page = await req('GET', `/v1/conversations/${c.conversationId}/sync?after=0&limit=200`, { token });
  const bodies = (page.json?.messages ?? []).map(m => m.body).filter(b => b.includes(pattern));
  console.log(`${c.kind} ${c.conversationId.slice(0, 8)} lastSequence=${c.lastSequence}: ${bodies.length ? bodies.join(' | ') : '(none matching)'}`);
}
