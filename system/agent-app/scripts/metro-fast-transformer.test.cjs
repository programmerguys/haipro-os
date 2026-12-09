const assert = require('node:assert/strict');
const {Buffer} = require('node:buffer');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');

process.env.HAIPRO_FAST_TRANSFORM_STATS = '0';
delete process.env.HAIPRO_FAST_TRANSFORM;
delete process.env.HAIPRO_FAST_TRANSFORM_DIRS;

const fast = require('./metro-fast-transformer.cjs');

const appRoot = path.resolve(__dirname, '..');
const resolveApp = id => require.resolve(id, {paths: [appRoot]});
const generate = require(resolveApp('@babel/generator')).default;
const upstream = require(fast.UPSTREAM_PATH);
const {functionMapBabelPlugin} = require(require.resolve('metro-source-map', {paths: [path.dirname(resolveApp('@expo/metro/package.json'))]}));
const {importLocationsPlugin} = require(resolveApp('metro/private/ModuleGraph/worker/importLocationsPlugin'));

const devOptions = (overrides = {}) => ({
  dev: true, hot: true, minify: false, platform: 'android', projectRoot: appRoot, type: 'module',
  experimentalImportSupport: true, inlineRequires: false, nonInlinedRequires: [], enableBabelRCLookup: true,
  globalPrefix: '', publicPath: '/assets', customTransformOptions: {engine: 'hermes', routerRoot: 'src/app', baseUrl: ''},
  ...overrides,
});
const appFile = name => path.join(appRoot, 'src', '__fast_transformer_fixture__', name);
const args = (name, src, options = devOptions()) => ({
  filename: appFile(name), src, options, plugins: [functionMapBabelPlugin, importLocationsPlugin],
});

const COMPONENT = `import {useState} from 'react';
import {Text, View} from 'react-native';
import type {ReactNode} from 'react';

type Props = {title: string; children?: ReactNode};

export default function Card({title, children}: Props) {
  const [open, setOpen] = useState<boolean>(false);
  const rows = [1, 2, 3].map(n => <Text key={n}>{title}:{n}</Text>);
  return <View onTouchEnd={() => setOpen(!open)}>{open ? rows : children}</View>;
}
`;

/** Run `transform` with a spy on the stock Babel transformer; returns [result, babelCalls]. */
function withBabelSpy(fn, {callThrough = true} = {}) {
  const original = upstream.transform;
  const calls = [];
  upstream.transform = input => {
    calls.push(input.filename);
    return callThrough ? original(input) : {ast: null, metadata: {stub: true}};
  };
  try {
    return [fn(), calls];
  } finally {
    upstream.transform = original;
  }
}

test.beforeEach(() => fast.resetForTests());

test('first-party .tsx takes the Rust track with React Refresh registrations and Metro metadata', () => {
  const [result, babelCalls] = withBabelSpy(() => fast.transform(args('Card.tsx', COMPONENT)));
  assert.deepEqual(babelCalls, []);
  assert.equal(fast.stats.rust, 1);
  const code = generate(result.ast).code;
  assert.match(code, /\$RefreshReg\$\(_c, "Card"\)/);
  assert.match(code, /\$RefreshSig\$\(\)/);
  assert.match(code, /from "react\/jsx-dev-runtime"/);
  assert.doesNotMatch(code, /\btype Props\b|: Props|<boolean>/, 'TypeScript is stripped');
  assert.doesNotMatch(code, /\b(?:const|let)\s/, 'block scoping is lowered as on the Babel track');
  assert.ok(result.metadata.metro.functionMap.names.includes('Card'));
  assert.equal(result.metadata.hasCjsExports, false);
  // Locations point at the original source: `useState` is on line 8 of the input.
  let useStateLine = null;
  require(resolveApp('@babel/traverse')).default(result.ast, {
    noScope: true,
    Identifier(p) { if (p.node.name === 'useState' && p.parent.type === 'CallExpression') useStateLine = p.node.loc.start.line; },
  });
  assert.equal(useStateLine, 8);
  // Import locations line up with the AST Metro will collect dependencies from.
  assert.equal(result.metadata.metro.unstable_importDeclarationLocs.size, 3); // react, react-native, react/jsx-dev-runtime
});

test('Rust-track output keeps per-iteration bindings for loop closures (block scoping lowered)', () => {
  const src = 'var fns = [];\nfor (let i = 0; i < 3; i++) { fns.push(() => i); }\nconst x: number = 1;\n{ const x = 2; fns.push(() => x); }\nglobalThis.__fastResult = [...fns.map(f => f()), x];\n';
  const result = fast.transformWithRust(args('loop.ts', src), 'ts');
  const code = generate(result.ast).code;
  assert.doesNotMatch(code, /\b(?:const|let)\s/);
  new Function(code)();
  assert.deepEqual(globalThis.__fastResult, [0, 1, 2, 2, 1]);
  delete globalThis.__fastResult;
});

