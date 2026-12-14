// SPDX-License-Identifier: Apache-2.0
'use strict';
const {Buffer} = require('node:buffer');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');
const zlib = require('node:zlib');
const kit = require('./build-liveui-kit.cjs');

const sha256 = (data) => crypto.createHash('sha256').update(data).digest('hex');
const FAKE_ESBUILD = Buffer.from('#!/bin/sh\nexit 0\n');
const PIN = {...kit.ESBUILD, platform: 'test', sha256: sha256(FAKE_ESBUILD)};

function write(root, rel, text) {
  const file = path.join(root, rel);
  fs.mkdirSync(path.dirname(file), {recursive: true});
  fs.writeFileSync(file, text);
}

/** An app root with three editable files and the packages they import, plus the matching base graph. */
function fixture({extraBaseDeps = {}, files = {}} = {}) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'liveui-kit-'));
  const app = path.join(root, 'app');
  const sources = {
    'src/livehome/Root.tsx': "import {View} from 'react-native';\nimport type {Theme} from './theme';\nimport {tone} from './theme';\n"
      + "import {t} from '../i18n';\nimport {render} from 'pkg/sub';\nexport const Root = () => <View style={{color: tone}}>{t(render())}</View>;\n",
    'src/livehome/theme.ts': "export const tone = '#000';\nexport type Theme = {tone: string};\n",
    'src/livehome/Root.test.mjs': 'ignored',
    'src/livehome/shots/Shot.tsx': 'ignored',
    'src/liveshell/model.ts': "const lazy = () => import('./theme');\nexport const x = require('pkg');\n",
    'src/liveshell/theme.android.ts': 'export const t = 1;\n',
    'src/liveshell/theme.ts': 'export const t = 0;\n',
    'src/i18n/index.ts': "export const t = (s: string) => s;\n",
    ...files,
  };
  for (const [rel, text] of Object.entries(sources)) write(app, rel, text);
  write(app, 'node_modules/react/package.json', JSON.stringify({main: 'index.js'}));
  write(app, 'node_modules/react-native/package.json', JSON.stringify({main: 'index.js', 'react-native': 'index.js'}));
  write(app, 'node_modules/pkg/package.json', JSON.stringify({exports: {'.': {import: './esm/index.mjs', require: './cjs/index.js'}, './sub': {'react-native': './rn/sub.js', default: './sub.js'}}}));
  const keys = {
    'node_modules/react/index.js': 1, 'node_modules/react/jsx-runtime.js': 2, 'node_modules/react-native/index.js': 3,
    'node_modules/pkg/esm/index.mjs': 4, 'node_modules/pkg/cjs/index.js': 5, 'node_modules/pkg/rn/sub.js': 6,
    'src/livehome/Root.tsx': 101, 'src/livehome/theme.ts': 102, 'src/liveshell/model.ts': 103, 'src/liveshell/theme.android.ts': 104,
    'src/liveshell/theme.ts': 105, 'src/i18n/index.ts': 106,
  };
  const deps = {
    'src/livehome/Root.tsx': ['node_modules/react/jsx-runtime.js', 'node_modules/react-native/index.js', 'src/livehome/theme.ts', 'src/i18n/index.ts', 'node_modules/pkg/rn/sub.js'],
    'src/liveshell/model.ts': ['src/liveshell/theme.android.ts', 'node_modules/pkg/cjs/index.js'],
    ...extraBaseDeps,
  };
  const module = (key) => ({key, id: keys[key], deps: (deps[key] || []).map((d) => keys[d]), hash: 'x'});
  const base = path.join(root, 'base');
  fs.mkdirSync(base);
  const all = Object.keys(keys);
  fs.writeFileSync(path.join(base, 'vendor.modules.json'), JSON.stringify({modules: all.filter((k) => k.startsWith('node_modules/')).map(module)}));
  fs.writeFileSync(path.join(base, 'app.modules.json'), JSON.stringify({modules: all.filter((k) => !k.startsWith('node_modules/')).map(module)}));
  return {root, app, base};
}

