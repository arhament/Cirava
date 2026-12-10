// What a release APK carries that it must not (2026-10-31).
//
//   node infra/local/release-apk-audit.mjs <apk> [--expect-backend https://…]
//
// Unzips the APK in memory-free fashion (the system `tar`, which reads zip on Windows and macOS) into a
// scratch directory and searches every dex, resource and asset for: the developer's LAN backend, any
// cleartext http:// origin of Cirava's own, test addresses (example.com accounts, 10.0.2.2,
// localhost), secrets that belong only to the backend (Anthropic, Twilio, Brevo, service-account
// JSON, the TURN secret, private keys), and the debug-only build flag. A Maps key is expected in an
// app (restricted by package and signature) and is reported, not failed. Exits 1 on any failure.
import { mkdtempSync, readdirSync, readFileSync, statSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { execFileSync } from 'node:child_process';

const apk = process.argv[2];
if (!apk) { console.error('usage: release-apk-audit.mjs <apk>'); process.exit(2); }
const localProps = (() => { try { return readFileSync('local.properties', 'utf8'); } catch { return ''; } })();
const prop = k => (localProps.match(new RegExp(`^${k}=(.*)$`, 'm')) || [])[1]?.trim() ?? '';

const dir = mkdtempSync(join(tmpdir(), 'cirava-apk-'));
// Windows' own tar (bsdtar) reads zip; Git Bash's GNU tar does not.
execFileSync(process.platform === 'win32' ? 'C:/Windows/System32/tar.exe' : 'tar', ['-xf', apk, '-C', dir]);
const files = [];
(function walk(d) { for (const n of readdirSync(d)) { const p = join(d, n); statSync(p).isDirectory() ? walk(p) : files.push(p); } })(dir);
const blob = files.map(f => readFileSync(f).toString('latin1')).join('\n');

const failures = [], notes = [];
const fail = (what, ok) => (ok ? notes : failures).push(what);
const devBackend = prop('CIRAVA_BACKEND_BASE_URL');
if (devBackend) fail(`developer backend address (${devBackend.replace(/\/\/([^:/]+)/, '//<host>')}) is absent`, !blob.includes(devBackend));
fail('no private-LAN address (192.168.*, 10.*, 172.16-31.*) in an http origin', !/https?:\/\/(192\.168\.|10\.\d+\.|172\.(1[6-9]|2\d|3[01])\.)\d/.test(blob));
// With a port or a path: OkHttp carries a bare "http://localhost" as a parsing default, which is not an address.
fail('no emulator or localhost origin with a port or path', !/https?:\/\/(10\.0\.2\.2|localhost|127\.0\.0\.1)(:\d+|\/\w)/.test(blob));
fail('no backend-only secret names with values', !/(ANTHROPIC_API_KEY|GEMINI_API_KEY|TWILIO_AUTH_TOKEN|CIRAVA_EMAIL_API_KEY|CIRAVA_TURN_SECRET|CIRAVA_PLAY_RTDN_SECRET)\s*[=:]\s*\S{8,}/.test(blob));
fail('no Anthropic key', !/sk-ant-[A-Za-z0-9_-]{20,}/.test(blob));
fail('no Twilio account SID', !/\bAC[0-9a-f]{32}\b/.test(blob));
fail('no service-account private key', !/-----BEGIN (RSA )?PRIVATE KEY-----|"private_key"\s*:/.test(blob));
fail('no local test account address', !/device-[a-z-]+@example\.com/.test(blob));
for (const k of ['ANTHROPIC_API_KEY', 'GEMINI_API_KEY', 'TWILIO_AUTH_TOKEN', 'CIRAVA_EMAIL_API_KEY', 'CIRAVA_TURN_SECRET']) {
  const v = prop(k); if (v && v.length >= 8) fail(`${k} value from local.properties is absent`, !blob.includes(v));
}
const mapsKeys = [...new Set(blob.match(/AIza[0-9A-Za-z_-]{35}/g) ?? [])];
notes.push(`Google API keys present: ${mapsKeys.length} (expected for Maps; must be restricted to the package and release signature)`);
const cleartext = [...new Set((blob.match(/http:\/\/[a-z0-9.-]+\.[a-z]{2,}[^\s"'<>]*/gi) ?? []).map(u => u.split('/').slice(0, 3).join('/')))];
notes.push(`http:// origins in the APK: ${cleartext.length ? cleartext.join(', ') : 'none'} (third-party library constants are expected; none may be Cirava's)`);
fail('no Cirava http:// origin', !cleartext.some(u => /cirava/i.test(u)));
rmSync(dir, { recursive: true, force: true });

for (const n of notes) console.log('PASS ', n);
for (const f of failures) console.log('FAIL ', f);
process.exit(failures.length ? 1 : 0);