test('TypeScript class fields match @babel/plugin-transform-typescript 7', () => {
  const src = 'class A { y: number; z = 3; #p = 1; get p() { return this.#p; } }\nclass B extends A { constructor(private w: number) { super(); } }\nglobalThis.__fields = [Object.keys(new A()), Object.keys(new B(4)), new B(4).w];\n';
  const code = generate(fast.transformWithRust(args('fields.ts', src), 'ts').ast).code;
  new Function(code)();
  assert.deepEqual(globalThis.__fields, [['z'], ['z', 'w'], 4]);
  delete globalThis.__fields;
});

test('features only Babel plugins handle route to the stock Babel transformer', () => {
  const cases = [
    ['flow', '// @flow\nexport const a = 1;'],
    ['worklet', "export function f() {\n  'worklet';\n  return 1;\n}"],
    ['reanimated', "import {useSharedValue} from 'react-native-reanimated';\nexport const v = () => useSharedValue(0);"],
    ['reanimated', 'export const s = (x: number) => withTiming(x);'],
    ['reanimated', 'export const g = Gesture.Pan().onUpdate(() => {});'],
    ['define-inline', 'export const os = process.env.EXPO_OS;'],
    ['import-meta', 'export const u = import.meta.url;'],
    ['directive', "'use dom';\nexport default function A() { return null; }"],
    ['codegen', "import {TurboModuleRegistry} from 'react-native';\nexport default TurboModuleRegistry.get('X');"],
    ['decorator', '@sealed\nclass A {}'],
    ['class-static-block', 'class A { static { init(); } }'],
    ['async-generator', 'export async function* g() { yield 1; }'],
    ['async-arrow-rest', 'export const f = async (...rest) => rest;'],
    ['deep-rn-import', "import x from 'react-native/Libraries/Core/Devtools/x';"],
    ['router-server-export', 'export async function loader() { return null; }'],
    ['ts-special', 'class A { declare q: string; }'],
    ['ts-special', 'const enum E { A }'],
    ['jsx-pragma', '/** @jsxImportSource @emotion/react */\nexport const a = 1;'],
  ];
  for (const [reason, src] of cases) {
    assert.deepEqual(fast.routeFile(args('feature.tsx', src)), {track: 'babel', reason}, src);
  }
});

test('// @flow, worklets and node_modules fall back to Babel end to end', () => {
  const flow = '// @flow\nexport function add(a, b) { return a + b; }\n';
  const worklet = "export function spin(x) {\n  'worklet';\n  return x * 2;\n}\n";
  const [, babelCalls] = withBabelSpy(() => {
    fast.transform(args('flowed.js', flow));
    fast.transform(args('anim.ts', worklet));
    fast.transform({...args('x.tsx', COMPONENT), filename: path.join(appRoot, 'node_modules', 'some-lib', 'x.tsx')});
  }, {callThrough: false}); // the worklets plugin reads fixtures from disk; routing is what is under test
  assert.equal(babelCalls.length, 3);
  assert.equal(fast.stats.rust, 0);
  assert.deepEqual({...fast.stats.reasons}, {flow: 1, worklet: 1, node_modules: 1});
});

test('production, web, scripts, CommonJS mode and files outside app sources stay on Babel', () => {
  const route = (name, options) => fast.routeFile(args(name, COMPONENT, options)).reason;
  assert.equal(route('a.tsx', devOptions({dev: false})), 'production');
  assert.equal(route('a.tsx', devOptions({platform: 'web'})), 'non-native-target');
  assert.equal(route('a.tsx', devOptions({customTransformOptions: {environment: 'node'}})), 'non-native-target');
  assert.equal(route('a.tsx', devOptions({type: 'script'})), 'script');
  assert.equal(route('a.tsx', devOptions({experimentalImportSupport: false})), 'commonjs-required');
  assert.equal(route('a.tsx', devOptions({customTransformOptions: {reactCompiler: 'true'}})), 'custom-transform');
  assert.equal(route('a.json'), 'extension');
  assert.equal(route('types.d.ts'), 'extension');
  assert.equal(fast.routeFile({...args('a.tsx', COMPONENT), filename: path.join(appRoot, 'index.ts')}).reason, 'outside-app-source');
  assert.equal(fast.routeFile({...args('a.tsx', COMPONENT), filename: path.join(appRoot, '..', 'assistant', 'design-system', 'tokens.ts')}).reason, 'outside-app-source');
});

