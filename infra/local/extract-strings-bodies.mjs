// Third localization pass (2026-10-31): plain text literals inside @Composable function bodies.
//
//   node infra/local/extract-strings-bodies.mjs [--write]          move literals, write strings.xml
//   node infra/local/extract-strings-bodies.mjs --revert <log>     undo the ones the compiler rejected
//   node infra/local/extract-strings-bodies.mjs --prune            drop added resources nothing uses
//
// extract-strings.mjs moves literals that are direct arguments of composables. What it leaves in
// screen code is text chosen in an `if`/`when`, held in a `val`, or built for a dialog — still
// inside a @Composable body, where stringResource() is legal. Not every place inside a body is
// composable (an onClick or semantics lambda is not), and only the compiler knows for certain: so
// this pass converts, the build reports "@Composable invocations can only happen…" for the ones
// that cannot be, and --revert puts exactly those literals back. The English is unchanged byte for
// byte, so tests that read the screen keep their meaning. Interpolated text is left for hand work:
// it needs placeholders, and often plurals.
import { readFileSync, writeFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, basename } from 'node:path';

const ROOT = 'app/src/main/java/com/cirava/app';
const RES = 'app/src/main/res/values/strings.xml';
const MANIFEST = 'app/build/extract-strings-bodies.json';
const args = process.argv.slice(2);
const write = args.includes('--write');

const files = [];
(function walk(d) { for (const n of readdirSync(d)) { const p = join(d, n); statSync(p).isDirectory() ? walk(p) : p.endsWith('.kt') && files.push(p); } })(ROOT);

const unescapeKotlin = s => s.replace(/\\u([0-9a-fA-F]{4})|\\(.)/g, (_, u, c) => u ? String.fromCharCode(parseInt(u, 16)) : ({ n: '\n', t: '\t', '"': '"', "'": "'", '\\': '\\', $: '$' }[c] ?? c));
const xmlValue = t => quoteEdges(t.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/\\/g, '\\\\').replace(/'/g, "\\'").replace(/"/g, '\\"').replace(/\n/g, '\\n').replace(/^([@?])/, '\\$1'));
// A value that starts or ends with a space is joined to other text; Android trims that space unless the
// value is quoted, which turned "shared. You're" into "shared.You're" on the phone (2026-10-31).
const quoteEdges = v => /^\s|\s$/.test(v) ? `"${v}"` : v;
const slug = t => t.toLowerCase().replace(/[^a-z0-9]+/g, '_').replace(/^_+|_+$/g, '').slice(0, 40).replace(/_+$/, '') || 'text';
const prefixOf = f => basename(f, '.kt').replace(/(Screen|Section|Content|Sheet|Dialog)$/, '').replace(/([a-z0-9])([A-Z])/g, '$1_$2').toLowerCase();

