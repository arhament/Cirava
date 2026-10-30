// Failure drills (Phase 22) against the local stack: what the backend does when Redis or PostgreSQL
// goes away mid-traffic, and how long it takes to come back once they return — without a restart.
//
//   CIRAVA_BASE=http://127.0.0.1:8080 node infra/local/failure-drills.mjs
//
// Stops and restarts the local Docker containers (cirava-local-redis-1, cirava-local-postgres-1); never
// anything else. Signs in a throwaway test account through the in-memory mail sink and refuses to run
// without it, so it cannot touch real mail or a hosted environment.
//
// What is expected, and checked (docs/adr/0032, RequestGuards):
//   Redis down    readiness 503; reads still served (rate limits fail open for reads); writes refused
//                 with 503 + Retry-After (writes fail closed — an attacker's best moment is a degraded
//                 dependency); after Redis returns, writes succeed again without restarting the backend.
//   Postgres down readiness 503; requests refused as 503 with Retry-After, never a success and never a hang past
//                 the request timeout; after PostgreSQL returns, the same requests succeed again.
import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';

const BASE = process.env.CIRAVA_BASE ?? 'http://127.0.0.1:8080';
const REDIS = 'cirava-local-redis-1', POSTGRES = 'cirava-local-postgres-1';
const docker = (...args) => execFileSync('docker', args, { stdio: 'pipe' }).toString().trim();
const sleep = (ms) => new Promise(r => setTimeout(r, ms));

async function req(method, path, { token, body, idem, timeoutMs = 15000 } = {}) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (idem) headers['Idempotency-Key'] = idem;
  const started = Date.now();
  try {
    const r = await fetch(BASE + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(timeoutMs) });
    const text = await r.text();
    let json; try { json = JSON.parse(text); } catch { json = undefined; }
    return { status: r.status, json, ms: Date.now() - started, retryAfter: r.headers.get('retry-after') };
  } catch (e) {
    return { status: 0, error: e.name, ms: Date.now() - started };
  }
}

const results = [];
const check = (name, ok, detail = '') => { results.push(ok); console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? `  (${detail})` : ''}`); };

async function untilOk(fn, limitMs = 60000) {
  const started = Date.now();
  while (Date.now() - started < limitMs) { if (await fn()) return Date.now() - started; await sleep(500); }
  return -1;
}

// ---- a test account --------------------------------------------------------------------------------
const email = `drill-${Date.now()}@example.com`;
const device = { deviceId: `drill${Date.now()}`, name: 'Failure drill', platform: 'android', appVersion: 'drill' };
const start = await req('POST', '/v1/auth/email/start', { body: { email, device } });
const mail = await req('GET', `/v1/_local/mail?to=${encodeURIComponent(email)}`);
if (mail.status !== 200) { console.error('no local mail sink: refusing to continue'); process.exit(1); }
const code = JSON.stringify(mail.json).match(/\b\d{6}\b/g)?.pop();
const token = (await req('POST', '/v1/auth/email/verify', { body: { challengeId: start.json.challengeId, code, device } })).json?.session?.accessToken;
check('signed in a throwaway test account', !!token);
const write = () => req('POST', '/v1/circles', { token, idem: randomUUID(), body: { displayName: `Drill ${Date.now()}`, kind: 'Permanent' } });
const read = () => req('GET', '/v1/circles', { token });
check('baseline: ready, read and write all succeed', (await req('GET', '/health/ready')).status === 200 && (await read()).status === 200 && (await write()).status === 201);

// ---- Redis -----------------------------------------------------------------------------------------
console.log('\n-- Redis stopped');
docker('stop', REDIS);
try {
  await sleep(1000);
  const ready = await req('GET', '/health/ready');
  check('readiness reports Redis unavailable (503)', ready.status === 503 && ready.json?.components?.redis === 'unavailable', `${ready.status} ${JSON.stringify(ready.json?.components)}`);
  const r = await read();
  check('reads are still served (rate limits fail open for reads)', r.status === 200, `${r.status} in ${r.ms} ms`);
  const w = await write();
  check('writes are refused, not half-done: 503 with Retry-After', w.status === 503 && !!w.retryAfter, `${w.status} retry-after=${w.retryAfter} in ${w.ms} ms`);
} finally {
  docker('start', REDIS);
}
const redisBack = await untilOk(async () => (await write()).status === 201);
check('after Redis returns, writes succeed again without a restart', redisBack >= 0, `${redisBack} ms`);

// ---- PostgreSQL ------------------------------------------------------------------------------------
console.log('\n-- PostgreSQL stopped');
docker('stop', POSTGRES);
try {
  await sleep(1000);
  const ready = await req('GET', '/health/ready');
  check('readiness reports the database unavailable (503)', ready.status === 503 && ready.json?.components?.database === 'unavailable', `${ready.status} in ${ready.ms} ms`);
  const r = await read();
  check("a read is refused as unavailable (503 with Retry-After), not a success, and does not hang", r.status === 503 && !!r.retryAfter && r.ms < 15000, `${r.status || r.error} in ${r.ms} ms`);
  const w = await write();
  check("a write is refused as unavailable (503 with Retry-After), not a success, and does not hang", w.status === 503 && !!w.retryAfter && w.ms < 15000, `${w.status || w.error} in ${w.ms} ms`);
} finally {
  docker('start', POSTGRES);
}
const pgBack = await untilOk(async () => (await read()).status === 200 && (await write()).status === 201, 90000);
check('after PostgreSQL returns, reads and writes succeed again without a restart', pgBack >= 0, `${pgBack} ms`);
check('readiness is back to 200', (await req('GET', '/health/ready')).status === 200);

console.log(`\n${results.filter(Boolean).length}/${results.length} passed`);
process.exit(results.every(Boolean) ? 0 : 1);