test('editable files: all of src/, source extensions, no tests, native folders, shots or hidden files', () => {
  assert.deepEqual(kit.ROOTS, ['src/']);
  for (const ok of ['src/livehome/LiveHomeRoot.tsx', 'src/liveapps/data.json', 'src/minusone/Feed.tsx', 'src/components/AgentChatScreen.tsx',
    'src/theme/tokens.ts', 'src/hooks/useAgentController.ts', 'src/App.tsx']) assert.equal(kit.isEditable(ok), true, ok);
  for (const no of ['src/livehome/livehome.test.mjs', 'src/livehome/a.test.ts', 'src/a.spec.tsx', 'src/livehome/shots/LiveHomeShot.tsx',
    'src/livehome/.x.ts', 'src/livehome/readme.md', 'src/hooks/__tests__/a.ts', 'src/node_modules/x/index.js', 'src/native/android/x.ts',
    'src/ios/x.ts', 'index.ts', 'modules/taku-agent/index.ts', 'src/theme/fonts/a.ttf']) assert.equal(kit.isEditable(no), false, no);
});

test('kit: sources, resolve map checked against Metro, pinned esbuild, manifest', () => {
  const {app, base} = fixture();
  const {files, summary} = kit.buildKit({baseDir: base, buildId: 'live-test', appRoot: app, esbuild: FAKE_ESBUILD, pin: PIN, generatedAtMs: 1});
  const names = files.map(([n]) => n);
  assert.deepEqual(names, ['liveui-kit.json', 'bin/esbuild', 'src/i18n/index.ts', 'src/livehome/Root.tsx', 'src/livehome/theme.ts',
    'src/liveshell/model.ts', 'src/liveshell/theme.android.ts', 'src/liveshell/theme.ts']);
  const manifest = JSON.parse(files[0][1].toString('utf8'));
  assert.equal(manifest.schema, 'haipro.liveui-kit/1');
  assert.equal(manifest.baseBuildId, 'live-test');
  assert.deepEqual(manifest.roots, kit.ROOTS);
  assert.equal(manifest.esbuild.sha256, PIN.sha256);
  assert.equal(manifest.files[0].sha256, sha256(files[2][1]));
  assert.deepEqual(manifest.compile, kit.COMPILE);
  assert.deepEqual(manifest.resolve, {
    pkg: 'node_modules/pkg/cjs/index.js', // only ever require()d: Metro's `require` condition
    'pkg/sub': 'node_modules/pkg/rn/sub.js', // the react-native condition
    'react-native': 'node_modules/react-native/index.js',
    'react/jsx-runtime': 'node_modules/react/jsx-runtime.js',
  });
  assert.equal(summary.files, 6);
  assert.deepEqual(summary.notInBase, []);
  assert.equal(summary.imports, 6, 'value imports checked (the type-only one is skipped)');
  assert.equal(summary.elided, 0);
  // The phone sees only require() calls, so one specifier has one key. A package Metro bundles twice (its `import`
  // and its `require` entry, for two importers) cannot be represented: the kit build says so instead of guessing.
  const both = fixture({files: {'src/i18n/index.ts': "import {x} from 'pkg';\nexport const t = (s: string) => s + x;\n"},
    extraBaseDeps: {'src/i18n/index.ts': ['node_modules/pkg/esm/index.mjs']}});
  assert.throws(() => kit.buildKit({baseDir: both.base, buildId: 'live-test', appRoot: both.app, esbuild: FAKE_ESBUILD, pin: PIN}),
    (e) => e.code === 'LIVE_UI_KIT_RESOLVE' && /Metro bundled node_modules\/pkg\/cjs\/index\.js/.test(e.message));
});

test('a resolver that disagrees with Metro fails the build', () => {
  const {app, base} = fixture({extraBaseDeps: {'src/liveshell/model.ts': ['src/liveshell/theme.ts', 'node_modules/pkg/cjs/index.js']}});
  assert.throws(() => kit.buildKit({baseDir: base, buildId: 'live-test', appRoot: app, esbuild: FAKE_ESBUILD, pin: PIN}),
    (e) => e.code === 'LIVE_UI_KIT_RESOLVE' && /theme\.android\.ts here but Metro bundled src\/liveshell\/theme\.ts/.test(e.message));
});

