import assert from 'node:assert/strict';
import {existsSync, readFileSync} from 'node:fs';
import {dirname, join, resolve} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {createHomeBridge, createMockHomeBridge} from './homeBridgeContract.ts';

// No -1 page: Taku is the standalone Agent (the conversation Activity), and any live desktop opens it with
// liveKit.openAgent() → HomeBridge.openAgent() → TakuHomeBridge.openAgent (LiveHomeBridgeModule.kt → StandaloneAgent).
const here = dirname(fileURLToPath(import.meta.url));
const app = resolve(here, '..', '..');
const read = file => readFileSync(join(here, file), 'utf8');
const kit = read('liveKit.ts');
const root = read('LiveHomeRoot.tsx');
const homeModule = readFileSync(join(app, 'modules/taku-home/android/src/main/java/org/agentos/agent/home/livehome/LiveHomeBridgeModule.kt'), 'utf8');

test('HomeBridge.openAgent asks the native module, records it in the mock and degrades on old APKs', async () => {
  const mock = createMockHomeBridge();
  assert.deepEqual(await mock.openAgent(), {ok: true});
  assert.deepEqual(mock.calls, ['openAgent']);
  let opened = 0;
  const current = createHomeBridge({openAgent: () => { opened++; return JSON.stringify({ok: true}); }});
  assert.deepEqual(await current.openAgent(), {ok: true});
  assert.equal(opened, 1);
  assert.deepEqual(await createHomeBridge({}).openAgent(), {ok: false, error: 'UNSUPPORTED'});
  assert.deepEqual(await createHomeBridge({openAgent: () => JSON.stringify({ok: false, error: 'LAUNCH_FAILED'})}).openAgent(),
    {ok: false, error: 'LAUNCH_FAILED'});
  const throwing = await createHomeBridge({openAgent: () => { throw new Error('gone'); }}).openAgent();
  assert.equal(throwing.ok, false);
});

test('liveKit.openAgent is in the base bundle, so a hot-cut file on a full-screen desktop can always reach Taku', () => {
  assert.match(kit, /export function openAgent\(\): Promise<HomeResult> \{\n {2}return home\.openAgent\(\);\n\}/);
  // LiveHomeRoot imports liveKit as a whole: every export, openAgent included, links on the phone.
  assert.match(root, /^import '\.\/liveKit';$/m);
  // Works next to the full-screen switch: hiding Home's AI entry never takes the way to the Agent away.
  assert.match(kit, /export function setChromeHidden\(hidden: boolean\): Promise<HomeResult>/);
});

test('the native module answers openAgent with the standalone Agent', () => {
  const functions = [...homeModule.matchAll(/(?:Async)?Function\("(\w+)"\)/g)].map(m => m[1]);
  assert.ok(functions.includes('openAgent'));
  assert.match(homeModule, /Function\("openAgent"\) \{\n {6}if \(StandaloneAgent\.open\(context, StandaloneAgent\.SOURCE_LIVE_DESKTOP\)\) ok\(\) else error\("LAUNCH_FAILED"\)/);
});

test('the -1 page is gone from the app: no root, no registration', () => {
  assert.equal(existsSync(join(app, 'src', 'minusone')), false);
  const index = readFileSync(join(app, 'index.ts'), 'utf8');
  assert.doesNotMatch(index, /MinusOne/);
});
