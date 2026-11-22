// Appends hand-migrated copy to res/values/strings.xml with Android's escaping done for you (2026-11-22).
//
//   node infra/local/add-strings.mjs <entries.txt> "<comment for the block>"
//
// entries.txt holds one resource per line, written as the plain text a person reads:
//
//   safety_check_in = Check-in
//   safety_heading_to = Heading to %1$s
//   safety_people.one = %1$d person          (a <plurals>: one line per quantity)
//   safety_people.other = %1$d people
//
// `\n` in a value is a line break; write a value that starts or ends with a space in double quotes. Apostrophes, quotes, &, < and a leading @ or ? are escaped, and a
// value that starts or ends with a space is quoted so Android keeps it (StringResourceWhitespaceTest).
// A key that already exists with the same value is skipped; with a different value it is an error.
import { readFileSync, writeFileSync } from 'node:fs';

const RES = 'app/src/main/res/values/strings.xml';
const [input, comment = 'Hand-migrated copy'] = process.argv.slice(2);
if (!input) { console.error('usage: node infra/local/add-strings.mjs <entries.txt> "<comment>"'); process.exit(2); }

const xmlValue = t => {
  const v = t.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/\\(?!n)/g, '\\\\').replace(/'/g, "\\'").replace(/"/g, '\\"').replace(/^([@?])/, '\\$1');
  return /^\s|\s$/.test(t) ? `"${v}"` : v;
};

let xml = readFileSync(RES, 'utf8');
const existingStrings = new Map([...xml.matchAll(/<string name="([^"]+)"[^>]*>([\s\S]*?)<\/string>/g)].map(m => [m[1], m[2]]));
const existingPlurals = new Set([...xml.matchAll(/<plurals name="([^"]+)"/g)].map(m => m[1]));

const strings = []; const plurals = new Map(); const errors = [];
for (const [n, line] of readFileSync(input, 'utf8').split(/\r?\n/).entries()) {
  if (!line.trim() || line.trimStart().startsWith('#')) continue;
  const m = line.match(/^\s*([a-z0-9_]+)(?:\.(zero|one|two|few|many|other))?\s=\s(.*)$/);
  if (!m) { errors.push(`line ${n + 1}: not "key = value": ${line}`); continue; }
  const [, key, quantity, written] = m;
  // A value whose edges are spaces is written in double quotes: editors strip trailing spaces.
  const text = /^".*"$/.test(written) ? written.slice(1, -1) : written;
  if (quantity) { if (!plurals.has(key)) plurals.set(key, []); plurals.get(key).push([quantity, text]); continue; }
  const value = xmlValue(text);
  if (existingStrings.has(key)) { if (existingStrings.get(key) !== value) errors.push(`${key} exists with a different value`); continue; }
  if (strings.some(([k]) => k === key)) { errors.push(`${key} twice in ${input}`); continue; }
  strings.push([key, value]);
}
for (const [key, items] of plurals) {
  if (existingPlurals.has(key) || existingStrings.has(key)) errors.push(`plurals ${key} already exists`);
  if (!items.some(([q]) => q === 'other')) errors.push(`plurals ${key} has no "other"`);
}
if (errors.length) { console.error(errors.join('\n')); process.exit(1); }

const lines = [`    <!-- ${comment} -->`];
for (const [k, v] of strings) lines.push(`    <string name="${k}">${v}</string>`);
for (const [k, items] of plurals) {
  lines.push(`    <plurals name="${k}">`);
  for (const [q, t] of items) lines.push(`        <item quantity="${q}">${xmlValue(t)}</item>`);
  lines.push('    </plurals>');
}
xml = xml.replace(/<\/resources>\s*$/, '\n' + lines.join('\n') + '\n</resources>\n');
writeFileSync(RES, xml);
console.log(`${strings.length} strings and ${plurals.size} plurals added to ${RES}`);
