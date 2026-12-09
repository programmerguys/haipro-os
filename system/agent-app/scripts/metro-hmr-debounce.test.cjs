'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const {
  applyHmrDebounce,
  createAdaptiveDebounceAsyncQueue,
  debounceMs,
  patchMetroCopy,
  metroRoots,
  PATCHED,
} = require('./metro-hmr-debounce.cjs');

const appRoot = path.resolve(__dirname, '..');
// The exact shape of metro 0.87's HmrServer call site.
const HMR_SOURCE = `var _debounceAsyncQueue = _interopRequireDefault(
  require("./lib/debounceAsyncQueue"),
);
      const debounceCallHandleFileChange = (0, _debounceAsyncQueue.default)(
        async () => {
          await this._handleFileChange(
            (0, _nullthrows.default)(clientGroup),
            {
              isInitialUpdate: false,
            },
            latestChangeEvent,
          );
        },
        50,
      );
`;

function fakeMetro({version = '0.87.3', hmrSource = HMR_SOURCE} = {}) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'haipro-metro-'));
  fs.mkdirSync(path.join(root, 'src/lib'), {recursive: true});
  fs.writeFileSync(path.join(root, 'package.json'), JSON.stringify({name: 'metro', version}));
  fs.writeFileSync(path.join(root, 'src/HmrServer.js'), hmrSource);
  fs.writeFileSync(path.join(root, 'src/lib/debounceAsyncQueue.js'),
    '"use strict";\nexports.default = function debounceAsyncQueue(fn, delay) { return {fn, delay}; };\n');
  return root;
}
const queueOf = root => require(path.join(root, 'src/lib/debounceAsyncQueue.js'));

test('HAIPRO_HMR_DEBOUNCE_MS defaults to 8 ms and is clamped to Metro\'s 0..50 ms', () => {
  assert.equal(debounceMs({}), 8);
  assert.equal(debounceMs({HAIPRO_HMR_DEBOUNCE_MS: ''}), 8);
  // Whitespace-only is unset too (Number('  ') === 0 would silently disable the debounce).
  assert.equal(debounceMs({HAIPRO_HMR_DEBOUNCE_MS: ' '}), 8);
  assert.equal(debounceMs({HAIPRO_HMR_DEBOUNCE_MS: ' \t\n'}), 8);
  assert.equal(debounceMs({HAIPRO_HMR_DEBOUNCE_MS: ' 5 '}), 5);
  assert.equal(debounceMs({HAIPRO_HMR_DEBOUNCE_MS: '5'}), 5);
  assert.equal(debounceMs({HAIPRO_HMR_DEBOUNCE_MS: '10'}), 10);
  assert.equal(debounceMs({HAIPRO_HMR_DEBOUNCE_MS: '50'}), 50);
  assert.equal(debounceMs({HAIPRO_HMR_DEBOUNCE_MS: '500'}), 50);
  assert.equal(debounceMs({HAIPRO_HMR_DEBOUNCE_MS: '-3'}), 0);
  assert.equal(debounceMs({HAIPRO_HMR_DEBOUNCE_MS: 'fast'}), 8);
});

test('the HmrServer 50 ms batch uses adaptive debounce when < 50 ms; other delays and 50 ms stock are untouched', () => {
  const root = fakeMetro();
  assert.deepEqual(patchMetroCopy(root, 8), {root, version: '0.87.3', status: 'patched', ms: 8, adaptive: true});
  const queue = queueOf(root);
  assert.equal(typeof queue.default(() => {}, 50), 'function');
  assert.equal(queue.default(() => {}, 1000).delay, 1000);

  // Restoring 50 ms delegates directly to Metro's original queue.
  assert.deepEqual(patchMetroCopy(root, 50), {root, version: '0.87.3', status: 'patched', ms: 50, adaptive: false});
  assert.equal(queue.default(() => {}, 50).delay, 50);
});

test('re-applying wraps the original once (no stacked wrappers) and can change the delay', () => {
  const root = fakeMetro();
  patchMetroCopy(root, 8);
  const first = queueOf(root).default;
  patchMetroCopy(root, 5);
  const second = queueOf(root).default;
  assert.equal(second[PATCHED].original, first[PATCHED].original);
  assert.equal(second[PATCHED].ms, 5);
  assert.equal(second[PATCHED].adaptive, true);
});

test('unknown Metro versions or a changed HmrServer are left alone', () => {
  const newer = fakeMetro({version: '0.88.0'});
  assert.equal(patchMetroCopy(newer, 8).reason, 'unsupported-version');
  assert.equal(queueOf(newer).default(() => {}, 50).delay, 50);
  const changed = fakeMetro({hmrSource: HMR_SOURCE.replace('50,', 'config.server.hmrDebounceMs,')});
  assert.equal(patchMetroCopy(changed, 8).reason, 'hmr-source-changed');
  assert.equal(queueOf(changed).default(() => {}, 50).delay, 50);
});

