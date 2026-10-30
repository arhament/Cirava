// Counts user-facing text still written in Kotlin instead of Android string resources (2026-10-30).
//
//   node infra/local/string-audit.mjs [app/src/main/java]
//
// Counts, per file: string literals passed to Text(...), label/title/description/contentDescription
// arguments, and literals in *Copy objects. Interpolated literals count once. Test tags, routes, log
// keys and identifiers are excluded. It is a measure for the localization plan, not a linter: a
// literal it misses is still a literal, and the plan says so.
import { readdirSync, readFileSync, statSync } from 'node:fs';
import { join, relative } from 'node:path';

const root = process.argv[2] ?? 'app/src/main/java';
const files = [];
(function walk(d) { for (const n of readdirSync(d)) { const p = join(d, n); statSync(p).isDirectory() ? walk(p) : p.endsWith('.kt') && files.push(p); } })(root);

const USER_FACING = [
  /\bText\(\s*"((?:[^"\\]|\\.)*)"/g,
  /\b(?:label|title|description|message|detail|actionLabel|retryLabel|subtitle|badge|text|headline|contentDescription)\s*=\s*"((?:[^"\\]|\\.)*)"/g,
  /\b(?:ListRow|SectionHeader|ScreenHeader|BackLink|ActionPill|Note)\(\s*(?:title\s*=\s*)?"((?:[^"\\]|\\.)*)"/g
];
const COPY_LITERAL = /"((?:[^"\\]|\\.)*[A-Za-z]{3,}(?:[^"\\]|\\.)*)"/g;
const NOT_COPY = /^(main\/|map\.|you\.|tab\.|circles\.|membership\.|location\.|gathering\.|safety\.|account\.|auth\.|com\.|android\.|https?:|cirava[._]|[a-z]+[A-Z]\w*$|[A-Z_]+$)/;

let total = 0;
const rows = [];
for (const f of files) {
  const src = readFileSync(f, 'utf8');
  const found = new Set();
  for (const re of USER_FACING) for (const m of src.matchAll(re)) if (/[A-Za-z]{2,}/.test(m[1]) && !NOT_COPY.test(m[1])) found.add(m[1]);
  if (/object \w*Copy\b/.test(src)) for (const m of src.matchAll(COPY_LITERAL)) if (!NOT_COPY.test(m[1]) && /\s/.test(m[1])) found.add(m[1]);
  if (found.size) { rows.push([relative(root, f).replace(/\\/g, '/'), found.size]); total += found.size; }
}
rows.sort((a, b) => b[1] - a[1]);
for (const [f, n] of rows) console.log(String(n).padStart(4), f);
console.log(`${String(total).padStart(4)} user-facing literals in ${rows.length} files (of ${files.length})`);
