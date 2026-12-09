#!/usr/bin/env node
'use strict';
/**
 * Builds the two-layer production split (docs/HOT_RELOAD_EXECUTION_CONTRACT.md, M1.3):
 *
 *   node scripts/build-split-hbc.cjs --out DIR [--base PREVIOUS_DIR] [--entry index.ts] [--full]
 *   node scripts/build-split-hbc.cjs --out DIR --overlay-from BASE_BUILD_DIR [--entry index.ts]
 *
 * 1. `expo export:embed` twice from the same graph, HAIPRO_SPLIT_LAYER=vendor then =app
 *    (scripts/split-bundle.cjs: stable layer-segmented module ids; vendor = prelude + polyfills +
 *    node_modules, app = first-party modules + run statements). The second run reuses Metro's cache.
 * 2. Link check: the two layer manifests must define every dependency and `__r` target exactly once.
 * 3. `hermesc -emit-binary -O` per layer (the flags React Native's Gradle plugin uses), from inside DIR with
 *    bare file names (hermesc embeds the input path). With --base, a byte-identical vendor.js reuses the
 *    base's vendor.hbc instead of recompiling it, and the
 *    app layer is also compiled with `-base-bytecode=<base>/app.hbc` into app.base.hbc; the publisher
 *    (hot-bundle-publish.py sign-split --app-alt) keeps whichever compile diffs smaller.
 * 4. --full additionally builds today's single bundle (index.android.hbc) for size comparisons.
 *
 * --overlay-from (W2 PR-1, the LSM memtable): one Metro run of the app layer that also serialises only
 * the app modules whose content hash differs from BASE_BUILD_DIR's (scripts/split-bundle.cjs), then
 * overlayCheck (vendor graph unchanged, run statements unchanged, every untouched module keeps its base id
 * and hash, overlay ∪ base app links). On success only overlay.js is compiled (a few KB: tens of ms) and
 * DIR holds overlay.hbc beside hard links to the base's vendor.hbc / app.hbc (the layers hot-bundle-publish.py
 * sign-overlay signs as `reuse`); the full app bundle text is kept as app.full.js. On any failed rule the
 * build falls back to a full rebuild against the same base (`mode: "full"`, `overlayFallback: <rule>`).
 * An overlay above OVERLAY_COMPACT_BYTES is flagged `compactSuggested`: rebuild in full to compact.
 *
 * Writes DIR/{vendor,app}.{js,hbc}, DIR/{vendor,app}.modules.json and DIR/build-info.json (sizes, module
 * counts, per-step milliseconds). Exit code 1 on a failed link check.
 */
const childProcess = require('child_process');
const fs = require('fs');
const path = require('path');
const {linkCheck, overlayCheck} = require('./split-bundle.cjs');

const APP_ROOT = path.resolve(__dirname, '..');
const HERMES_FLAGS = ['-emit-binary', '-O', '-w'];
/** Above this the overlay is no longer a memtable: compact it into a full build (sign-split). */
const OVERLAY_COMPACT_BYTES = 256 * 1024;
const BASE_FILES = ['vendor.hbc', 'app.hbc', 'vendor.modules.json', 'app.modules.json'];

function parseArgs(argv) {
  const args = {entry: 'index.ts', base: null, out: null, full: false, overlayFrom: null};
  for (let i = 0; i < argv.length; i += 1) {
    const flag = argv[i];
    if (flag === '--full') args.full = true;
    else if (['--out', '--base', '--entry'].includes(flag) && i + 1 < argv.length) args[flag.slice(2)] = argv[++i];
    else if (flag === '--overlay-from' && i + 1 < argv.length) args.overlayFrom = argv[++i];
    else throw new Error(`unknown argument ${flag}`);
  }
  if (!args.out) throw new Error('--out DIR is required');
  if (args.overlayFrom && (args.base || args.full)) throw new Error('--overlay-from takes no --base / --full (the overlay base is the base)');
  return args;
}

