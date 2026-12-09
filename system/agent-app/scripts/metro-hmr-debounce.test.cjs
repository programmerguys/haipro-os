const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const {applyHmrDebounce, debounceMs, patchMetroCopy, metroRoots, PATCHED} = require('./metro-hmr-debounce.cjs');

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

test('the HmrServer 50 ms batch becomes the configured delay; other delays are untouched', () => {
  const root = fakeMetro();
  assert.deepEqual(patchMetroCopy(root, 8), {root, version: '0.87.3', status: 'patched', ms: 8});
  const queue = queueOf(root);
  assert.equal(queue.default(() => {}, 50).delay, 8);
  assert.equal(queue.default(() => {}, 1000).delay, 1000);
});

test('re-applying wraps the original once (no stacked wrappers) and can change the delay', () => {
  const root = fakeMetro();
  patchMetroCopy(root, 8);
  const first = queueOf(root).default;
  patchMetroCopy(root, 5);
  const second = queueOf(root).default;
  assert.equal(second[PATCHED].original, first[PATCHED].original);
  assert.equal(second(() => {}, 50).delay, 5);
});

test('unknown Metro versions or a changed HmrServer are left alone', () => {
  const newer = fakeMetro({version: '0.88.0'});
  assert.equal(patchMetroCopy(newer, 8).reason, 'unsupported-version');
  assert.equal(queueOf(newer).default(() => {}, 50).delay, 50);
  const changed = fakeMetro({hmrSource: HMR_SOURCE.replace('50,', 'config.server.hmrDebounceMs,')});
  assert.equal(patchMetroCopy(changed, 8).reason, 'hmr-source-changed');
  assert.equal(queueOf(changed).default(() => {}, 50).delay, 50);
});

test('the installed Metro copies match the expected HmrServer shape and get patched', () => {
  const lines = [];
  const roots = metroRoots(appRoot);
  assert.ok(roots.length >= 1);
  const {ms, results} = applyHmrDebounce({appRoot, env: {}, log: line => lines.push(line)});
  assert.equal(ms, 8);
  assert.deepEqual(results.map(r => r.status), roots.map(() => 'patched'), JSON.stringify(results));
  assert.match(lines[0], /Metro HMR debounce 50ms -> 8ms/);
  // The copy Expo CLI's HmrServer loads (through @expo/metro) is among them.
  const expoMetro = path.dirname(require.resolve('metro/package.json', {paths: [path.dirname(require.resolve('@expo/metro/package.json', {paths: [appRoot]}))]}));
  const queue = require(path.join(expoMetro, 'src/lib/debounceAsyncQueue.js'));
  assert.equal(queue.default[PATCHED].ms, 8);
  // HAIPRO_HMR_DEBOUNCE_MS=50 restores Metro's stock delay.
  applyHmrDebounce({appRoot, env: {HAIPRO_HMR_DEBOUNCE_MS: '50'}, log: null});
  assert.equal(queue.default[PATCHED].ms, 50);
});

test('the wrapped queue still debounces: a burst of changes runs the handler once', async () => {
  const roots = metroRoots(appRoot);
  applyHmrDebounce({appRoot, env: {HAIPRO_HMR_DEBOUNCE_MS: '8'}, log: null});
  const queue = require(path.join(roots[0], 'src/lib/debounceAsyncQueue.js'));
  let runs = 0;
  const started = performance.now();
  const debounced = queue.default(async () => { runs += 1; }, 50);
  await Promise.all([debounced(), debounced(), debounced()]);
  assert.equal(runs, 1);
  assert.ok(performance.now() - started < 45, 'fires well before the stock 50 ms');
});
