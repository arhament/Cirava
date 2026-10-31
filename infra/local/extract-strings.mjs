// Moves plain user-facing literals at composable call sites into res/values/strings.xml (2026-10-31).
//
//   node infra/local/extract-strings.mjs [--write | --check]
//
// --check exits 1 when any call site is left to move, so a build step can refuse new hardcoded text
// (app/src/test/.../HardcodedStringGuardTest covers the common call sites inside the unit tests).
//
// Only call sites where stringResource() is always legal are touched — the literal is an argument of
// a @Composable call: Text("…"), ListRow("…"), SectionHeader("…"), ScreenHeader(title = "…"),
// BackLink("…"), ActionPill(text = "…"), EmptyState/ErrorState(title/description/actionLabel/
// retryLabel = "…"). Literals with interpolation ($), semantics { } labels, *Copy objects and view
// models are left for hand migration; infra/local/string-audit.mjs counts what remains. The English
// text is unchanged, byte for byte, so tests that read the screen keep their meaning.
import { readFileSync, writeFileSync, readdirSync, statSync } from 'node:fs';
import { join, basename } from 'node:path';

const write = process.argv.includes('--write');
const ROOT = 'app/src/main/java/com/cirava/app';
const RES = 'app/src/main/res/values/strings.xml';

const files = [];
(function walk(d) { for (const n of readdirSync(d)) { const p = join(d, n); statSync(p).isDirectory() ? walk(p) : p.endsWith('.kt') && files.push(p); } })(ROOT);

// One literal, and a whole "…" + "…" chain of them (long copy is split across lines): the resource
// must hold the whole sentence, or a translator gets half of one.
const ONE = '"(?:[^"\\\\$]|\\\\.)*"';
const LIT = `(${ONE}(?:\\s*\\+\\s*${ONE})*)`;
const SITES = [
  new RegExp(`\\bText\\(\\s*(?:text\\s*=\\s*)?${LIT}`, 'g'),
  new RegExp(`\\b(?:ListRow|SectionHeader|BackLink)\\(\\s*(?:title\\s*=\\s*|label\\s*=\\s*|text\\s*=\\s*)?${LIT}`, 'g'),
  new RegExp(`\\bScreenHeader\\(\\s*title\\s*=\\s*${LIT}`, 'g'),
  new RegExp(`\\bActionPill\\(\\s*text\\s*=\\s*${LIT}`, 'g'),
  new RegExp(`\\b(?:EmptyState|ErrorState)\\([^)]*?\\b(?:title|description|actionLabel|retryLabel)\\s*=\\s*${LIT}`, 'g')
];

/** Kotlin string literal body -> the text it denotes. */
const unescapeKotlin = s => s.replace(/\\u([0-9a-fA-F]{4})|\\(.)/g, (_, u, c) => u ? String.fromCharCode(parseInt(u, 16)) : ({ n: '\n', t: '\t', '"': '"', "'": "'", '\\': '\\', $: '$' }[c] ?? c));
/** Text -> an Android string resource value. */
const xmlValue = t => quoteEdges(t.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/\\/g, '\\\\').replace(/'/g, "\\'").replace(/"/g, '\\"').replace(/\n/g, '\\n').replace(/^([@?])/, '\\$1'));
// A value that starts or ends with a space is joined to other text; Android trims that space unless the
// value is quoted, which turned "shared. You're" into "shared.You're" on the phone (2026-10-31).
const quoteEdges = v => /^\s|\s$/.test(v) ? `"${v}"` : v;
const slug = t => t.toLowerCase().replace(/[^a-z0-9]+/g, '_').replace(/^_+|_+$/g, '').slice(0, 40).replace(/_+$/, '') || 'text';
const prefixOf = f => basename(f, '.kt').replace(/(Screen|Section|Content|Sheet|Dialog)$/, '').replace(/([a-z0-9])([A-Z])/g, '$1_$2').toLowerCase();