/** The hermesc that ships with this React Native (same lookup as android/app/build.gradle). */
function hermescPath(appRoot = APP_ROOT, platform = process.platform) {
  const pkg = require.resolve('hermes-compiler/package.json', {paths: [require.resolve('react-native/package.json', {paths: [appRoot]})]});
  const bin = platform === 'darwin' ? 'osx-bin' : platform === 'win32' ? 'win64-bin' : 'linux64-bin';
  return path.join(path.dirname(pkg), 'hermesc', bin, platform === 'win32' ? 'hermesc.exe' : 'hermesc');
}

function timed(fn) {
  const t0 = process.hrtime.bigint();
  const value = fn();
  return {value, ms: Number(process.hrtime.bigint() - t0) / 1e6};
}

function run(cmd, args, env, cwd = APP_ROOT) {
  const result = childProcess.spawnSync(cmd, args, {cwd, env: {...process.env, ...env}, encoding: 'utf8', maxBuffer: 64 << 20});
  if (result.status !== 0) {
    throw new Error(`${cmd} ${args.join(' ')} failed (${result.status}):\n${(result.stderr || '').slice(-4000)}${(result.stdout || '').slice(-2000)}`);
  }
  return result;
}

function exportEmbed(out, name, entry, layer, extraEnv = {}) {
  const env = layer ? {HAIPRO_SPLIT_LAYER: layer, HAIPRO_SPLIT_MODULES_OUT: path.join(out, `${name}.modules.json`), ...extraEnv} : {HAIPRO_SPLIT_LAYER: ''};
  return timed(() => run('npx', ['expo', 'export:embed', '--platform', 'android', '--dev', 'false', '--entry-file', entry,
    '--bundle-output', path.join(out, `${name}.js`), '--assets-dest', path.join(out, 'assets')], env)).ms;
}

/**
 * hermesc records the input path it was given in the bytecode, so the same JS compiled from two
 * directories differs. Compile from inside [dir] with bare file names: identical JS → identical .hbc,
 * which is what lets an unchanged vendor layer be signed as `reuse` and keeps patches minimal.
 */
function hermes(hermesc, dir, input, output, extra = []) {
  return timed(() => run(hermesc, [...HERMES_FLAGS, ...extra, '-out', output, input], {}, dir)).ms;
}

function size(file) {
  return fs.existsSync(file) ? fs.statSync(file).size : null;
}

/** Hard link (same inode, no copy) or, across filesystems, a copy. Replaces [to]. */
function linkOrCopy(from, to) {
  fs.rmSync(to, {force: true});
  try { fs.linkSync(from, to); } catch { fs.copyFileSync(from, to); }
}

/**
 * Byte-level proof that `overlay ∪ base app` is this build's app layer. Null when it holds, else why not:
 * every `__d(` statement of [overlay] occurs verbatim in [fullApp] (this build's complete app layer) and
 * there are [expected] of them, the overlay holds nothing but module definitions, and — given [baseApp],
 * the base build's app layer text — every other line of [fullApp] (untouched definitions and the run
 * statements) already is a line of the base, so the base bytecode really is the rest of this build.
 * Metro emits one statement per line in production bundles.
 */
function overlayTextCheck(overlay, fullApp, expected, baseApp = null) {
  const statements = overlay.split('\n').filter((line) => line.startsWith('__d('));
  if (statements.length !== expected) return `overlay has ${statements.length} module definitions, expected ${expected}`;
  if (overlay.split('\n').some((line) => line.trim() !== '' && !line.startsWith('__d(') && !line.startsWith('//#'))) {
    return 'overlay contains statements other than module definitions';
  }
  const missing = statements.filter((line) => !fullApp.includes(line));
  if (missing.length) return `${missing.length} overlay definition(s) differ from the full app layer`;
  if (baseApp !== null) {
    const base = new Set(baseApp.split('\n'));
    const own = new Set(statements);
    const foreign = fullApp.split('\n').filter((line) => line.trim() !== '' && !line.startsWith('//#') && !own.has(line) && !base.has(line));
    if (foreign.length) return `${foreign.length} line(s) of this build's app layer are neither in the overlay nor in the base app layer`;
  }
  return null;
}

