#!/usr/bin/env node
'use strict';
/**
 * Host-side HMR latency against a running Metro dev server (M1.2). No device involved.
 *
 *   EXPO_OFFLINE=1 npx expo start --port 8091      # in another shell, with the env under test
 *   node scripts/bench-hmr-server.cjs --port 8091 --file src/components/ReplyMenu.tsx --samples 20
 *
 * It requests the Android dev bundle once (cold transform of the whole graph), registers on `/hot` like
 * the app's HMRClient, then appends a comment to `--file` and times write -> `update` message (Metro saw
 * the change, debounced it, transformed the file and serialized the update). The file is restored after.
 * This is the Mac half of the dev loop only; the phone half (receive -> commit -> frame) comes from the
 * in-app probe (src/native/hmrProbe.ts).
 */
const fs = require('node:fs');
const path = require('node:path');

const appRoot = path.resolve(__dirname, '..');

function parseArgs(argv) {
  const out = {port: 8091, file: 'src/components/ReplyMenu.tsx', samples: 20, json: null};
  for (let i = 0; i < argv.length; i++) {
    const key = argv[i].replace(/^--/, '');
    out[key] = ['port', 'samples'].includes(key) ? Number(argv[++i]) : argv[++i];
  }
  return out;
}

const summarize = values => {
  const sorted = [...values].sort((a, b) => a - b);
  const at = q => +sorted[Math.min(sorted.length - 1, Math.ceil(q * sorted.length) - 1)].toFixed(1);
  return {n: sorted.length, p50: at(0.5), p95: at(0.95), min: +sorted[0].toFixed(1)};
};

async function main() {
  const {port, file, samples, json} = parseArgs(process.argv.slice(2));
  const target = path.resolve(appRoot, file);
  const original = fs.readFileSync(target, 'utf8');
  const query = 'platform=android&dev=true&hot=false&lazy=true&minify=false&transform.engine=hermes' +
    '&transform.routerRoot=src%2Fapp&unstable_transformProfile=hermes-stable';
  const bundleUrl = `http://localhost:${port}/index.bundle?${query}`;

  const bundleStarted = performance.now();
  const response = await fetch(bundleUrl);
  const body = await response.text();
  if (!response.ok) throw new Error(`bundle ${response.status}: ${body.slice(0, 400)}`);
  const bundleMs = performance.now() - bundleStarted;

  const ws = new WebSocket(`ws://localhost:${port}/hot`);
  const waiters = [];
  ws.addEventListener('message', event => {
    const message = JSON.parse(String(event.data));
    for (const waiter of [...waiters]) {
      if (waiter.type === message.type && waiter.test(message)) {
        waiters.splice(waiters.indexOf(waiter), 1);
        waiter.resolve({message, at: performance.now()});
      }
    }
  });
  const next = (type, test = () => true, timeoutMs = 20000) => new Promise((resolve, reject) => {
    const waiter = {type, test, resolve};
    waiters.push(waiter);
    setTimeout(() => reject(new Error(`timed out waiting for ${type}`)), timeoutMs).unref();
  });
  await new Promise((resolve, reject) => {
    ws.addEventListener('open', resolve, {once: true});
    ws.addEventListener('error', reject, {once: true});
  });
  const registered = next('bundle-registered');
  ws.send(JSON.stringify({type: 'register-entrypoints', entryPoints: [bundleUrl]}));
  await registered;

  const latencies = [];
  try {
    for (let i = 0; i < samples + 2; i++) {
      // Both waiters go in before the write: Metro can deliver `update` and `update-done` in one read.
      const update = next('update', m => !m.body?.isInitialUpdate && (m.body?.modified?.length ?? 0) > 0);
      const done = next('update-done');
      const wrote = performance.now();
      fs.writeFileSync(target, `${original}\n// hmr-bench ${Date.now()} ${i}\n`);
      const {at} = await update;
      await done;
      if (i >= 2) latencies.push(at - wrote); // first two edits warm the worker
      await new Promise(resolve => setTimeout(resolve, 150));
    }
  } finally {
    fs.writeFileSync(target, original);
    ws.close();
  }
  const report = {
    port, file, env: {HAIPRO_FAST_TRANSFORM: process.env.HAIPRO_FAST_TRANSFORM ?? '(server env)'},
    coldBundleMs: +bundleMs.toFixed(0), bundleBytes: body.length, writeToUpdateMs: summarize(latencies),
  };
  if (json) fs.writeFileSync(json, JSON.stringify(report, null, 2) + '\n');
  console.log(JSON.stringify(report, null, 2));
}

main().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
