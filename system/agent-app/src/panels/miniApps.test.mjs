import test from 'node:test';
import assert from 'node:assert/strict';
import vm from 'node:vm';
import {readFileSync} from 'node:fs';
import {registerHooks} from 'node:module';

// The gateway is the only device I/O this module touches.
const runtime = {calls: [], replies: new Map()};
const access = "const runtime = globalThis[Symbol.for('taku.miniapps.test')];";
const mock = source => `data:text/javascript,${encodeURIComponent(`${access}\n${source}`)}`;
const mocks = new Map([
  ['../native/agent', mock(`export const callAgent = async (method, params) => {
    runtime.calls.push([method, params]);
    const reply = runtime.replies.get(params.operation);
    if (reply instanceof Error) throw reply;
    return reply ?? {};
  };`)],
]);
registerHooks({resolve(specifier, context, nextResolve) {
  if (mocks.has(specifier)) return {url: mocks.get(specifier), shortCircuit: true};
  if (specifier.startsWith('.') && !/\.[a-z]+$/.test(specifier)) return nextResolve(`${specifier}.ts`, context);
  return nextResolve(specifier, context);
}});
globalThis[Symbol.for('taku.miniapps.test')] = runtime;

const {
  BRIDGE_SHIM, MINIAPP_OPERATIONS, bridgeGatewayParams, isMiniAppSlug, isStorageKey, listMiniApps, parseBridgeRequest,
  parseMiniAppList, readMiniApp, wrapMiniAppHtml,
} = await import('./miniApps.ts');

test('slug and key rules match the task service', () => {
  for (const slug of ['focus-timer', 'ab', 'a1', 'x'.repeat(28)]) assert.ok(isMiniAppSlug(slug), slug);
  for (const slug of ['a', 'A-b', '1ab', 'ab-', 'a--b', 'a_b', '../x', 'x'.repeat(29), 7, null]) assert.ok(!isMiniAppSlug(slug), String(slug));
  for (const key of ['k', 'pref:theme', 'a.b_c-d', 'k'.repeat(128)]) assert.ok(isStorageKey(key), key);
  for (const key of ['', 'a b', 'a/b', 'k'.repeat(129), '中', 1]) assert.ok(!isStorageKey(key), String(key));
});

test('the GUI operations are exactly the reads and per-app storage', () => {
  assert.deepEqual([...MINIAPP_OPERATIONS].sort(), ['list', 'read', 'storage/delete', 'storage/get', 'storage/list', 'storage/set']);
  // Kept in step with the gateway's allowlist (AgentGatewayProtocol.MINIAPP_OPERATIONS).
  const kotlin = readFileSync(new URL('../../../assistant/src/org/agentos/assistant/AgentGatewayProtocol.kt', import.meta.url), 'utf8');
  const declared = /MINIAPP_OPERATIONS: Set<String> = java\.util\.Set\.of\(([^)]*)\)/.exec(kotlin)?.[1] ?? '';
  assert.deepEqual([...declared.matchAll(/"([^"]+)"/g)].map(m => m[1]).sort(), [...MINIAPP_OPERATIONS].sort());
});

test('list drops archived and malformed rows and sorts newest first', async () => {
  runtime.calls.length = 0;
  runtime.replies.set('list', {apps: [
    {slug: 'old-app', title: 'Old', version: 1, updatedAt: 10},
    {slug: 'new-app', title: 'New', subtitle: 'Fresh', version: 3, updatedAt: 30},
    {slug: 'gone', title: 'Gone', archived: true, updatedAt: 40},
    {slug: 'Bad Slug', title: 'x'},
    'junk',
  ]});
  const apps = await listMiniApps();
  assert.deepEqual(apps.map(app => app.slug), ['new-app', 'old-app']);
  assert.equal(apps[0].subtitle, 'Fresh');
  assert.deepEqual(runtime.calls, [['miniapps', {operation: 'list', args: {}}]]);
  assert.deepEqual(parseMiniAppList(null), []);
  assert.equal(parseMiniAppList({apps: [{slug: 'untitled'}]})[0].title, 'untitled');
});

