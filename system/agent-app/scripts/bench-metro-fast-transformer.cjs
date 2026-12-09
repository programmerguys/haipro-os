#!/usr/bin/env node
'use strict';
/**
 * Single-file transform micro-benchmark for the M1.2 dual-track transformer.
 *
 *   node scripts/bench-metro-fast-transformer.cjs [file ...] [--iterations 40] [--json out.json]
 *
 * For each file it times, in one warm Node process (as a Metro worker would be):
 *   - babelTransformer: the per-file `babelTransformerPath` step alone (stock Expo Babel vs Rust track);
 *   - worker: the whole Expo transform worker (transformer + import/export + dependency collection +
 *     module wrapping + source map), i.e. what one HMR edit costs Metro before it serializes the update.
 * Defaults to the largest and a median-sized first-party .tsx file. Numbers are host-CPU evidence only;
 * the contract's Commit/Photon metrics still come from the Pixel 9.
 */
const {Buffer} = require('node:buffer');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const appRoot = path.resolve(__dirname, '..');
process.env.HAIPRO_FAST_TRANSFORM_STATS = '0';
const fast = require('./metro-fast-transformer.cjs');

function parseArgs(argv) {
  const files = [];
  let iterations = 40;
  let json = null;
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === '--iterations') iterations = Number(argv[++i]);
    else if (argv[i] === '--json') json = argv[++i];
    else files.push(argv[i]);
  }
  return {files, iterations, json};
}

function defaultFiles() {
  const found = [];
  const walk = dir => {
    for (const entry of fs.readdirSync(dir, {withFileTypes: true})) {
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (entry.name.endsWith('.tsx') && !entry.name.includes('.test.')) found.push(full);
    }
  };
  walk(path.join(appRoot, 'src'));
  const routed = found.filter(file => fast.routeFile({filename: file, src: fs.readFileSync(file, 'utf8'), options: devOptions()}).track === 'rust')
    .sort((a, b) => fs.statSync(a).size - fs.statSync(b).size);
  return [routed.at(-1), routed[Math.floor(routed.length / 2)]];
}

function devOptions() {
  return {
    dev: true, hot: true, minify: false, platform: 'android', projectRoot: appRoot, type: 'module',
    experimentalImportSupport: true, inlineRequires: false, nonInlinedRequires: [], unstable_transformProfile: 'hermes-stable',
    customTransformOptions: {engine: 'hermes', routerRoot: 'src/app', baseUrl: ''},
  };
}

function summarize(samples) {
  const sorted = [...samples].sort((a, b) => a - b);
  const at = q => sorted[Math.min(sorted.length - 1, Math.ceil(q * sorted.length) - 1)];
  return {n: sorted.length, p50: +at(0.5).toFixed(2), p95: +at(0.95).toFixed(2), min: +sorted[0].toFixed(2)};
}

async function time(iterations, fn) {
  for (let i = 0; i < 5; i++) await fn();
  const samples = [];
  for (let i = 0; i < iterations; i++) {
    const started = performance.now();
    await fn();
    samples.push(performance.now() - started);
  }
  return summarize(samples);
}

async function benchFile(file, iterations) {
  const {getDefaultConfig} = require(require.resolve('expo/metro-config', {paths: [appRoot]}));
  const worker = require(require.resolve('@expo/metro-config/build/transform-worker/transform-worker.js', {paths: [appRoot]}));
  const {functionMapBabelPlugin} = require(require.resolve('@expo/metro/metro-source-map', {paths: [appRoot]}));
  const {importLocationsPlugin} = require(require.resolve('@expo/metro/metro/ModuleGraph/worker/importLocationsPlugin', {paths: [appRoot]}));
  const config = getDefaultConfig(appRoot).transformer;
  const stock = require(fast.UPSTREAM_PATH);
  const options = devOptions();
  const src = fs.readFileSync(file, 'utf8');
  const relative = path.relative(appRoot, file);
  const route = fast.routeFile({filename: file, src, options});
  if (route.track !== 'rust') throw new Error(`${relative} routes to Babel (${route.reason}); pick a Rust-track file`);
  const args = () => ({filename: file, src, options: {...options, enableBabelRCLookup: true, globalPrefix: '', publicPath: '/assets'},
    plugins: [functionMapBabelPlugin, importLocationsPlugin]});
  const data = Buffer.from(src);
  const runWorker = transformerPath => worker.transform({...config, babelTransformerPath: transformerPath}, appRoot, relative, data, options);
  const result = {
    file: relative, bytes: data.length, lines: src.split('\n').length,
    babelTransformer: {
      babel: await time(iterations, () => stock.transform(args())),
      rust: await time(iterations, () => fast.transformWithRust(args(), route.lang)),
    },
    worker: {
      babel: await time(iterations, () => runWorker(fast.UPSTREAM_PATH)),
      rust: await time(iterations, () => runWorker(path.join(__dirname, 'metro-fast-transformer.cjs'))),
    },
  };
  for (const stage of ['babelTransformer', 'worker']) {
    result[stage].speedupP50 = +(result[stage].babel.p50 / result[stage].rust.p50).toFixed(2);
  }
  return result;
}

async function main() {
  const {files, iterations, json} = parseArgs(process.argv.slice(2));
  const targets = (files.length ? files.map(file => path.resolve(file)) : defaultFiles());
  const report = {
    host: `${os.cpus()[0]?.model ?? 'unknown'} / ${os.platform()} ${os.release()} / node ${process.version}`,
    swcCore: require(require.resolve('@swc/core/package.json', {paths: [appRoot]})).version,
    iterations, results: [],
  };
  for (const file of targets) report.results.push(await benchFile(file, iterations));
  const text = JSON.stringify(report, null, 2);
  if (json) fs.writeFileSync(json, text + '\n');
  console.log(text);
}

if (require.main === module) {
  main().catch(error => {
    console.error(error);
    process.exitCode = 1;
  });
}
module.exports = {summarize, devOptions};
