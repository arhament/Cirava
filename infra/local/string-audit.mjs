// Counts user-facing text still written in Kotlin instead of Android string resources.
//
//   node infra/local/string-audit.mjs [--list] [--check] [root ...]      (default root: app/src/main/java)
//
// Rewritten 2026-11-22. The first version paired quotes with a regular expression, so one empty "" or a
// template holding its own quotes swallowed whole blocks of code, and it only looked at a few call
// shapes — it reported 747 while notification templates, channel names and account copy went uncounted.
// This one tokenizes Kotlin (comments, raw strings, ${} templates and the literals nested inside them)
// and counts every literal that reads as words, in any position, unless it is plainly not for a person:
//
//   - a log line, an exception, a require/check message, a codec's corruption reason, a toString();
//   - a URL, path, route, header, auth scheme, preference key, file name, format pattern or regex;
//   - a when-key or comparison operand (a value that is matched, not shown);
//   - anything inside an @Preview function (never shown to a person on a device).
//
// What is left and is still not Cirava's to translate is listed by hand, each with its reason, in
// docs/l10n/literal-allowlist.json; an entry that no longer matches anything is reported as stale, so
// the list cannot quietly outlive the code. --check exits 1 when anything unlisted (or stale) remains.
import { readdirSync, readFileSync, statSync, existsSync } from 'node:fs';
import { join, relative } from 'node:path';

const args = process.argv.slice(2);
const list = args.includes('--list');
const check = args.includes('--check');
const roots = args.filter(a => !a.startsWith('--'));
if (!roots.length) roots.push('app/src/main/java');
const ALLOW = 'docs/l10n/literal-allowlist.json';
const allow = existsSync(ALLOW) ? JSON.parse(readFileSync(ALLOW, 'utf8')).entries : [];

const files = [];
for (const root of roots) (function walk(d) { for (const n of readdirSync(d)) { const p = join(d, n); statSync(p).isDirectory() ? walk(p) : p.endsWith('.kt') && files.push(p); } })(root);

// ---- a small Kotlin scanner ---------------------------------------------------------------------------
function skipString(s, i) {
  if (s.startsWith('"""', i)) { const e = s.indexOf('"""', i + 3); return e < 0 ? s.length : e + 3; }
  i++;
  while (i < s.length && s[i] !== '"') {
    if (s[i] === '\\') { i += 2; continue; }
    if (s[i] === '$' && s[i + 1] === '{') { i = skipBraces(s, i + 1); continue; }
    i++;
  }
  return i + 1;
}
function skipBraces(s, i) {
  let depth = 0;
  while (i < s.length) {
    const c = s[i];
    if (c === '"') { i = skipString(s, i); continue; }
    if (c === '/' && s[i + 1] === '/') { i = s.indexOf('\n', i); if (i < 0) return s.length; continue; }
    if (c === '/' && s[i + 1] === '*') { i = s.indexOf('*/', i + 2) + 2; continue; }
    if (c === "'") { i += s[i + 1] === '\\' ? 4 : 3; continue; }
    if (c === '{') depth++;
    else if (c === '}') { depth--; if (depth === 0) return i + 1; }
    i++;
  }
  return i;
}
/** Every string literal token, including those nested in ${} templates: [start, end) pairs. */
function literals(s, start = 0, end = s.length, out = []) {
  let i = start;
  while (i < end) {
    const c = s[i];
    if (c === '/' && s[i + 1] === '/') { i = s.indexOf('\n', i); if (i < 0) break; continue; }
    if (c === '/' && s[i + 1] === '*') { i = s.indexOf('*/', i + 2) + 2; continue; }
    if (c === "'") { i += s[i + 1] === '\\' ? 4 : 3; continue; }
    if (c === '"') {
      const e = skipString(s, i);
      out.push([i, e]);
      if (!s.startsWith('"""', i)) {
        let j = i + 1;
        while (j < e - 1) {
          if (s[j] === '\\') { j += 2; continue; }
          if (s[j] === '$' && s[j + 1] === '{') { const k = skipBraces(s, j + 1); literals(s, j + 2, k - 1, out); j = k; continue; }
          j++;
        }
      }
      i = e; continue;
    }
    i++;
  }
  return out;
}
/** [start, end) of every function body annotated @Preview. */
function previewBodies(s) {
  const out = [];
  for (const m of s.matchAll(/@Preview\b[^\n]*\n(?:\s*@[^\n]*\n)*\s*(?:private\s+|internal\s+)?fun\s+\w+\s*\([^)]*\)\s*\{/g)) {
    out.push([m.index, skipBraces(s, m.index + m[0].length - 1)]);
  }
  return out;
}

