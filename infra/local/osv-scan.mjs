// Dependency vulnerability scan against OSV (https://osv.dev), Google's open vulnerability database.
// Reads `gradlew dependencies` output for the classpaths that ship — the app's release runtime and the
// backend's runtime — resolves "a -> b" to the version actually used, and asks OSV about every
// Maven coordinate in batches. Prints each advisory with its severity and the fixed versions OSV knows.
//
//   ./gradlew :app:dependencies --configuration releaseRuntimeClasspath > app-deps.txt
//   ./gradlew :backend:dependencies --configuration runtimeClasspath > backend-deps.txt
//   node infra/local/osv-scan.mjs app-deps.txt backend-deps.txt
import { readFileSync } from 'node:fs';

const files = process.argv.slice(2);
if (!files.length) { console.error('usage: osv-scan.mjs <gradle-dependencies-output>...'); process.exit(2); }

const coords = new Map();
for (const f of files) {
  for (const line of readFileSync(f, 'utf8').split(/\r?\n/)) {
    const m = line.match(/[-\\|+ ]*([\w.\-]+):([\w.\-]+):([\w.\-]+)(?: -> ([\w.\-]+))?/);
    if (!m || line.includes('project :')) continue;
    const [, group, name, declared, resolved] = m;
    const version = resolved ?? declared;
    if (!/\d/.test(version)) continue;
    coords.set(`${group}:${name}@${version}`, { group, name, version, from: f });
  }
}
const list = [...coords.values()];
console.log(`${list.length} distinct coordinates from ${files.length} classpath(s)`);

const hits = [];
for (let i = 0; i < list.length; i += 500) {
  const batch = list.slice(i, i + 500);
  const r = await fetch('https://api.osv.dev/v1/querybatch', {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ queries: batch.map(c => ({ package: { ecosystem: 'Maven', name: `${c.group}:${c.name}` }, version: c.version })) })
  });
  if (!r.ok) { console.error(`OSV answered ${r.status}`); process.exit(3); }
  const body = await r.json();
  body.results.forEach((res, k) => { for (const v of res.vulns ?? []) hits.push({ ...batch[k], id: v.id }); });
}

const details = new Map();
for (const id of new Set(hits.map(h => h.id))) {
  const r = await fetch(`https://api.osv.dev/v1/vulns/${id}`);
  details.set(id, r.ok ? await r.json() : {});
}
const sev = d => (d.database_specific?.severity ?? d.severity?.[0]?.score ?? 'unrated');
const fixed = (d, c) => [...new Set((d.affected ?? []).filter(a => a.package?.name === `${c.group}:${c.name}`)
  .flatMap(a => (a.ranges ?? []).flatMap(r => r.events.filter(e => e.fixed).map(e => e.fixed))))].join(', ') || 'none listed';

if (!hits.length) { console.log('OSV: no known vulnerabilities in any shipped coordinate.'); process.exit(0); }
for (const h of hits.sort((a, b) => `${a.group}:${a.name}`.localeCompare(`${b.group}:${b.name}`))) {
  const d = details.get(h.id) ?? {};
  console.log(`${h.group}:${h.name}:${h.version}  ${h.id}  [${sev(d)}]  fixed in: ${fixed(d, h)}  (${h.from.replace(/.*[\\/]/, '')})`);
  console.log(`    ${(d.summary ?? d.details ?? '').split('\n')[0].slice(0, 160)}`);
}
process.exit(1);