test('HAIPRO_FAST_TRANSFORM=0 forces pure Babel and changes the transform cache key', () => {
  const onKey = fast.getCacheKey({projectRoot: appRoot});
  process.env.HAIPRO_FAST_TRANSFORM = '0';
  try {
    assert.deepEqual(fast.routeFile(args('Card.tsx', COMPONENT)), {track: 'babel', reason: 'disabled'});
    const [, babelCalls] = withBabelSpy(() => fast.transform(args('Card.tsx', COMPONENT)));
    assert.equal(babelCalls.length, 1);
    assert.notEqual(fast.getCacheKey({projectRoot: appRoot}), onKey);
  } finally {
    delete process.env.HAIPRO_FAST_TRANSFORM;
  }
  assert.equal(fast.getCacheKey({projectRoot: appRoot}), onKey);
});

test('any Rust-track exception falls back to Babel silently', () => {
  const real = fast.loadRustTrack();
  fast.resetForTests({rust: {...real, swc: {transformSync: () => { throw new Error('native panic'); }}}});
  const [result, babelCalls] = withBabelSpy(() => fast.transform(args('Card.tsx', COMPONENT)));
  assert.equal(babelCalls.length, 1);
  assert.ok(result.ast);
  assert.equal(fast.stats.fallback, 1);
  assert.equal(fast.stats.reasons['rust-parse-error'], 1);

  fast.resetForTests({rust: {...real, parser: {parse: () => { throw new Error('unexpected token'); }}}});
  withBabelSpy(() => fast.transform(args('Card.tsx', COMPONENT)));
  assert.equal(fast.stats.reasons['rust-error'], 1);
});

test('a syntax error is reported by Babel, not swallowed by the Rust track', () => {
  const broken = 'export function A() { return <View>; }\n';
  assert.equal(fast.routeFile(args('Broken.tsx', broken)).track, 'rust');
  let babelCalls;
  assert.throws(() => {
    [, babelCalls] = withBabelSpy(() => fast.transform(args('Broken.tsx', broken)));
  }, error => error.code === 'BABEL_PARSE_ERROR' || /Unexpected token|Expected corresponding JSX closing tag/.test(error.message));
  assert.equal(fast.stats.fallback, 1);
  assert.equal(babelCalls, undefined);
});

test('a missing native binding is detected once, then every file goes straight to Babel', () => {
  fast.resetForTests();
  const Module = require('node:module');
  const swcPath = resolveApp('@swc/core');
  const cached = require.cache[swcPath];
  const originalLoad = Module._load;
  let attempts = 0;
  Module._load = function (request, ...rest) {
    if (request === swcPath) {
      attempts += 1;
      throw new Error('Cannot find native binding');
    }
    return originalLoad.call(this, request, ...rest);
  };
  delete require.cache[swcPath];
  try {
    withBabelSpy(() => {
      fast.transform(args('Card.tsx', COMPONENT));
      fast.transform(args('Card2.tsx', COMPONENT));
    });
  } finally {
    Module._load = originalLoad;
    if (cached) require.cache[swcPath] = cached;
  }
  assert.equal(attempts, 1);
  assert.equal(fast.stats.reasons['rust-unavailable'], 2);
});

test('through the Expo transform worker both tracks yield the same dependencies for real app files', async () => {
  const {getDefaultConfig} = require(resolveApp('expo/metro-config'));
  const worker = require(resolveApp('@expo/metro-config/build/transform-worker/transform-worker.js'));
  const config = getDefaultConfig(appRoot).transformer;
  const options = devOptions();
  const files = ['src/components/ReplyMenu.tsx', 'src/chat/homeDraft.ts', 'src/hooks/composerDraft.ts'];
  for (const file of files) {
    const src = fs.readFileSync(path.join(appRoot, file), 'utf8');
    assert.equal(fast.routeFile({filename: path.join(appRoot, file), src, options}).track, 'rust', file);
    const run = transformer => worker.transform({...config, babelTransformerPath: transformer}, appRoot, file, Buffer.from(src), options);
    const babel = await run(fast.UPSTREAM_PATH);
    const rust = await run(path.join(__dirname, 'metro-fast-transformer.cjs'));
    const names = result => result.dependencies.map(d => d.name.replace('react/jsx-dev-runtime', 'react/jsx-runtime')).sort();
    assert.deepEqual(names(rust), names(babel), file);
    const code = rust.output[0].data.code;
    assert.doesNotThrow(() => new Function(code), file);
    assert.equal(/\$RefreshReg\$/.test(code), /\$RefreshReg\$/.test(babel.output[0].data.code), file);
    assert.ok(rust.output[0].data.functionMap.names.length > 1, file);
  }
});

test('stats line reports hit rate and average per-file time', () => {
  const line = fast.formatStats(
    {rust: 3, babel: 1, fallback: 0, rustMs: 6, babelMs: 9, reasons: {flow: 1}},
    {rust: 1, babel: 0, rustMs: 2, babelMs: 0});
  assert.match(line, /burst: rust 1\/1 avg rust 2\.00ms/);
  assert.match(line, /total: rust 3\/4 \(75%\) avg rust 2\.00ms babel 9\.00ms fallback 0 \| babel reasons flow=1/);
});
