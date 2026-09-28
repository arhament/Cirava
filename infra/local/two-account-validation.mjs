// Messaging and safety, exercised end to end between two accounts against a running backend.
//   CIRAVA_BASE=http://127.0.0.1:8080 node infra/local/two-account-validation.mjs
//
// Three real accounts (a sender, a recipient and a stranger) through the real server, real
// Postgres and real Redis, over HTTP and the realtime socket. It is NOT two Android devices:
// it proves the server and the wire, not two phones, and a gate that records it must say so.
//
// Sign-in reads the code from the in-memory mail sink and ABORTS if /v1/_local/mail is absent,
// so this can never send real email. Every message body and safety note carries the sentinel
// ZZSENTINEL, which privacy-audit-messaging.sh then looks for in every place it must not be.
import { randomUUID } from 'crypto';

const BASE = process.env.CIRAVA_BASE || 'http://127.0.0.1:8080';
const SENTINEL = 'ZZSENTINEL'; // never appears in the product; the privacy scan greps for it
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

const device = (n) => ({ deviceId: `p16valid${n}`, name: `Validator ${n}`, platform: 'android', appVersion: '1.0' });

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

// A socket that collects every frame it is sent. Messaging frames arrive without any subscription.
function socket(token) {
  const ws = new WebSocket(BASE.replace('http', 'ws') + '/v1/realtime');
  const frames = [];
  const state = { ready: false, frames, close: () => ws.close(), ws };
  ws.addEventListener('open', () => ws.send(JSON.stringify({ type: 'auth', accessToken: token })));
  ws.addEventListener('message', (e) => {
    const f = JSON.parse(e.data);
    frames.push(f);
    if (f.type === 'ready') state.ready = true;
  });
  ws.addEventListener('error', () => {});
  return state;
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function waitFor(pred, ms = 8000) {
  const until = Date.now() + ms;
  while (Date.now() < until) { if (pred()) return true; await sleep(100); }
  return false;
}

const main = async () => {
  const stamp = Date.now();
  const A = await signIn('A', `p16a.${stamp}@example.com`, `A${stamp}`);
  const B = await signIn('B', `p16b.${stamp}@example.com`, `B${stamp}`);
  check('two distinct accounts exist', A.accountId !== B.accountId, `${A.accountId.slice(0, 8)} / ${B.accountId.slice(0, 8)}`);

  // ---- a circle both are in --------------------------------------------------------------------
  const circle = await req('POST', '/v1/circles', { token: A.token, idem: randomUUID(), body: { displayName: 'P16 Validation', kind: 'Permanent' } });
  if (circle.status !== 201) die(`create circle ${circle.status}: ${circle.text.slice(0, 300)}`);
  const deepFind = (node, key) => {
    if (node === null || typeof node !== 'object') return undefined;
    if (!Array.isArray(node) && typeof node[key] === 'string') return node[key];
    for (const v of Object.values(node)) { const hit = deepFind(v, key); if (hit) return hit; }
    return undefined;
  };
  const circleId = deepFind(circle.json, 'circleId');
  if (!circleId) die('could not read the new circle id from: ' + circle.text.slice(0, 300));
  const invite = await req('POST', `/v1/circles/${circleId}/invitations`, { token: A.token, idem: randomUUID(), body: { recipientAccountId: B.accountId } });
  if (![200, 201].includes(invite.status)) die(`invite ${invite.status}: ${invite.text.slice(0, 300)}`);
  const accept = await req('POST', '/v1/invitations/accept', { token: B.token, idem: randomUUID(), body: { token: invite.json.token } });
  if (![200, 201].includes(accept.status)) die(`accept ${accept.status}: ${accept.text.slice(0, 300)}`);
  check('B is a member of A circle', true, circleId.slice(0, 8));

  // ---- the circle conversation -----------------------------------------------------------------
  const convA = await req('POST', `/v1/circles/${circleId}/conversation`, { token: A.token });
  if (![200, 201].includes(convA.status)) die(`open conversation ${convA.status}: ${convA.text.slice(0, 300)}`);
  const convId = convA.json.conversation.conversationId;
  const convB = await req('POST', `/v1/circles/${circleId}/conversation`, { token: B.token });
  check('both ends get the same conversation for one circle', convB.json?.conversation?.conversationId === convId);

  const sockA = socket(A.token), sockB = socket(B.token);
  if (!await waitFor(() => sockA.ready && sockB.ready)) die('a realtime socket never became ready');

  const send = (who, body) => req('POST', `/v1/conversations/${convId}/messages`, {
    token: who.token, body: { clientMessageId: randomUUID(), operationId: randomUUID(), body, clientCreatedAt: new Date().toISOString() }
  });
  const sync = (who, after) => req('GET', `/v1/conversations/${convId}/sync?after=${after}`, { token: who.token });

  // ---- 1. A sends -> B receives ----------------------------------------------------------------
  const body1 = `${SENTINEL}-A1 the first thing A said`;
  const m1 = await send(A, body1);
  check('A send is created (201, not a duplicate)', m1.status === 201 && m1.json.duplicate === false, `HTTP ${m1.status} ${m1.text.slice(0, 200)}`);
  const id1 = m1.json?.message?.messageId;
  const nudged = await waitFor(() => sockB.frames.some((f) => f.type === 'messaging' && f.conversationId === convId && f.kind === 'message'));
  check('B is nudged over realtime without asking', nudged);
  const frame = sockB.frames.find((f) => f.type === 'messaging' && f.kind === 'message');
  check('the realtime frame carries no message body', !JSON.stringify(frame || {}).includes(SENTINEL), JSON.stringify(frame || {}));
  const bSync1 = await sync(B, 0);
  check('B reads A message through the authorized endpoint', bSync1.json?.messages?.some((m) => m.body === body1), `HTTP ${bSync1.status}`);
  check('A is not nudged about its own send', !sockA.frames.some((f) => f.type === 'messaging' && f.kind === 'message' && f.id === id1));
  const cursorB = bSync1.json?.nextCursor;

  // ---- 2. B replies -> A receives --------------------------------------------------------------
  const body2 = `${SENTINEL}-B1 and B answered`;
  const m2 = await send(B, body2);
  check('B reply is created', m2.status === 201, `HTTP ${m2.status}`);
  check('A is nudged about B reply', await waitFor(() => sockA.frames.some((f) => f.type === 'messaging' && f.kind === 'message')));
  const aSync = await sync(A, 0);
  check('A reads B reply, and both messages are in one order',
    (aSync.json?.messages || []).map((m) => m.body).join('|') === [body1, body2].join('|'),
    (aSync.json?.messages || []).map((m) => m.sequence + ':' + m.body.slice(11, 14)).join(' '));

  // ---- 3. offline B -> A sends -> B reconnects -> sync catches up -------------------------------
  sockB.close();
  await sleep(600);
  const body3 = `${SENTINEL}-A2 said while B was away`;
  const body4 = `${SENTINEL}-A3 and this one too`;
  await send(A, body3);
  await send(A, body4);
  const sockB2 = socket(B.token);
  await waitFor(() => sockB2.ready);
  const caught = await sync(B, cursorB ? Number(cursorB) : 0);
  const gotBodies = (caught.json?.messages || []).map((m) => m.body);
  check('B catches up by its cursor: nothing lost', gotBodies.includes(body3) && gotBodies.includes(body4), gotBodies.length + ' rows from cursor ' + cursorB);
  check('B catches up by its cursor: nothing twice', !gotBodies.includes(body1) && new Set(gotBodies).size === gotBodies.length);

  // ---- 4. edit ---------------------------------------------------------------------------------
  const editedBody = `${SENTINEL}-A1 what A meant to say`;
  const edit = await req('POST', `/v1/conversations/${convId}/messages/${id1}`, {
    token: A.token, body: { operationId: randomUUID(), body: editedBody, ifRevision: 0 }
  });
  check('the sender edits their own message', edit.status === 200 && edit.json?.message?.revision === 1, `HTTP ${edit.status} rev=${edit.json?.message?.revision}`);
  const stale = await req('POST', `/v1/conversations/${convId}/messages/${id1}`, {
    token: A.token, body: { operationId: randomUUID(), body: 'stale', ifRevision: 0 }
  });
  check('a stale edit is refused rather than merged', stale.status === 409, `HTTP ${stale.status}`);
  const notMine = await req('POST', `/v1/conversations/${convId}/messages/${id1}`, {
    token: B.token, body: { operationId: randomUUID(), body: 'not mine', ifRevision: 1 }
  });
  check('B cannot edit A message', notMine.status === 403, `HTTP ${notMine.status}`);
  const bAfterEdit = await sync(B, 0);
  check('B sees the edit, with its new revision', bAfterEdit.json?.edits?.some((e) => e.body === editedBody && e.revision === 1));

  // ---- 5. reaction ----------------------------------------------------------------------------
  const react = await req('POST', `/v1/conversations/${convId}/messages/${id1}/reactions`, {
    token: B.token, body: { operationId: randomUUID(), emoji: '❤️' }
  });
  check('B reacts to A message', react.status === 204, `HTTP ${react.status} ${react.text.slice(0, 160)}`);
  const aAfterReact = await sync(A, 0);
  check('A sees B reaction', aAfterReact.json?.reactions?.some((r) => r.accountId === B.accountId && r.emoji));
  const bogus = await req('POST', `/v1/conversations/${convId}/messages/${id1}/reactions`, {
    token: B.token, body: { operationId: randomUUID(), emoji: 'not-an-emoji' }
  });
  check('a reaction outside the vocabulary is refused', [400, 422].includes(bogus.status), `HTTP ${bogus.status}`);

  // ---- 6. unread / read -----------------------------------------------------------------------
  const lastId = m2.json?.message?.messageId;
  const readPrivate = await req('POST', `/v1/conversations/${convId}/read`, { token: B.token, body: { operationId: randomUUID(), upToMessageId: lastId, share: false } });
  check('B marks read privately', readPrivate.status === 204, `HTTP ${readPrivate.status}`);
  const aSeesPrivate = await req('GET', `/v1/conversations/${convId}`, { token: A.token });
  const bMemberPrivate = aSeesPrivate.json?.conversation?.members?.find((m) => m.accountId === B.accountId);
  check('an unshared read position is invisible to A', !bMemberPrivate?.lastReadMessageId, String(bMemberPrivate?.lastReadMessageId));
  const readShared = await req('POST', `/v1/conversations/${convId}/read`, { token: B.token, body: { operationId: randomUUID(), upToMessageId: lastId, share: true } });
  check('B shares a read position when it opts in', readShared.status === 204);
  const aSeesShared = await req('GET', `/v1/conversations/${convId}`, { token: A.token });
  const bMemberShared = aSeesShared.json?.conversation?.members?.find((m) => m.accountId === B.accountId);
  check('A now sees B read position, as a client message id', bMemberShared?.lastReadMessageId === lastId, String(bMemberShared?.lastReadMessageId));
  const replay = await req('POST', `/v1/conversations/${convId}/read`, { token: B.token, body: { operationId: randomUUID(), upToMessageId: id1, share: true } });
  check('a replayed, older read position is accepted and ignored', replay.status === 204, `HTTP ${replay.status}`);
  const afterReplay = await req('GET', `/v1/conversations/${convId}`, { token: A.token });
  check('the read position never goes backwards', afterReplay.json?.conversation?.members?.find((m) => m.accountId === B.accountId)?.lastReadMessageId === lastId);

  // ---- 7. delivery: only a device produces Delivered -------------------------------------------
  const beforeAck = await req('GET', `/v1/conversations/${convId}/messages`, { token: A.token });
  const a1Before = beforeAck.json?.messages?.find((m) => m.messageId === id1);
  check('nothing is Delivered before a device says so', a1Before?.acknowledged === false, String(a1Before?.acknowledged));
  const ack = await req('POST', `/v1/conversations/${convId}/acknowledge`, { token: B.token, body: { messageIds: [id1] } });
  check('B acknowledges receipt', ack.status === 204, `HTTP ${ack.status}`);
  const afterAck = await req('GET', `/v1/conversations/${convId}/messages`, { token: A.token });
  check('and only then is it Delivered to the sender', afterAck.json?.messages?.find((m) => m.messageId === id1)?.acknowledged === true);

  // ---- 8. delete for everyone -----------------------------------------------------------------
  const del = await req('DELETE', `/v1/conversations/${convId}/messages/${id1}`, { token: A.token });
  check('the sender deletes for everyone', del.status === 200, `HTTP ${del.status}`);
  const bAfterDelete = await sync(B, 0);
  check('B sees the deletion', bAfterDelete.json?.deletions?.some((d) => d.messageId === id1));
  const history = await req('GET', `/v1/conversations/${convId}/messages`, { token: B.token });
  const tomb = history.json?.messages?.find((m) => m.messageId === id1);
  check('a tombstone holds its place in the order', !!tomb && !!tomb.deletedAt, 'sequence ' + tomb?.sequence);
  check('the deleted body is gone from the read', !JSON.stringify(history.json).includes('what A meant to say'));

  // ---- 9. a stranger ---------------------------------------------------------------------------
  const C = await signIn('C', `p16c.${stamp}@example.com`, `C${stamp}`);
  const strangerConv = await req('GET', `/v1/conversations/${convId}`, { token: C.token });
  check('a stranger gets 404 rather than 403 on a conversation id', strangerConv.status === 404, `HTTP ${strangerConv.status}`);
  const strangerSend = await req('POST', `/v1/conversations/${convId}/messages`, { token: C.token, body: { clientMessageId: randomUUID(), operationId: randomUUID(), body: 'intrusion', clientCreatedAt: new Date().toISOString() } });
  check('a stranger cannot send into it', strangerSend.status === 404, `HTTP ${strangerSend.status}`);

  // ---- 10. safety across the two accounts -----------------------------------------------------
  const sessionId = randomUUID();
  const note = `${SENTINEL}-SAFETY note that must not reach a log`;
  const startBody = { sessionId, kind: 'CheckIn', note, createdAt: new Date().toISOString(), expectedUntil: new Date(Date.now() + 3600000).toISOString() };
  const s1 = await req('POST', `/v1/circles/${circleId}/safety/sessions`, { token: A.token, body: startBody });
  check('A starts a check-in', s1.status === 201, `HTTP ${s1.status} ${s1.text.slice(0, 200)}`);
  const s1again = await req('POST', `/v1/circles/${circleId}/safety/sessions`, { token: A.token, body: startBody });
  check('a retried start is the same check-in, not a second', [200, 201].includes(s1again.status) && s1again.json?.session?.sessionId === sessionId, `HTTP ${s1again.status}`);
  const bSafety = await req('GET', `/v1/circles/${circleId}/safety`, { token: B.token });
  check('B, the audience, sees A check-in', bSafety.json?.sessions?.some((s) => s.sessionId === sessionId), `HTTP ${bSafety.status}`);
  const cSafety = await req('GET', `/v1/circles/${circleId}/safety`, { token: C.token });
  check('a stranger is refused the circle safety state, not handed an empty one', [403, 404].includes(cSafety.status), `HTTP ${cSafety.status}`);

  const alertId = randomUUID();
  const al = await req('POST', `/v1/circles/${circleId}/safety/alerts`, { token: A.token, body: { alertId, cause: 'HelpRequested', createdAt: new Date().toISOString() } });
  check('A asks the circle for help', al.status === 201, `HTTP ${al.status} ${al.text.slice(0, 200)}`);
  const delivered = al.json?.alert?.deliveries || {};
  check('the alert says Sent, because the server holds it -- and nothing more', Object.values(delivered).length > 0 && Object.values(delivered).every((v) => v === 'Sent'), JSON.stringify(delivered));
  const selfAck = await req('POST', `/v1/safety/alerts/${alertId}/acknowledge`, { token: A.token });
  check('the subject cannot acknowledge their own alarm', selfAck.status === 403, `HTTP ${selfAck.status}`);
  const bAck = await req('POST', `/v1/safety/alerts/${alertId}/acknowledge`, { token: B.token });
  check('the audience acknowledges', bAck.status === 200 && bAck.json?.alert?.state === 'Acknowledged', `HTTP ${bAck.status} ${bAck.json?.alert?.state}`);
  const bAckTwice = await req('POST', `/v1/safety/alerts/${alertId}/acknowledge`, { token: B.token });
  check('acknowledging twice changes nothing', bAckTwice.status === 200 && (bAckTwice.json?.alert?.acknowledgements || []).length === 1, String((bAckTwice.json?.alert?.acknowledgements || []).length) + ' acks');
  const bResolve = await req('POST', `/v1/safety/alerts/${alertId}/resolve`, { token: B.token, body: { resolution: 'ConfirmedOkay' } });
  check('the audience cannot resolve it', bResolve.status === 403, `HTTP ${bResolve.status}`);
  const aResolve = await req('POST', `/v1/safety/alerts/${alertId}/resolve`, { token: A.token, body: { resolution: 'ConfirmedOkay' } });
  check('the subject resolves it', aResolve.status === 200 && aResolve.json?.alert?.state === 'Resolved', `HTTP ${aResolve.status}`);
  const selfMissed = await req('POST', `/v1/safety/sessions/${sessionId}`, { token: A.token, body: { state: 'Missed' } });
  check('a person cannot declare themselves missed', [400, 422].includes(selfMissed.status), `HTTP ${selfMissed.status}`);
  const bEnd = await req('POST', `/v1/safety/sessions/${sessionId}`, { token: B.token, body: { state: 'Completed' } });
  check('only the subject ends their check-in', [403, 404].includes(bEnd.status), `HTTP ${bEnd.status}`);
  const aEnd = await req('POST', `/v1/safety/sessions/${sessionId}`, { token: A.token, body: { state: 'Completed' } });
  check('the subject ends it', aEnd.status === 200 && aEnd.json?.session?.state === 'Completed', `HTTP ${aEnd.status}`);
  // A coordinate is two decimals near each other. An ISO timestamp's fractional seconds are one
  // decimal and match a single-number pattern, which is why the repository's own privacy-audit.sh
  // looks for a *pair* and prints every hit for a person to read rather than trusting the count.
  const safetyWire = JSON.stringify([s1.json, al.json, bAck.json, aResolve.json, aEnd.json, bSafety.json]);
  const singles = safetyWire.match(/-?\d{1,3}\.\d{4,}/g) || [];
  const pairs = safetyWire.match(/-?\d{1,3}\.\d{4,}[^0-9]{1,6}-?\d{1,3}\.\d{4,}/g) || [];
  const withoutTimestamps = safetyWire.replace(/\d{4}-\d{2}-\d{2}T[\d:.]+Z?/g, '<ts>');
  const afterTimestamps = withoutTimestamps.match(/-?\d{1,3}\.\d{4,}/g) || [];
  check('no coordinate is anywhere on the safety wire', pairs.length === 0 && afterTimestamps.length === 0,
    `${singles.length} decimal(s), all inside timestamps; ${pairs.length} coordinate-shaped pair(s); ${afterTimestamps.length} left once timestamps are removed`);

  sockA.close(); sockB2.close();
  await sleep(400);

  console.log('\n--- for the privacy scan ---');
  console.log(JSON.stringify({ sentinel: SENTINEL, circleId, conversationId: convId, accountA: A.accountId, accountB: B.accountId, alertId, sessionId }, null, 2));
  console.log(`\n${results.length} checks, ${failures} failed`);
  process.exit(failures === 0 ? 0 : 1);
};

main().catch((e) => { console.error('THREW: ' + ((e && e.stack) || e)); process.exit(3); });