let xml = readFileSync(RES, 'utf8');
const existing = new Map([...xml.matchAll(/<string name="([^"]+)"[^>]*>([\s\S]*?)<\/string>/g)].map(m => [m[1], m[2]]));
const added = [];
let total = 0;
const perFile = [];

for (const f of files) {
  const src = readFileSync(f, 'utf8');
  // Copy objects never call Text(); a screen file that also holds one is processed for its screens.
  if (/Copy\.kt$/.test(f) || /ViewModel\.kt$/.test(f)) continue;
  const prefix = prefixOf(f);
  let out = src;
  let n = 0;
  for (const re of SITES) {
    out = out.replace(re, (whole, chain, offset, all) => {
      // A chain continued by + something that is not a plain literal (a variable, a call) is dynamic: leave it.
      if (/^\s*\+/.test(all.slice(offset + whole.length))) return whole;
      const body = chain.slice(1, -1).split(/"\s*\+\s*"/).join('');
      const text = unescapeKotlin(body);
      if (!/[A-Za-z]{2,}/.test(text)) return whole;
      let key = `${prefix}_${slug(text)}`;
      let i = 2;
      while (existing.has(key) && existing.get(key) !== xmlValue(text)) key = `${prefix}_${slug(text)}_${i++}`;
      if (!existing.has(key)) { existing.set(key, xmlValue(text)); added.push([key, text]); }
      n += 1;
      const at = whole.lastIndexOf(chain);
      return whole.slice(0, at) + `stringResource(R.string.${key})` + whole.slice(at + chain.length);
    });
  }
  if (n === 0) continue;
  total += n;
  perFile.push([f.replace(/\\/g, '/').replace(ROOT + '/', ''), n]);
  if (write) {
    if (!/^import androidx\.compose\.ui\.res\.stringResource$/m.test(out)) out = out.replace(/^(package [^\n]+\n)/, `$1\nimport androidx.compose.ui.res.stringResource`);
    if (!/^import com\.cirava\.app\.R$/m.test(out)) out = out.replace(/^(package [^\n]+\n)/, `$1\nimport com.cirava.app.R`);
    writeFileSync(f, out);
  }
}

// ---- second pass: plain text arguments of the app's own @Composable functions ----------------------
// SwitchRow("Pinned", "Keeps it at the top…") and the like. Only top-level arguments (not inside a
// nested call or lambda), and only literals that read as text — a space, or a capital first letter —
// so routes ("main/map"), keys and test tags are never touched.
const composables = new Set();
for (const f of files) for (const m of readFileSync(f, 'utf8').matchAll(/@Composable\s+(?:(?:private|internal|public)\s+)?fun\s+(?:[\w.]+\.)?(\w+)\s*\(/g)) composables.add(m[1]);
['Text', 'ListRow', 'SectionHeader', 'ScreenHeader', 'BackLink', 'ActionPill', 'Preview'].forEach(n => composables.delete(n));

function topLevelLiterals(src, open) {
  // Returns [start, end) of plain literal chains at depth 1 of the call whose '(' is at `open`.
  const out = []; let depth = 0;
  for (let i = open; i < src.length; i++) {
    const c = src[i];
    // Comments are not arguments: a quoted phrase in one stays as it is.
    if (c === '/' && src[i + 1] === '/') { while (i < src.length && src[i] !== '\n') i++; continue; }
    if (c === '/' && src[i + 1] === '*') { i = src.indexOf('*/', i + 2); if (i < 0) break; i++; continue; }
    if (c === "'") { i++; if (src[i] === '\\') i++; i++; continue; }
    if (c === '"') {
      const start = i; i++;
      while (i < src.length && src[i] !== '"') { if (src[i] === '\\') i++; i++; }
      if (depth === 1) out.push([start, i + 1]);
      continue;
    }
    if (c === '(' || c === '{' || c === '[') depth++;
    else if (c === ')' || c === '}' || c === ']') { depth--; if (depth === 0) return out; }
  }
  return out;
}

for (const f of files) {
  if (/Copy\.kt$/.test(f) || /ViewModel\.kt$/.test(f)) continue;
  let src = readFileSync(f, 'utf8');
  const prefix = prefixOf(f);
  const edits = [];
  for (const m of src.matchAll(new RegExp(`\\b(${[...composables].join('|')})\\(`, 'g'))) {
    // Skip declarations: "fun Name(".
    if (/fun\s+(?:[\w.]+\.)?$/.test(src.slice(Math.max(0, m.index - 40), m.index))) continue;
    for (const [s, e] of topLevelLiterals(src, m.index + m[0].length - 1)) {
      const raw = src.slice(s + 1, e - 1);
      if (raw.includes('$')) continue;
      // The literal must not be glued to an expression: "a" + x, x + "a", or a named non-text argument.
      const before = src.slice(Math.max(0, s - 40), s), after = src.slice(e, e + 3);
      if (/\+\s*$/.test(before) || /^\s*\+/.test(after)) continue;
      if (/\b(?:route|key|tag|testTag|id|contentType|url|path|scheme|mimeType)\s*=\s*$/.test(before)) continue;
      const text = unescapeKotlin(raw);
      if (!/[A-Za-z]{2,}/.test(text) || !(/\s/.test(text) || /^[A-Z]/.test(text))) continue;
      edits.push([s, e, text]);
    }
  }
  if (!edits.length) continue;
  for (const [s, e, text] of edits.sort((a, b) => b[0] - a[0])) {
    let key = `${prefix}_${slug(text)}`; let i = 2;
    while (existing.has(key) && existing.get(key) !== xmlValue(text)) key = `${prefix}_${slug(text)}_${i++}`;
    if (!existing.has(key)) { existing.set(key, xmlValue(text)); added.push([key, text]); }
    src = src.slice(0, s) + `stringResource(R.string.${key})` + src.slice(e);
  }
  total += edits.length;
  perFile.push([f.replace(/\\/g, '/').replace(ROOT + '/', '') + ' (args)', edits.length]);
  if (write) {
    if (!/^import androidx\.compose\.ui\.res\.stringResource$/m.test(src)) src = src.replace(/^(package [^\n]+\n)/, `$1\nimport androidx.compose.ui.res.stringResource`);
    if (!/^import com\.cirava\.app\.R$/m.test(src)) src = src.replace(/^(package [^\n]+\n)/, `$1\nimport com.cirava.app.R`);
    writeFileSync(f, src);
  }
}

if (write && added.length) {
  const block = '\n    <!-- Moved from composable call sites by infra/local/extract-strings.mjs (2026-10-31). -->\n' +
    added.map(([k, t]) => `    <string name="${k}"${t.includes('%') ? ' formatted="false"' : ''}>${xmlValue(t)}</string>`).join('\n') + '\n';
  xml = xml.replace(/<\/resources>\s*$/, block + '</resources>\n');
  writeFileSync(RES, xml);
}
perFile.sort((a, b) => b[1] - a[1]).forEach(([f, n]) => console.log(String(n).padStart(4), f));
console.log(`${total} call sites in ${perFile.length} files; ${added.length} new resources${write ? ' (written)' : ' (dry run)'}`);
if (process.argv.includes('--check') && total > 0) process.exit(1);