// ---- a small Kotlin scanner: strings (with ${} templates and raw strings), comments, chars ------------
function skipString(src, i) {          // i at the opening quote; returns index after the closing quote
  if (src.startsWith('"""', i)) { const e = src.indexOf('"""', i + 3); return e < 0 ? src.length : e + 3; }
  i++;
  while (i < src.length && src[i] !== '"') {
    if (src[i] === '\\') { i += 2; continue; }
    if (src[i] === '$' && src[i + 1] === '{') { i = skipBraces(src, i + 1); continue; }
    i++;
  }
  return i + 1;
}
function skipBraces(src, i) {           // i at '{'; returns index after the matching '}'
  let depth = 0;
  while (i < src.length) {
    const c = src[i];
    if (c === '"') { i = skipString(src, i); continue; }
    if (c === '/' && src[i + 1] === '/') { i = src.indexOf('\n', i); if (i < 0) return src.length; continue; }
    if (c === '/' && src[i + 1] === '*') { i = src.indexOf('*/', i + 2) + 2; continue; }
    if (c === "'") { i += src[i + 1] === '\\' ? 4 : 3; continue; }
    if (c === '{') depth++;
    else if (c === '}') { depth--; if (depth === 0) return i + 1; }
    i++;
  }
  return i;
}
/** Top-level string literal tokens in [start, end): [s, e) pairs, templates and comments excluded. */
function literals(src, start, end) {
  const out = [];
  let i = start;
  while (i < end) {
    const c = src[i];
    if (c === '/' && src[i + 1] === '/') { i = src.indexOf('\n', i); if (i < 0) break; continue; }
    if (c === '/' && src[i + 1] === '*') { i = src.indexOf('*/', i + 2) + 2; continue; }
    if (c === "'") { i += src[i + 1] === '\\' ? 4 : 3; continue; }
    if (c === '"') { const e = skipString(src, i); if (!src.startsWith('"""', i)) out.push([i, e]); i = e; continue; }
    i++;
  }
  return out;
}
function composableBodies(src) {
  const bodies = [];
  for (const m of src.matchAll(/@Composable\s+(?:@\w+(?:\([^)]*\))?\s+)*(?:(?:private|internal|public)\s+)?fun\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?\w+\s*\(/g)) {
    // the parameter list, then the body's '{' (an expression body '=' is skipped)
    let i = m.index + m[0].length - 1, depth = 0;
    for (; i < src.length; i++) {
      const c = src[i];
      if (c === '"') { i = skipString(src, i) - 1; continue; }
      if (c === '(') depth++; else if (c === ')') { depth--; if (depth === 0) break; }
    }
    const rest = src.slice(i + 1, i + 200);
    const open = rest.search(/[{=]/);
    if (open < 0 || rest[open] !== '{') continue;
    const s = i + 1 + open;
    bodies.push([s, skipBraces(src, s)]);
  }
  return bodies;
}

const SKIP_BEFORE = /(testTag\(|\btag\s*=|\bkey\s*=|\broute|contentType|navigate\(|==|!=|\+|Log\.\w+\(|println\(|Regex\(|startsWith\(|endsWith\(|contains\(|split\(|replace\(|equals\(|\bname\s*=|\bid\s*=|\burl\s*=|putExtra\(|Uri\.parse\(|\bin\s+setOf\(|error\(|require\(|check\()\s*$/;
const SKIP_AFTER = /^\s*(\+|->|==|!=|\.equals|\bin\b|to\s)/;

// ---- revert / prune ---------------------------------------------------------------------------------
if (args.includes('--revert') || args.includes('--prune')) {
  const manifest = existsSync(MANIFEST) ? JSON.parse(readFileSync(MANIFEST, 'utf8')) : {};
  if (args.includes('--revert')) {
    const log = readFileSync(args[args.indexOf('--revert') + 1], 'utf8');
    const hits = [...log.matchAll(/e: file:\/\/\/(.+?\.kt):(\d+):(\d+) @Composable invocations can only happen/g)];
    const byFile = {};
    for (const [, f, line, col] of hits) (byFile[f] ??= []).push([+line, +col]);
    let reverted = 0;
    for (const [f, spots] of Object.entries(byFile)) {
      const lines = readFileSync(f, 'utf8').split('\n');
      for (const [line, col] of spots) {
        const text = lines[line - 1];
        // the stringResource(...) call that starts at or right before the reported column
        const calls = [...text.matchAll(/stringResource\(R\.string\.(\w+)\)/g)];
        const call = calls.filter(c => c.index <= col - 1).pop() ?? calls[0];
        if (!call || !(call[1] in manifest)) continue;
        lines[line - 1] = text.slice(0, call.index) + manifest[call[1]] + text.slice(call.index + call[0].length);
        reverted++;
      }
      writeFileSync(f, lines.join('\n'));
    }
    console.log(`${reverted} conversions reverted in ${Object.keys(byFile).length} files`);
  }
  if (args.includes('--prune')) {
    const code = files.map(f => readFileSync(f, 'utf8')).join('\n');
    let xml = readFileSync(RES, 'utf8');
    let pruned = 0;
    for (const key of Object.keys(manifest)) {
      if (code.includes(`R.string.${key})`) || code.includes(`R.string.${key},`)) continue;
      xml = xml.replace(new RegExp(`\\n    <string name="${key}"[^>]*>[\\s\\S]*?</string>`), () => { pruned++; return ''; });
    }
    writeFileSync(RES, xml);
    console.log(`${pruned} unused resources pruned`);
  }
  process.exit(0);
}

// ---- convert ----------------------------------------------------------------------------------------
let xml = readFileSync(RES, 'utf8');
const existing = new Map([...xml.matchAll(/<string name="([^"]+)"[^>]*>([\s\S]*?)<\/string>/g)].map(m => [m[1], m[2]]));
const added = [];
const manifest = {};
let total = 0;
const perFile = [];
for (const f of files) {
  if (/Copy\.kt$/.test(f) || /ViewModel\.kt$/.test(f)) continue;
  let src = readFileSync(f, 'utf8');
  if (!src.includes('@Composable')) continue;
  const prefix = prefixOf(f);
  const edits = [];
  for (const [bs, be] of composableBodies(src)) {
    for (const [s, e] of literals(src, bs, be)) {
      const raw = src.slice(s + 1, e - 1);
      if (raw.includes('$')) continue;
      const text = unescapeKotlin(raw);
      if (!/[A-Za-z]{2,}/.test(text) || !(/\s/.test(text) || /^[A-Z][a-z]/.test(text))) continue;
      if (SKIP_BEFORE.test(src.slice(Math.max(0, s - 40), s)) || SKIP_AFTER.test(src.slice(e, e + 12))) continue;
      if (/^\s*(const\s+val|@)/.test(src.slice(src.lastIndexOf('\n', s) + 1, s))) continue;
      edits.push([s, e, text, src.slice(s, e)]);
    }
  }
  if (!edits.length) continue;
  // de-duplicate overlapping ranges (nested composable bodies report the same literal twice)
  const seen = new Set();
  const unique = edits.filter(([s]) => !seen.has(s) && seen.add(s));
  for (const [s, e, text, literal] of unique.sort((a, b) => b[0] - a[0])) {
    let key = `${prefix}_${slug(text)}`; let i = 2;
    while (existing.has(key) && existing.get(key) !== xmlValue(text)) key = `${prefix}_${slug(text)}_${i++}`;
    if (!existing.has(key)) { existing.set(key, xmlValue(text)); added.push([key, text]); manifest[key] = literal; }
    else if (!(key in manifest)) manifest[key] = literal;
    src = src.slice(0, s) + `stringResource(R.string.${key})` + src.slice(e);
  }
  total += unique.length;
  perFile.push([f.replace(/\\/g, '/').replace(ROOT + '/', ''), unique.length]);
  if (write) {
    if (!/^import androidx\.compose\.ui\.res\.stringResource$/m.test(src)) src = src.replace(/^(package [^\n]+\n)/, `$1\nimport androidx.compose.ui.res.stringResource`);
    if (!/^import com\.cirava\.app\.R$/m.test(src)) src = src.replace(/^(package [^\n]+\n)/, `$1\nimport com.cirava.app.R`);
    writeFileSync(f, src);
  }
}
if (write) {
  if (added.length) {
    const block = '\n    <!-- Moved from composable bodies by infra/local/extract-strings-bodies.mjs (2026-10-31). -->\n' +
      added.map(([k, t]) => `    <string name="${k}"${t.includes('%') ? ' formatted="false"' : ''}>${xmlValue(t)}</string>`).join('\n') + '\n';
    xml = xml.replace(/<\/resources>\s*$/, block + '</resources>\n');
    writeFileSync(RES, xml);
  }
  writeFileSync(MANIFEST, JSON.stringify(manifest, null, 1));
}
perFile.sort((a, b) => b[1] - a[1]).slice(0, 15).forEach(([f, n]) => console.log(String(n).padStart(4), f));
console.log(`${total} literals in ${perFile.length} files; ${added.length} new resources${write ? ' (written)' : ' (dry run)'}`);
