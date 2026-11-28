// Audits a built release APK before it goes anywhere (2026-11-24). Fails on anything not expected. The contents are
// searched in more depth by release-apk-audit.mjs; run both.
//
//   node infra/local/release-manifest-audit.mjs app/build/outputs/apk/release/app-release.apk
//
// Needs the Android SDK build tools (ANDROID_HOME, or D:/Android/Sdk). Checks: package, not debuggable, backup off,
// no cleartext, the exact permissions, exported components, 16 KB native libraries, the upload certificate, the
// production address present, and no development address, test endpoint or provider secret in the code.
import { execFileSync } from "node:child_process";
import { existsSync, readFileSync, readdirSync } from "node:fs";
import zlib from "node:zlib";
import path from "node:path";

const apk = process.argv[2];
if (!apk || !existsSync(apk)) { console.error("usage: audit-release-apk.mjs <app-release.apk>"); process.exit(2); }
const sdk = process.env.ANDROID_HOME ?? "D:/Android/Sdk";
const tools = path.join(sdk, "build-tools", readdirSync(path.join(sdk, "build-tools")).sort((a, b) => a.localeCompare(b, undefined, { numeric: true })).at(-1));
const aapt = (...a) => execFileSync(path.join(tools, process.platform === "win32" ? "aapt2.exe" : "aapt2"), ["dump", ...a, apk], { encoding: "utf8", maxBuffer: 1 << 28 });
let bad = 0;
const check = (name, ok, detail = "") => { if (!ok) bad++; console.log(`${ok ? "ok  " : "FAIL"}  ${name}${detail ? `: ${detail}` : ""}`); };

const PERMISSIONS = new Set([
  "ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION", "POST_NOTIFICATIONS", "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_LOCATION",
  "FOREGROUND_SERVICE_MICROPHONE", "FOREGROUND_SERVICE_CAMERA", "INTERNET", "RECORD_AUDIO", "CAMERA", "MODIFY_AUDIO_SETTINGS",
  "USE_FULL_SCREEN_INTENT", "RECEIVE_BOOT_COMPLETED",
  // Continuous sharing that restarts by itself after a reboot, only for a person who opted in (docs/adr/0054, 2026-11-28).
  // Needs Google Play's location permissions declaration before release.
  "ACCESS_BACKGROUND_LOCATION",
  // From libraries, none of them dangerous: Navigation SDK, biometrics (passkeys), Firebase, Play Billing.
  "BLUETOOTH", "BLUETOOTH_ADMIN", "ACCESS_NETWORK_STATE", "ACCESS_WIFI_STATE", "VIBRATE", "WAKE_LOCK", "USE_BIOMETRIC", "USE_FINGERPRINT",
]);
const OTHER = new Set(["com.google.android.providers.gsf.permission.READ_GSERVICES", "com.android.vending.BILLING", "com.google.android.c2dm.permission.RECEIVE"]);
const EXPORTED = new Set([
  "com.cirava.app.MainActivity", "com.google.firebase.iid.FirebaseInstanceIdReceiver",
  "com.google.android.gms.auth.api.signin.RevocationBoundService", "androidx.profileinstaller.ProfileInstallReceiver",
]);

