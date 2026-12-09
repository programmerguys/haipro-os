// Android 17 (API 37) targetSdk gate for the Agent app and the System Assistant.
// targetSdk 37 turns on: the lock-free MessageQueue (reflection into its internals breaks), refusal of
// reflective writes to static final fields, System.load() only from read-only files, and the
// ACCESS_LOCAL_NETWORK runtime permission for LAN traffic. This test keeps the sources clean of those
// patterns and the targets / permission declarations where the PR put them.
import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync, readdirSync, statSync} from 'node:fs';
import {createRequire} from 'node:module';
import {join, relative} from 'node:path';
import {fileURLToPath} from 'node:url';

const ROOT = fileURLToPath(new URL('..', import.meta.url));
const require = createRequire(import.meta.url);

// Production sources of the two apps (tests and generated build output are excluded).
const SOURCE_ROOTS = [
  'system/agent-app/modules/taku-agent/android/src/main',
  'system/agent-app/modules/taku-home/android/src/main',
  'system/assistant/src',
  'system/assistant/broker',
];

function* sources(dir) {
  for (const name of readdirSync(dir)) {
    const path = join(dir, name);
    if (statSync(path).isDirectory()) yield* sources(path);
    else if (/\.(kt|java)$/.test(name)) yield path;
  }
}

const strip = (code) => code.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/.*$/gm, '');

const HAZARDS = [
  ['lock-free MessageQueue: reflection into MessageQueue internals', /MessageQueue[\s\S]{0,120}getDeclared(Field|Method)|\bmMessages\b/],
  ['static final reflection: modifiers/accessFlags tampering', /getDeclaredField\(\s*"(modifiers|accessFlags)"\s*\)/],
  ['static final reflection: Unsafe field writes', /\bsun\.misc\.Unsafe\b|\bjdk\.internal\.misc\.Unsafe\b/],
  ['static field written through reflection', /\.set(Int|Long|Boolean|Float|Double|Short|Byte|Char)?\(\s*null\s*,/],
  ['System.load() of a path (Android 17 requires read-only files; use loadLibrary from the APK)', /\bSystem\.load\(|Runtime\.getRuntime\(\)\.load\(/],
];

test('app sources avoid the patterns targetSdk 37 refuses', () => {
  const findings = [];
  for (const root of SOURCE_ROOTS) {
    for (const file of sources(join(ROOT, root))) {
      const code = strip(readFileSync(file, 'utf8'));
      for (const [label, pattern] of HAZARDS) if (pattern.test(code)) findings.push(`${relative(ROOT, file)}: ${label}`);
    }
  }
  assert.deepEqual(findings, []);
});

test('the hazard patterns catch what they are meant to catch', () => {
  const hit = (code) => HAZARDS.filter(([, pattern]) => pattern.test(strip(code))).map(([label]) => label.split(':')[0]);
  assert.deepEqual(hit('Field f = MessageQueue.class.getDeclaredField("mMessages");'), ['lock-free MessageQueue']);
  assert.deepEqual(hit('Field m = Field.class.getDeclaredField("modifiers");'), ['static final reflection']);
  assert.deepEqual(hit('field.set(null, value);'), ['static field written through reflection']);
  assert.deepEqual(hit('System.load(context.getFilesDir() + "/libx.so");'), ['System.load() of a path (Android 17 requires read-only files; use loadLibrary from the APK)']);
  assert.deepEqual(hit('System.loadLibrary("x"); // System.load("/data/x.so")'), []);
  assert.deepEqual(hit('constructor.setAccessible(true); constructor.newInstance(a);'), []);
});

test('Agent app targets API 37 by default with a 36 rollback, and declares ACCESS_LOCAL_NETWORK for debug only', () => {
  const plugin = require(join(ROOT, 'system/agent-app/plugins/withTakuBuildTools.js'))._test;
  assert.equal(plugin.DEFAULT_TARGET_SDK, '37');
  assert.equal(plugin.readTargetSdk(undefined), '37');
  assert.equal(plugin.readTargetSdk('36'), '36');
  const app = JSON.parse(readFileSync(join(ROOT, 'system/agent-app/app.json'), 'utf8')).expo;
  assert.ok(app.plugins.includes('./plugins/withTakuBuildTools'), 'the build-tools plugin applies the target');
  assert.ok(!(app.android.permissions ?? []).includes('android.permission.ACCESS_LOCAL_NETWORK'), 'release builds never talk to the LAN');
  assert.match(plugin.configureDebugManifest('<manifest>\n</manifest>'), /ACCESS_LOCAL_NETWORK/);
});

test('System Assistant targets API 37 and needs no local-network permission (loopback only)', () => {
  const manifest = readFileSync(join(ROOT, 'system/assistant/AndroidManifest.xml'), 'utf8');
  assert.match(manifest, /<uses-sdk android:minSdkVersion="36" android:targetSdkVersion="37"\/>/);
  const build = readFileSync(join(ROOT, 'system/assistant/build.sh'), 'utf8');
  assert.match(build, /TAKU_ASSISTANT_TARGET_SDK:-37/, 'build.sh keeps the 36 rollback switch');
  // Cleartext is allowed only to loopback, which Android 17 does not count as local network. A LAN host
  // here means the Assistant must also declare (and be granted) ACCESS_LOCAL_NETWORK.
  const config = readFileSync(join(ROOT, 'system/assistant/res/xml/panel_network_security.xml'), 'utf8');
  const domains = [...config.matchAll(/<domain[^>]*>([^<]+)<\/domain>/g)].map((m) => m[1].trim());
  assert.deepEqual(domains.filter((d) => !['127.0.0.1', 'localhost', '::1'].includes(d)), [],
    'a non-loopback host needs <uses-permission android:name="android.permission.ACCESS_LOCAL_NETWORK"/>');
});
