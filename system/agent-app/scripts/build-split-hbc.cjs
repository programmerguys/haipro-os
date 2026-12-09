#!/usr/bin/env node
'use strict';
/**
 * Builds the two-layer production split (docs/HOT_RELOAD_EXECUTION_CONTRACT.md, M1.3):
 *
 *   node scripts/build-split-hbc.cjs --out DIR [--base PREVIOUS_DIR] [--entry index.ts] [--full]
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
 * Writes DIR/{vendor,app}.{js,hbc}, DIR/{vendor,app}.modules.json and DIR/build-info.json (sizes, module
 * counts, per-step milliseconds). Exit code 1 on a failed link check.
 */
const childProcess = require('child_process');
const fs = require('fs');
const path = require('path');
const {linkCheck} = require('./split-bundle.cjs');

const APP_ROOT = path.resolve(__dirname, '..');
const HERMES_FLAGS = ['-emit-binary', '-O', '-w'];

function parseArgs(argv) {
  const args = {entry: 'index.ts', base: null, out: null, full: false};
  for (let i = 0; i < argv.length; i += 1) {
    const flag = argv[i];
    if (flag === '--full') args.full = true;
    else if (['--out', '--base', '--entry'].includes(flag) && i + 1 < argv.length) args[flag.slice(2)] = argv[++i];
    else throw new Error(`unknown argument ${flag}`);
  }
  if (!args.out) throw new Error('--out DIR is required');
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

function exportEmbed(out, name, entry, layer) {
  const env = layer ? {HAIPRO_SPLIT_LAYER: layer, HAIPRO_SPLIT_MODULES_OUT: path.join(out, `${name}.modules.json`)} : {HAIPRO_SPLIT_LAYER: ''};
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

function build(args) {
  const out = path.resolve(args.out);
  fs.mkdirSync(out, {recursive: true});
  const hermesc = hermescPath();
  const info = {entry: args.entry, base: args.base ? path.resolve(args.base) : null, ms: {}, bytes: {}};
  info.ms.metroVendor = exportEmbed(out, 'vendor', args.entry, 'vendor');
  info.ms.metroApp = exportEmbed(out, 'app', args.entry, 'app');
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

module.exports = {HERMES_FLAGS, build, hermescPath, parseArgs};