test('read validates the slug locally and the reply shape', async () => {
  runtime.calls.length = 0;
  await assert.rejects(readMiniApp('../etc'), /MINIAPP_SLUG_INVALID/);
  assert.equal(runtime.calls.length, 0, 'an invalid slug never reaches the gateway');
  runtime.replies.set('read', {app: {slug: 'focus-timer', title: 'Focus', version: 2}, version: 2, html: '<p>hi</p>'});
  const document = await readMiniApp('focus-timer');
  assert.equal(document.html, '<p>hi</p>');
  assert.deepEqual(runtime.calls[0], ['miniapps', {operation: 'read', args: {slug: 'focus-timer'}}]);
  runtime.replies.set('read', {app: {slug: 'focus-timer'}});
  await assert.rejects(readMiniApp('focus-timer'), /MINIAPP_READ_INVALID/);
});

test('bridge requests: exact fields per method, never a slug or an action', () => {
  assert.deepEqual(parseBridgeRequest('{"id":1,"method":"get","key":"log"}'), {id: 1, method: 'get', key: 'log'});
  assert.deepEqual(parseBridgeRequest('{"id":2,"method":"set","key":"log","value":"[]"}'), {id: 2, method: 'set', key: 'log', value: '[]'});
  assert.deepEqual(parseBridgeRequest('{"id":3,"method":"list"}'), {id: 3, method: 'list'});
  assert.deepEqual(parseBridgeRequest('{"id":4,"method":"list","prefix":"pref:"}'), {id: 4, method: 'list', prefix: 'pref:'});
  const cases = [
    ['not json', 'BRIDGE_REQUEST_INVALID'],
    ['{"method":"get","key":"k"}', 'BRIDGE_REQUEST_INVALID'],
    ['{"id":0,"method":"get","key":"k"}', 'BRIDGE_REQUEST_INVALID'],
    ['{"id":1.5,"method":"get","key":"k"}', 'BRIDGE_REQUEST_INVALID'],
    ['{"id":1,"method":"publish","html":"x"}', 'BRIDGE_METHOD_UNSUPPORTED'],
    ['{"id":1,"method":"read"}', 'BRIDGE_METHOD_UNSUPPORTED'],
    ['{"id":1,"method":"get","key":"k","slug":"other-app"}', 'UNSUPPORTED_PARAMETER'],
    ['{"id":1,"method":"get","key":"k","operation":"publish"}', 'UNSUPPORTED_PARAMETER'],
    ['{"id":1,"method":"get","key":"k","value":"v"}', 'UNSUPPORTED_PARAMETER'],
    ['{"id":1,"method":"get","key":"a b"}', 'MINIAPP_STORAGE_KEY_INVALID'],
    ['{"id":1,"method":"delete"}', 'MINIAPP_STORAGE_KEY_INVALID'],
    ['{"id":1,"method":"set","key":"k","value":5}', 'MINIAPP_STORAGE_VALUE_INVALID'],
    ['{"id":1,"method":"list","prefix":"a/b"}', 'MINIAPP_STORAGE_KEY_INVALID'],
  ];
  for (const [message, code] of cases) assert.throws(() => parseBridgeRequest(message), new RegExp(code), message);
});

test('a bridge request becomes a storage call bound to the host slug', () => {
  assert.deepEqual(bridgeGatewayParams('focus-timer', {id: 1, method: 'set', key: 'log', value: '[]'}),
    {operation: 'storage/set', args: {slug: 'focus-timer', key: 'log', value: '[]'}});
  assert.deepEqual(bridgeGatewayParams('focus-timer', {id: 2, method: 'list'}), {operation: 'storage/list', args: {slug: 'focus-timer'}});
  assert.throws(() => bridgeGatewayParams('Bad', {id: 1, method: 'list'}), /MINIAPP_SLUG_INVALID/);
});

test('the shim goes first without displacing the doctype', () => {
  const doc = '<!doctype html><html lang="en"><head><title>x</title></head><body>hi</body></html>';
  const wrapped = wrapMiniAppHtml(doc);
  assert.ok(wrapped.startsWith('<!doctype html><html lang="en"><head><script>'));
  assert.ok(wrapped.endsWith('<title>x</title></head><body>hi</body></html>'));
  assert.ok(wrapMiniAppHtml('<html><body>x</body></html>').startsWith('<html><head><script>'));
  assert.ok(wrapMiniAppHtml('<p>fragment</p>').startsWith('<script>'));
  assert.ok(wrapMiniAppHtml('<HEAD data-x="1"><p>').startsWith('<HEAD data-x="1"><script>'));
});