function readJson(file) {
  return JSON.parse(fs.readFileSync(file, 'utf8'));
}

/**
 * The overlay attempt. Returns the finished build info, or null after recording `overlayFallback` in
 * [info] (the app layer is already exported then, so the full build only adds the vendor run).
 */
function tryOverlay(args, out, hermesc, info) {
  const baseDir = path.resolve(args.overlayFrom);
  info.base = baseDir;
  const missing = BASE_FILES.filter((name) => !fs.existsSync(path.join(baseDir, name)));
  const overlayJs = path.join(out, 'overlay.js');
  fs.rmSync(overlayJs, {force: true});
  const env = missing.length ? {} : {HAIPRO_SPLIT_OVERLAY_BASE: path.join(baseDir, 'app.modules.json'), HAIPRO_SPLIT_OVERLAY_OUT: overlayJs};
  info.ms.metroApp = exportEmbed(out, 'app', args.entry, 'app', env);
  if (missing.length) {
    info.overlayFallback = 'base-incomplete';
    info.overlay = {ok: false, reason: 'base-incomplete', errors: missing.map((name) => `base has no ${name}`)};
    return null;
  }
  const t0 = process.hrtime.bigint();
  const check = overlayCheck({vendor: readJson(path.join(baseDir, 'vendor.modules.json')), app: readJson(path.join(baseDir, 'app.modules.json'))},
    readJson(path.join(out, 'app.modules.json')));
  info.ms.overlayCheck = Number(process.hrtime.bigint() - t0) / 1e6;
  info.overlay = {ok: check.ok, reason: check.reason, errors: check.errors.slice(0, 20), ...check.stats};
  // Byte-level proof on top of the manifest rules: each overlay statement is exactly the statement the full
  // app layer of this same build emits for that module (same serializer, same ids, same code).
  const baseAppJs = path.join(baseDir, 'app.js');
  const text = check.ok && fs.existsSync(overlayJs) ? overlayTextCheck(fs.readFileSync(overlayJs, 'utf8'), fs.readFileSync(path.join(out, 'app.js'), 'utf8'),
    check.stats.overlayModules, fs.existsSync(baseAppJs) ? fs.readFileSync(baseAppJs, 'utf8') : null) : null;
  info.overlay.baseTextChecked = fs.existsSync(baseAppJs);
  if (text) {
    check.ok = false;
    check.reason = 'overlay-text-mismatch';
    info.overlay = {...info.overlay, ok: false, reason: check.reason, errors: [text]};
  }
  if (!check.ok || !fs.existsSync(overlayJs)) {
    info.overlayFallback = check.reason || 'overlay-not-written';
    fs.rmSync(overlayJs, {force: true});
    return null;
  }
  info.mode = 'overlay';
  info.ms.hermesOverlay = hermes(hermesc, out, 'overlay.js', 'overlay.hbc');
  // The base layers are this build's vendor and app layers, byte for byte (signed as `reuse`).
  for (const name of ['vendor.hbc', 'app.hbc']) linkOrCopy(path.join(baseDir, name), path.join(out, name));
  fs.renameSync(path.join(out, 'app.js'), path.join(out, 'app.full.js'));
  for (const stale of ['vendor.js', 'vendor.modules.json', 'app.base.hbc']) fs.rmSync(path.join(out, stale), {force: true});
  const bytes = size(path.join(out, 'overlay.hbc'));
  info.overlay.bytes = bytes;
  info.overlay.compactSuggested = bytes > OVERLAY_COMPACT_BYTES;
  info.link = {ok: true, errors: [], via: 'overlayCheck'};
  for (const name of ['overlay.js', 'overlay.hbc', 'vendor.hbc', 'app.hbc', 'app.full.js']) {
    const n = size(path.join(out, name));
    if (n !== null) info.bytes[name] = n;
  }
  fs.writeFileSync(path.join(out, 'build-info.json'), JSON.stringify(info, null, 2) + '\n');
  return info;
}

