// Part of dr-restore-drill.sh: proves the restored database serves real data through the API.
// Signs in as the local test account the device gates use (through the restored backend's own
// in-memory mail sink) and reads its circles. Refuses to run without the local mail sink.
const BASE = process.env.CIRAVA_BASE ?? 'http://127.0.0.1:8081';
const EMAIL = process.env.DRILL_EMAIL ?? 'device-offline-sender@example.com';

async function req(method, path, { token, body } = {}) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  const r = await fetch(BASE + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  const text = await r.text();
  let json; try { json = JSON.parse(text); } catch { json = undefined; }
  return { status: r.status, json };
}

const device = { deviceId: `drill${Date.now()}`, name: 'DR drill', platform: 'android', appVersion: 'drill' };
const start = await req('POST', '/v1/auth/email/start', { body: { email: EMAIL, device } });
const mail = await req('GET', `/v1/_local/mail?to=${encodeURIComponent(EMAIL)}`);
if (mail.status !== 200) { console.error('no local mail sink: refusing to continue'); process.exit(1); }
const code = JSON.stringify(mail.json).match(/\b\d{6}\b/g)?.pop();
const verify = await req('POST', '/v1/auth/email/verify', { body: { challengeId: start.json.challengeId, code, device } });
const token = verify.json?.session?.accessToken;
const account = verify.json?.session?.accountId;
const circles = await req('GET', '/v1/circles', { token });
const names = (circles.json?.circles ?? circles.json?.views ?? []).map(v => v.circle?.displayName ?? v.displayName);
const ok = !!token && circles.status === 200 && names.length > 0;
console.log(`${'restored account signs in and reads its circles'.padEnd(44)} ${ok ? 'yes' : 'NO'} (account ${account?.slice(0, 8)}, circles: ${names.join(', ') || 'none'})`);
process.exit(ok ? 0 : 1);