const badging = aapt("badging");
check("package", /package: name='com\.cirava\.app' /.test(badging), badging.match(/versionCode='\d+' versionName='[^']+'/)?.[0]);
check("not debuggable", !badging.includes("application-debuggable"));
check("target API", Number(badging.match(/targetSdkVersion:'(\d+)'/)?.[1]) >= 36, badging.match(/targetSdkVersion:'\d+'/)?.[0]);
const perms = [...aapt("permissions").matchAll(/uses-permission(?:-sdk-23)?: name='([^']+)'/g)].map((m) => m[1]);
const extra = perms.filter((p) => !(p.startsWith("android.permission.") ? PERMISSIONS.has(p.slice(19)) : OTHER.has(p) || p.startsWith("com.cirava.app.")));
check("permissions", extra.length === 0, extra.length ? `not expected: ${extra.join(", ")}` : `${perms.length} as expected`);
const required = [...badging.matchAll(/uses-(?:implied-)?feature(?:-sdk-23)?: name='([^']+)'/g)].map((m) => m[1]).filter((f) => !/location|faketouch|touchscreen|screen/.test(f));
check("no phone is refused for lacking hardware", required.length === 0, required.join(", "));

const tree = execFileSync(path.join(tools, process.platform === "win32" ? "aapt2.exe" : "aapt2"), ["dump", "xmltree", "--file", "AndroidManifest.xml", apk], { encoding: "utf8", maxBuffer: 1 << 28 });
check("backup off", /allowBackup\([^)]*\)=false/.test(tree));
check("cleartext not allowed", !/usesCleartextTraffic\([^)]*\)=true/.test(tree));
const exported = [];
for (const block of tree.split(/\n(?=\s*E: (?:activity|service|receiver|provider|activity-alias) )/).slice(1)) {
  const head = block.split(/\n\s*E: /)[0];
  if (/exported\([^)]*\)=true/.test(head)) exported.push(head.match(/:name\([^)]*\)="([^"]+)"/)?.[1]);
}
check("exported components", exported.every((e) => EXPORTED.has(e)), exported.filter((e) => !EXPORTED.has(e)).join(", ") || `${exported.length} as expected`);

const buf = readFileSync(apk);
let e = buf.length - 22; while (buf.readUInt32LE(e) !== 0x06054b50) e--;
let p = buf.readUInt32LE(e + 16); let dex = ""; const so = [];
for (let i = 0, n = buf.readUInt16LE(e + 10); i < n; i++) {
  const method = buf.readUInt16LE(p + 10), size = buf.readUInt32LE(p + 20), nl = buf.readUInt16LE(p + 28), off = buf.readUInt32LE(p + 42);
  const name = buf.toString("utf8", p + 46, p + 46 + nl);
  const start = off + 30 + buf.readUInt16LE(off + 26) + buf.readUInt16LE(off + 28);
  const read = () => { const d = buf.subarray(start, start + size); return method === 8 ? zlib.inflateRawSync(d) : d; };
  if (/^classes\d*\.dex$/.test(name)) dex += read().toString("latin1");
  if (/^lib\/(arm64-v8a|x86_64)\/.*\.so$/.test(name)) {
    const d = read(); const ph = Number(d.readBigUInt64LE(32)), es = d.readUInt16LE(54); let min = Infinity;
    for (let k = 0; k < d.readUInt16LE(56); k++) if (d.readUInt32LE(ph + k * es) === 1) min = Math.min(min, Number(d.readBigUInt64LE(ph + k * es + 48)));
    if (min < 0x4000 || (method === 0 && start % 16384 !== 0)) so.push(name);
  }
  p += 46 + nl + buf.readUInt16LE(p + 30) + buf.readUInt16LE(p + 32);
}
check("16 KB page size, every 64-bit library", so.length === 0, so.join(", "));
check("talks to the production server", dex.includes("cirava.tail95a261.ts.net"));
for (const [what, re] of Object.entries({
  "a private network address": /\b(?:192\.168|10\.0\.2)\.\d/, "a test-only endpoint": /\/_local\//, "a development password": /cirava-local-only/,
  "a private key": /BEGIN (?:RSA |EC )?PRIVATE KEY/, "an email provider key": /xkeysib-/, "an AI provider key": /sk-ant-/, "a server-only host": /api\.(?:brevo|twilio|anthropic)\.com/,
})) check(`no ${what}`, !re.test(dex));
const certs = execFileSync("java", ["-jar", path.join(tools, "lib", "apksigner.jar"), "verify", "--print-certs", apk], { encoding: "utf8" });
check("signed with the upload key", certs.includes("86abc2573602ff39599997e4899dd8c2e57275ba66671f979dab0fcf40d8d279"));
console.log(bad ? `${bad} problem(s)` : "release audit passed");
process.exit(bad ? 1 : 0);
