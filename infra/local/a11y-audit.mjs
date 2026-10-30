// Accessibility audit of whatever Cirava screen is open on the phone (Phase 22).
//
//   node infra/local/a11y-audit.mjs <adb serial> "<screen name>"
//
// Reads the screen's accessibility tree with `uiautomator dump` (the same tree TalkBack reads) and
// reports, for Cirava's own package only:
//   - unlabelled controls: clickable nodes with no text and no content description, themselves or
//     in any descendant — TalkBack would announce them as "button" and nothing else;
//   - small touch targets: clickable nodes smaller than 48 x 48 dp (Android's minimum).
// Exits 1 when any is found. It reads the screen; it never taps anything.
import { execFileSync } from 'node:child_process';

const [serial, screen = 'current screen'] = process.argv.slice(2);
if (!serial) { console.error('usage: a11y-audit.mjs <serial> "<screen name>"'); process.exit(2); }
const adb = (...a) => execFileSync(process.env.ADB ?? 'adb', ['-s', serial, ...a], { encoding: 'utf8', env: { ...process.env, MSYS_NO_PATHCONV: '1' } });
adb('shell', 'uiautomator', 'dump', '/sdcard/a11y.xml');
const xml = adb('exec-out', 'cat', '/sdcard/a11y.xml');
const density = Number(adb('shell', 'wm', 'density').match(/(\d+)\s*$/m)?.[1] ?? 160);
const minPx = Math.round(48 * density / 160);

// A tiny parser for the dump: every <node .../> or <node ...> with its attributes and nesting depth.
const nodes = [];
const stack = [];
for (const m of xml.matchAll(/<node\b([^>]*?)(\/?)>|<\/node>/g)) {
  if (m[0] === '</node>') { stack.pop(); continue; }
  const attrs = Object.fromEntries([...m[1].matchAll(/([\w-]+)="([^"]*)"/g)].map(a => [a[1], a[2]]));
  const node = { attrs, children: [], parent: stack.at(-1) };
  if (node.parent) node.parent.children.push(node);
  nodes.push(node);
  if (m[2] !== '/') stack.push(node);
}
const label = (n) => (n.attrs.text || n.attrs['content-desc'] || '').trim();
const firstLabel = (n) => label(n) || n.children.map(firstLabel).find(Boolean) || '';
const screenHeight = Math.max(...nodes.map(n => Number((n.attrs.bounds?.match(/\d+/g) ?? [0, 0, 0, 0])[3])));
const anyLabel = (n) => !!label(n) || n.children.some(anyLabel);
const ours = nodes.filter(n => (n.attrs.package ?? '').startsWith('com.cirava.app'));
const clickable = ours.filter(n => n.attrs.clickable === 'true' && n.attrs.enabled !== 'false');

const issues = [];
for (const n of clickable) {
  const [x1, y1, x2, y2] = (n.attrs.bounds.match(/\d+/g) ?? []).map(Number);
  const w = x2 - x1, h = y2 - y1;
  // Cut off by the bottom of the screen (a list scrolled part-way): judged when scrolled into view, not here.
  if (y2 >= screenHeight && h < minPx) continue;
  if (!anyLabel(n)) issues.push(`unlabelled control at ${n.attrs.bounds} (${n.attrs.class})`);
  const wDp = Math.round(w * 160 / density), hDp = Math.round(h * 160 / density);
  if (w > 0 && h > 0 && (wDp < 48 || hDp < 48)) issues.push(`small target ${wDp}x${hDp} dp "${firstLabel(n) || '?'}" at ${n.attrs.bounds}`);
}
console.log(`${screen}: ${clickable.length} controls, ${issues.length ? issues.length + ' issue(s)' : 'no issues'}`);
issues.forEach(i => console.log('  - ' + i));
process.exit(issues.length ? 1 : 0);