/** Runs the shim in a bare context with a fake native host that answers like the gateway would. */
function sandbox({answer, reply = true, timers = {setTimeout, clearTimeout}} = {}) {
  const sent = [];
  const store = new Map();
  const window = {};
  const context = vm.createContext({window, JSON, Object, Promise, Error, String, ...timers});
  window.__haiproNative = {postMessage(message) {
    sent.push(message);
    if (!reply) return;
    const request = parseBridgeRequest(message);
    const {operation, args} = bridgeGatewayParams('focus-timer', request);
    let result;
    if (answer) result = answer(operation, args);
    else if (operation === 'storage/set') { store.set(args.key, args.value); result = {ok: true, result: {key: args.key}}; }
    else if (operation === 'storage/get') result = {ok: true, result: store.has(args.key) ? {found: true, value: store.get(args.key)} : {found: false, value: null}};
    else if (operation === 'storage/delete') result = {ok: true, result: {deleted: store.delete(args.key)}};
    else result = {ok: true, result: {keys: [...store.keys()].filter(k => k.startsWith(args.prefix ?? '')).map(key => ({key}))}};
    queueMicrotask(() => window.__haiproBridgeReply(JSON.stringify({id: request.id, ...result})));
  }};
  vm.runInContext(BRIDGE_SHIM, context);
  return {window, sent, store};
}

test('haipro.storage round-trips JSON values through the bridge', async () => {
  const {window, sent} = sandbox();
  assert.equal(window.__haiproNative, undefined, 'the native handle is removed from the page');
  assert.ok(Object.isFrozen(window.haipro) && Object.isFrozen(window.haipro.storage));
  const storage = window.haipro.storage;
  assert.equal(await storage.get('settings'), null);
  await storage.set('settings', {minutes: 25});
  await storage.set('pref:theme', 'mono');
  assert.deepEqual(await storage.get('settings'), {minutes: 25});
  assert.equal(await storage.get('pref:theme'), 'mono');
  assert.deepEqual(await storage.list('pref:'), ['pref:theme']);
  assert.equal(await storage.delete('pref:theme'), true);
  assert.equal(await storage.delete('pref:theme'), false);
  for (const message of sent) assert.ok(!('slug' in JSON.parse(message)), 'the page never names a slug');
  // The page cannot replace the API or the reply hook.
  assert.throws(() => { window.haipro = null; }, TypeError);
  assert.throws(() => { window.__haiproBridgeReply = null; }, TypeError);
  assert.ok(window.haipro && typeof window.__haiproBridgeReply === 'function');
});

test('errors from the task service reject with their code', async () => {
  const {window} = sandbox({answer: () => ({ok: false, code: 'MINIAPP_STORAGE_FULL'})});
  await assert.rejects(window.haipro.storage.set('k', 'v'), error => error.code === 'MINIAPP_STORAGE_FULL');
  const cyclic = {};
  cyclic.self = cyclic;
  await assert.rejects(window.haipro.storage.set('k', cyclic), TypeError);
});

test('a reply that never comes times out', async () => {
  const delays = [];
  // The 10 s timer fires at once here; its delay is recorded instead of waited for.
  const {window} = sandbox({reply: false, timers: {setTimeout: (fn, ms) => { delays.push(ms); return setTimeout(fn, 0); }, clearTimeout}});
  await assert.rejects(window.haipro.storage.get('k'), error => error.code === 'BRIDGE_TIMEOUT');
  assert.deepEqual(delays, [10_000]);
});

test('the shim does nothing without the native host', () => {
  const window = {};
  vm.runInContext(BRIDGE_SHIM, vm.createContext({window, JSON, Object, Promise, Error, String, setTimeout, clearTimeout}));
  assert.equal(window.haipro, undefined);
});

test('the bundled focus timer uses only haipro.storage and passes the publish checks', () => {
  const html = readFileSync(new URL('../../../../flavors/haipro/miniapps/focus-timer.html', import.meta.url), 'utf8');
  assert.ok(html.includes('haipro.storage'));
  assert.ok(new TextEncoder().encode(html).length <= 256 * 1024);
  for (const forbidden of ['<iframe', '<frame', '<object', '<embed', '<base', 'http://', 'http-equiv', 'localStorage', 'document.cookie', 'fetch(', 'XMLHttpRequest'])
    assert.ok(!html.toLowerCase().includes(forbidden.toLowerCase()), forbidden);
});
