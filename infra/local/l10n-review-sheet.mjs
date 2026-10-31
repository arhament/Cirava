// Writes docs/l10n/ur-review.csv: every English resource beside its Urdu draft, for a fluent reviewer (2026-10-31).
//
//   node infra/local/l10n-review-sheet.mjs
//
// Drafts come from docs/l10n/ur-drafts.json (key -> Urdu). A draft is NOT a translation: the status
// column says "draft — needs fluent review" until a reviewer changes it to "reviewed by <name>".
// Nothing here writes res/values-ur; Urdu ships only after review (docs/l10n/localization-plan.md).
import { readFileSync, writeFileSync, existsSync } from 'node:fs';

const xml = readFileSync('app/src/main/res/values/strings.xml', 'utf8');
const drafts = existsSync('docs/l10n/ur-drafts.json') ? JSON.parse(readFileSync('docs/l10n/ur-drafts.json', 'utf8')) : {};
const reviewed = new Map();
if (existsSync('docs/l10n/ur-review.csv')) {
  // Keep a reviewer's work across regenerations: key, english, urdu, status.
  for (const line of readFileSync('docs/l10n/ur-review.csv', 'utf8').split('\n').slice(1)) {
    const cells = [...line.matchAll(/"((?:[^"]|"")*)"/g)].map(m => m[1].replace(/""/g, '"'));
    if (cells.length === 4 && cells[3].startsWith('reviewed')) reviewed.set(cells[0], cells);
  }
}
const decode = v => v.replace(/\\'/g, "'").replace(/\\"/g, '"').replace(/\\n/g, '\n').replace(/&lt;/g, '<').replace(/&amp;/g, '&');
const rows = [];
for (const m of xml.matchAll(/<string name="([^"]+)"[^>]*>([\s\S]*?)<\/string>/g)) rows.push([m[1], decode(m[2])]);
for (const m of xml.matchAll(/<plurals name="([^"]+)">([\s\S]*?)<\/plurals>/g))
  for (const i of m[2].matchAll(/<item quantity="(\w+)">([\s\S]*?)<\/item>/g)) rows.push([`${m[1]}[${i[1]}]`, decode(i[2])]);

const q = s => `"${String(s).replace(/"/g, '""')}"`;
let drafted = 0, kept = 0;
const out = ['key,english,urdu,status'];
for (const [key, en] of rows) {
  if (key === 'app_name') continue; // a name, not a word
  const prior = reviewed.get(key);
  if (prior && prior[1] === en) { out.push(prior.map(q).join(',')); kept++; continue; }
  const ur = drafts[key] ?? '';
  if (ur) drafted++;
  out.push([key, en, ur, ur ? 'draft — needs fluent review' : 'untranslated'].map(q).join(','));
}
writeFileSync('docs/l10n/ur-review.csv', '﻿' + out.join('\n') + '\n');
console.log(`${rows.length - 1} strings: ${kept} reviewed, ${drafted} drafted, ${rows.length - 1 - kept - drafted} untranslated -> docs/l10n/ur-review.csv`);