test('a source the base does not bundle is left out; a base module the checkout lacks is drift', () => {
  const {app, base} = fixture({files: {'src/livehome/New.tsx': 'export const n = 1;\n', 'src/screens/Web.web.tsx': 'export const w = 1;\n'}});
  const {files, summary} = kit.buildKit({baseDir: base, buildId: 'live-test', appRoot: app, esbuild: FAKE_ESBUILD, pin: PIN});
  assert.deepEqual(summary.notInBase, ['src/livehome/New.tsx', 'src/screens/Web.web.tsx']);
  assert.ok(!files.some(([n]) => n === 'src/livehome/New.tsx' || n === 'src/screens/Web.web.tsx'), 'not in the kit');
  const gone = fixture();
  fs.rmSync(path.join(gone.app, 'src/livehome/theme.ts'));
  assert.throws(() => kit.buildKit({baseDir: gone.base, buildId: 'live-test', appRoot: gone.app, esbuild: FAKE_ESBUILD, pin: PIN}),
    (e) => e.code === 'LIVE_UI_KIT_DRIFT' && /missing src\/livehome\/theme\.ts/.test(e.message));
});

test('relative resolution follows Metro: platform file, then extension order, then index', () => {
  const have = new Set(['src/a.android.tsx', 'src/a.tsx', 'src/b.ts', 'src/b.tsx', 'src/d/index.native.js', '../assistant/t.json']);
  const exists = (k) => have.has(k);
  assert.equal(kit.resolveRelative('src/x.tsx', './a', exists), 'src/a.android.tsx');
  assert.equal(kit.resolveRelative('src/x.tsx', './b', exists), 'src/b.ts');
  assert.equal(kit.resolveRelative('src/x.tsx', './d/', exists), 'src/d/index.native.js');
  assert.equal(kit.resolveRelative('src/x.tsx', '../../assistant/t.json', exists), '../assistant/t.json');
  assert.equal(kit.resolveRelative('src/x.tsx', './none', exists), null);
  // Same candidate order as LiveUiCompiler.candidates (Java).
  assert.deepEqual(kit.candidates('p').slice(0, 7), ['p', 'p.android.ts', 'p.native.ts', 'p.ts', 'p.android.tsx', 'p.native.tsx', 'p.tsx']);
  assert.equal(kit.candidates('p').length, 1 + 2 * 3 * kit.SOURCE_EXTENSIONS.length);
});

test('package exports: conditions per import kind, subpaths and patterns', () => {
  const exp = {'.': {import: './m.mjs', require: './c.js'}, './feature/*': {'react-native': './rn/*.js', default: './f/*.js'}};
  assert.equal(kit.resolveExports(exp, '', 'import'), './m.mjs');
  assert.equal(kit.resolveExports(exp, '', 'require'), './c.js');
  assert.equal(kit.resolveExports(exp, 'feature/x', 'import'), './rn/x.js');
  assert.equal(kit.resolveExports('./only.js', '', 'import'), './only.js');
  assert.equal(kit.resolveExports(exp, 'missing', 'import'), null);
});