test('adaptive debounce flushes isolated single-file saves immediately (0 ms wait)', async () => {
  let runs = 0;
  let clock = 1000;
  const debounced = createAdaptiveDebounceAsyncQueue(
    async () => { runs += 1; return runs; },
    8,
    {burstWindowMs: 50, now: () => clock},
  );

  const started = performance.now();
  const res1 = await debounced();
  const elapsed1 = performance.now() - started;
  assert.equal(res1, 1);
  assert.equal(runs, 1);
  assert.ok(elapsed1 < 5, `expected immediate 0ms flush, got ${elapsed1.toFixed(2)}ms`);

  // After the burst window quiets down, the next single-file save also flushes immediately.
  clock += 100;
  const started2 = performance.now();
  const res2 = await debounced();
  const elapsed2 = performance.now() - started2;
  assert.equal(res2, 2);
  assert.equal(runs, 2);
  assert.ok(elapsed2 < 5, `expected immediate 0ms flush after quiet period, got ${elapsed2.toFixed(2)}ms`);
});

test('adaptive debounce coalesces multi-file bursts within the burst window using the 8 ms batch delay', async () => {
  let runs = 0;
  let clock = 1000;
  const debounced = createAdaptiveDebounceAsyncQueue(
    async () => { runs += 1; return runs; },
    8,
    {burstWindowMs: 50, now: () => clock},
  );

  // First file in a git-checkout burst flushes immediately.
  await debounced();
  assert.equal(runs, 1);

  // Rapid follow-up files arrive within burstWindowMs -> coalesced into a single 8 ms batch.
  clock += 2;
  const p2 = debounced();
  clock += 2;
  const p3 = debounced();
  clock += 2;
  const p4 = debounced();
  const burstStarted = performance.now();
  const results = await Promise.all([p2, p3, p4]);
  const burstElapsed = performance.now() - burstStarted;

  assert.equal(runs, 2, 'three rapid follow-up events coalesce into one batch');
  assert.deepEqual(results, [2, 2, 2]);
  assert.ok(burstElapsed >= 6 && burstElapsed < 45, `expected ~8ms burst batch, got ${burstElapsed.toFixed(2)}ms`);
});

test('the installed Metro copies match the expected HmrServer shape and get patched', () => {
  const lines = [];
  const roots = metroRoots(appRoot);
  assert.ok(roots.length >= 1);
  const {ms, results} = applyHmrDebounce({appRoot, env: {}, log: line => lines.push(line)});
  assert.equal(ms, 8);
  assert.deepEqual(results.map(r => r.status), roots.map(() => 'patched'), JSON.stringify(results));
  assert.match(lines[0], /Metro HMR debounce 50ms -> adaptive 0ms \/ burst 8ms/);
  // The copy Expo CLI's HmrServer loads (through @expo/metro) is among them.
  const expoMetro = path.dirname(require.resolve('metro/package.json', {paths: [path.dirname(require.resolve('@expo/metro/package.json', {paths: [appRoot]}))]}));
  const queue = require(path.join(expoMetro, 'src/lib/debounceAsyncQueue.js'));
  assert.equal(queue.default[PATCHED].ms, 8);
  assert.equal(queue.default[PATCHED].adaptive, true);
  // HAIPRO_HMR_DEBOUNCE_MS=50 restores Metro's stock delay.
  applyHmrDebounce({appRoot, env: {HAIPRO_HMR_DEBOUNCE_MS: '50'}, log: null});
  assert.equal(queue.default[PATCHED].ms, 50);
  assert.equal(queue.default[PATCHED].adaptive, false);
});

test('the wrapped queue handles concurrent bursts on real Metro copy', async () => {
  const roots = metroRoots(appRoot);
  applyHmrDebounce({appRoot, env: {HAIPRO_HMR_DEBOUNCE_MS: '8'}, log: null});
  const queue = require(path.join(roots[0], 'src/lib/debounceAsyncQueue.js'));
  let runs = 0;
  const started = performance.now();
  const debounced = queue.default(async () => { runs += 1; }, 50);
  // Leading event runs immediately; concurrent followers coalesce into 1 batched run (2 total, not 4).
  await Promise.all([debounced(), debounced(), debounced(), debounced()]);
  assert.equal(runs, 2);
  assert.ok(performance.now() - started < 45, 'finishes well before the stock 50 ms');
});