function build(args) {
  const out = path.resolve(args.out);
  fs.mkdirSync(out, {recursive: true});
  const hermesc = hermescPath();
  const info = {mode: 'full', entry: args.entry, base: args.base ? path.resolve(args.base) : null, ms: {}, bytes: {}};
  for (const stale of ['overlay.js', 'overlay.hbc', 'app.full.js']) fs.rmSync(path.join(out, stale), {force: true});
  if (args.overlayFrom) {
    const done = tryOverlay(args, out, hermesc, info);
    if (done) return done;
    args = {...args, base: args.overlayFrom};
  } else {
    info.ms.metroApp = null;
  }
  info.ms.metroVendor = exportEmbed(out, 'vendor', args.entry, 'vendor');
  if (info.ms.metroApp === null) info.ms.metroApp = exportEmbed(out, 'app', args.entry, 'app');
  const read = (name) => JSON.parse(fs.readFileSync(path.join(out, `${name}.modules.json`), 'utf8'));
  const link = linkCheck(read('vendor'), read('app'));
  info.link = {ok: link.ok, errors: link.errors.slice(0, 20), ...link.stats};
  // An unchanged vendor (byte-identical JS) compiles to the identical .hbc: reuse the base's.
  const baseVendor = args.base && path.join(path.resolve(args.base), 'vendor.js');
  info.vendorReused = !!baseVendor && fs.existsSync(baseVendor) && fs.existsSync(path.join(path.resolve(args.base), 'vendor.hbc')) &&
    fs.readFileSync(baseVendor).equals(fs.readFileSync(path.join(out, 'vendor.js')));
  if (info.vendorReused) fs.copyFileSync(path.join(path.resolve(args.base), 'vendor.hbc'), path.join(out, 'vendor.hbc'));
  else info.ms.hermesVendor = hermes(hermesc, out, 'vendor.js', 'vendor.hbc');
  info.ms.hermesApp = hermes(hermesc, out, 'app.js', 'app.hbc');
  const baseApp = args.base && path.join(path.resolve(args.base), 'app.hbc');
  if (baseApp && fs.existsSync(baseApp)) {
    info.ms.hermesAppBase = hermes(hermesc, out, 'app.js', 'app.base.hbc', [`-base-bytecode=${baseApp}`]);
  }
  if (args.full) {
    info.ms.metroFull = exportEmbed(out, 'index.android', args.entry, null);
    info.ms.hermesFull = hermes(hermesc, out, 'index.android.js', 'index.android.hbc');
    const baseFull = args.base && path.join(path.resolve(args.base), 'index.android.hbc');
    if (baseFull && fs.existsSync(baseFull)) {
      info.ms.hermesFullBase = hermes(hermesc, out, 'index.android.js', 'index.android.base.hbc', [`-base-bytecode=${baseFull}`]);
    }
  }
  for (const name of ['vendor.js', 'app.js', 'vendor.hbc', 'app.hbc', 'app.base.hbc', 'index.android.js', 'index.android.hbc', 'index.android.base.hbc']) {
    const bytes = size(path.join(out, name));
    if (bytes !== null) info.bytes[name] = bytes;
  }
  fs.writeFileSync(path.join(out, 'build-info.json'), JSON.stringify(info, null, 2) + '\n');
  return info;
}

if (require.main === module) {
  try {
    const info = build(parseArgs(process.argv.slice(2)));
    process.stdout.write(JSON.stringify(info) + '\n');
    process.exitCode = info.link.ok ? 0 : 1;
  } catch (error) {
    process.stderr.write(`${error.message}\n`);
    process.exitCode = 2;
  }
}

module.exports = {HERMES_FLAGS, OVERLAY_COMPACT_BYTES, build, hermescPath, overlayTextCheck, parseArgs};