test('esbuild: only the pinned binary, downloads checked by integrity', async () => {
  assert.throws(() => kit.checkEsbuild(Buffer.from('other'), PIN), (e) => e.code === 'LIVE_UI_KIT_ESBUILD');
  // A tarball holding package/bin/esbuild, served by a fake fetch.
  const header = Buffer.alloc(512);
  header.write('package/bin/esbuild', 0);
  header.write(FAKE_ESBUILD.length.toString(8).padStart(11, '0'), 124);
  const body = Buffer.concat([FAKE_ESBUILD, Buffer.alloc(512 - FAKE_ESBUILD.length)]);
  const tgz = zlib.gzipSync(Buffer.concat([header, body, Buffer.alloc(1024)]));
  const pin = {...PIN, integrity: `sha512-${crypto.createHash('sha512').update(tgz).digest('base64')}`};
  const cacheDir = fs.mkdtempSync(path.join(os.tmpdir(), 'liveui-esbuild-'));
  let fetched = 0;
  const fetchImpl = async () => { fetched += 1; return {ok: true, arrayBuffer: async () => tgz}; };
  assert.deepEqual(await kit.loadEsbuild(null, {cacheDir, fetchImpl, pin}), FAKE_ESBUILD);
  assert.deepEqual(await kit.loadEsbuild(null, {cacheDir, fetchImpl, pin}), FAKE_ESBUILD);
  assert.equal(fetched, 1, 'second call is served from the cache');
  const badCache = fs.mkdtempSync(path.join(os.tmpdir(), 'liveui-esbuild-'));
  await assert.rejects(kit.loadEsbuild(null, {cacheDir: badCache, fetchImpl, pin: {...pin, integrity: 'sha512-nope'}}), (e) => e.code === 'LIVE_UI_KIT_ESBUILD');
  assert.equal(kit.ESBUILD.sha256, 'f6e7738194929b8c5dff60ca43d9f6749a13ca66b04c4471301f4c29b010e058', 'same pin as LiveUiCompiler.ESBUILD_SHA256');
});

test('the Java side pins the same esbuild, roots and extensions', () => {
  const lab = path.resolve(__dirname, '../../assistant/broker/org/agentos/lab');
  const compiler = fs.readFileSync(path.join(lab, 'LiveUiCompiler.java'), 'utf8');
  const workspace = fs.readFileSync(path.join(lab, 'LiveUiWorkspace.java'), 'utf8');
  assert.match(compiler, new RegExp(`ESBUILD_SHA256 = "${kit.ESBUILD.sha256}"`));
  assert.match(compiler, new RegExp(`ESBUILD_VERSION = "${kit.ESBUILD.version.replace(/\./g, '\\.')}"`));
  assert.match(compiler, new RegExp(`SOURCE_EXTENSIONS = List\\.of\\(${kit.SOURCE_EXTENSIONS.map((e) => `"${e}"`).join(', ')}\\)`));
  assert.match(compiler, new RegExp(`--target=${kit.COMPILE.target}`));
  assert.match(compiler, new RegExp(`--jsx=${kit.COMPILE.jsx}`));
  assert.match(compiler, new RegExp(`--supported:dynamic-import=${kit.COMPILE.supported['dynamic-import']}`));
  assert.match(workspace, new RegExp(`ROOTS = List\\.of\\(${kit.ROOTS.map((r) => `"${r}"`).join(', ')}\\)`));
  assert.match(workspace, new RegExp(`EDITABLE_EXTENSIONS = List\\.of\\(${kit.EDITABLE_EXTENSIONS.map((e) => `"\\${e}"`).join(', ')}\\)`));
});

test('the whole real src/ is editable from the kit: every screen, no tests', () => {
  const sources = kit.collectSources(path.resolve(__dirname, '..'));
  assert.ok(sources.length >= 300, `found ${sources.length} editable files`);
  assert.ok(sources.every((s) => s.path.startsWith('src/')));
  for (const must of ['src/components/AgentChatScreen.tsx', 'src/livehome/LiveHomeRoot.tsx', 'src/liveshell/LiveControlCenterRoot.tsx', 'src/liveshell/designTokens.ts', 'src/liveshell/liveDataStore.ts', 'src/i18n/index.ts']) {
    assert.ok(sources.some((s) => s.path === must), must);
  }
  for (const dir of ['minusone', 'liveapps', 'liveshell', 'theme', 'hooks', 'screens', 'components', 'ui', 'chat']) {
    assert.ok(sources.some((s) => s.path.startsWith(`src/${dir}/`)), dir);
  }
  assert.ok(!sources.some((s) => /\.test\.|\/shots\/|\/__tests__\//.test(s.path)));
});