// What comes right before a literal that is not for a person.
const NOT_FOR_PEOPLE_BEFORE = new RegExp('(?:' + [
  /\bLog\.\w+\((?:\s*\w+\s*,)?/, /\blog\.\w+\(/, /println\(/, /\berror\(/, /\brequire\(/, /\bcheck\(/,
  /requireNotNull\(/, /checkNotNull\(/, /Exception\(/, /Error\(/, /\bcorrupt\(/, /\bheader\(/, /\burl\(/,
  /Regex\(/, /ofPattern\(/, /testTag\(/, /@Preview\(/, /getString\((?:[^)]*,)?/, /getBoolean\(/, /putString\(/,
  /putExtra\(/, /getStringExtra\(/, /\bget\(/, /jsonPrimitive/, /\bTAG\s*=/, /\.contains\(/, /\.startsWith\(/,
  /\.endsWith\(/, /==/, /!=/, /\bkey\s*=/, /\bkey\(/, /\broute\s*=/, /contentType\s*=/, /\bin\s+setOf\(/,
  /setAction\(/, /Uri\.parse\(/, /\.format\(/, /String\.format\(/, /\bname\s*=/,
  /toString\(\)\s*(?::\s*String\s*)?=/, /\b(?:require|check|requireNotNull|checkNotNull)\(.*\)\s*\{/
].map(r => r.source).join('|') + ')\\s*$');

const isIdentifier = t => /^[A-Za-z_][\w.$-]*$/.test(t) && !/^[A-Z][a-z]+$/.test(t);  // FooBar, foo_bar, a.b, kebab-case
// An auth scheme, a file name, a path, a URL, a format or markup: values for machines.
const isMachine = t => /^Bearer\b/.test(t) || /^[\w.$ -]+\.(json|txt|csv|png|jpg)$/.test(t) ||
  /^(\/|https?:|main\/|v\d+\/|[a-z]+:\/\/|\{|\[|<|%|#)/.test(t) || /^[\w.-]+\/[\w./{}$-]*$/.test(t);

let total = 0, allowed = 0;
const rows = []; const used = new Set();
for (const f of files) {
  const rel = relative('.', f).replace(/\\/g, '/');
  const src = readFileSync(f, 'utf8').replace(/\r\n/g, '\n');
  const previews = previewBodies(src);
  const hits = [];
  for (const [s, e] of literals(src)) {
    if (previews.some(([a, b]) => s >= a && s < b)) continue;
    const raw = src.slice(s, e);
    const body = raw.startsWith('"""') ? raw.slice(3, -3) : raw.slice(1, -1);
    const text = body.replace(/\$\{[^}]*\}|\$\w+/g, ' ').trim();
    if (!/[A-Za-z]{2,}/.test(text)) continue;
    const words = text.match(/[A-Za-z]{2,}/g);
    const sentence = /\s/.test(text) && words.some(w => w.length >= 3);
    const word = /^[A-Z][a-z]+[.!?…]?$/.test(text);
    if (!sentence && !word) continue;
    if (isIdentifier(text) || isMachine(text)) continue;
    const lineStart = src.lastIndexOf('\n', s) + 1;
    if (/^\s*(import|package)\b/.test(src.slice(lineStart, s))) continue;
    if (NOT_FOR_PEOPLE_BEFORE.test(src.slice(Math.max(lineStart, s - 120), s))) continue;
    if (/^\s*(->|==|!=|\bin\b|,\s*"[^"]*"\s*->)/.test(src.slice(e, e + 30))) continue; // a when-key or a comparison operand
    const line = src.slice(0, s).split('\n').length;
    const entry = allow.find(a => a.file === rel && a.text === body);
    if (entry) { allowed++; used.add(entry); continue; }
    hits.push(`${line}: ${raw.length > 140 ? raw.slice(0, 137) + '…' : raw}`);
  }
  if (hits.length) { rows.push([rel, hits]); total += hits.length; }
}
rows.sort((a, b) => b[1].length - a[1].length);
for (const [f, h] of rows) {
  console.log(String(h.length).padStart(4), f);
  if (list) h.forEach(x => console.log('       ' + x));
}
const stale = allow.filter(a => !used.has(a));
stale.forEach(a => console.log(`stale allow-list entry: ${a.file}: ${a.text}`));
console.log(`${String(total).padStart(4)} user-facing literals in ${rows.length} files (of ${files.length}); ${allowed} allow-listed in ${ALLOW}`);
if (check && (total > 0 || stale.length)) process.exit(1);
