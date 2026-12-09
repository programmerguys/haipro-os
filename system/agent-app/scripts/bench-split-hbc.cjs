#!/usr/bin/env node
'use strict';
/**
 * One-line-edit benchmark for the L2 split hot update (HOT_RELOAD_EXECUTION_CONTRACT.md §4.5):
 *
 *   node scripts/bench-split-hbc.cjs [--work DIR] [--keep]
 *
 * Builds the current tree as the base (split + today's single bundle), then for each edit in EDITS
 * changes exactly one line of a real TSX file, rebuilds, restores the file, and signs the result with
 * hot-bundle-publish.py sign-split against the base (throwaway Ed25519 key in DIR). Reports, per edit:
 * the full single .hbc, the split layers, the HPD1 patch of each candidate compile (plain vs
 * `-base-bytecode`), the delivery the phone downloads, and verify-split's round trip; plus per-step
 * build times. The edited file is always restored, even on failure.
 *
 * Each edit is also built as an overlay on the base (`build-split-hbc.cjs --overlay-from`, W2 PR-1), signed
 * with `sign-overlay` (manifest v3) and verified, so the report sets the full rebuild against the overlay
 * build side by side (`overlay.ms`, `overlay.bytes`, `overlay.deliveryBytes`, `overlay.wallMs`).
 */
const childProcess = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');
const {build} = require('./build-split-hbc.cjs');

const APP_ROOT = path.resolve(__dirname, '..');
const REPO_ROOT = path.resolve(APP_ROOT, '../..');
const PUBLISH = path.join(REPO_ROOT, 'flavors/haipro/ota/hot-bundle-publish.py');
const OTA_DIR = path.dirname(PUBLISH);

/** Each edit replaces the first occurrence of `from` with `to` on one line of `file`. */
const EDITS = [
  {name: 'numeric', file: 'src/components/ReplyMenu.tsx', from: 'duration: 220', to: 'duration: 240'},
  {name: 'new-string', file: 'src/components/ReplyMenu.tsx', from: "key: 'done'", to: "key: 'dismissMenuNow'"},
];

function py(args, input) {
  const result = childProcess.spawnSync('python3', args, {cwd: REPO_ROOT, encoding: 'utf8', input, maxBuffer: 64 << 20});
  if (result.status !== 0) throw new Error(`python3 ${args.join(' ')}: ${result.stderr}`);
  return result.stdout;
}

function hpd(base, next) {
  const script = 'import sys,time;sys.path.insert(0,sys.argv[1]);import hpdiff;o=open(sys.argv[2],"rb").read();n=open(sys.argv[3],"rb").read();' +
    't=time.perf_counter();p=hpdiff.diff(o,n);d=time.perf_counter()-t;assert hpdiff.apply(o,p)==n;print(len(p),round(d*1000,1))';
  const [bytes, ms] = py(['-c', script, OTA_DIR, base, next]).trim().split(' ');
  return {patch: Number(bytes), diffMs: Number(ms)};
}

function applyEdit(edit) {
  const file = path.join(APP_ROOT, edit.file);
  const original = fs.readFileSync(file, 'utf8');
  const at = original.indexOf(edit.from);
  if (at < 0) throw new Error(`${edit.file}: "${edit.from}" not found`);
  const next = original.slice(0, at) + edit.to + original.slice(at + edit.from.length);
  const changed = original.split('\n').filter((line, i) => line !== next.split('\n')[i]).length;
  if (changed !== 1) throw new Error(`${edit.name} changes ${changed} lines, expected 1`);
  fs.writeFileSync(file, next);
  return () => fs.writeFileSync(file, original);
}

function main() {
  const argv = process.argv.slice(2);
  const keep = argv.includes('--keep');
  const workArg = argv.indexOf('--work');
  const work = workArg >= 0 ? path.resolve(argv[workArg + 1]) : fs.mkdtempSync(path.join(os.tmpdir(), 'split-hbc-bench-'));
  fs.mkdirSync(work, {recursive: true});
  const key = path.join(work, 'bench-key.pem');
  if (!fs.existsSync(key)) py(['-c', 'import sys,pathlib;sys.path.insert(0,sys.argv[1]);import otalib;otalib.generate_key(otalib.ALG_ED25519,pathlib.Path(sys.argv[2]))', OTA_DIR, key]);
  const trust = path.join(work, 'trust.json');
  fs.writeFileSync(trust, py([PUBLISH, 'trust', '--signing-key', key]));

  const baseDir = path.join(work, 'base');
  const base = build({out: baseDir, entry: 'index.ts', base: null, full: true});
  if (!base.link.ok) throw new Error(`base link check failed: ${base.link.errors.join('; ')}`);
  const baseSigned = path.join(work, 'base-signed');
  py([PUBLISH, 'sign-split', '--signing-key', key, '--vendor', path.join(baseDir, 'vendor.hbc'), '--app', path.join(baseDir, 'app.hbc'),
    '--build-id', 'bench-base', '--rollback-index', '1', '--out-dir', baseSigned]);

  const report = {host: `${os.cpus()[0].model} / ${os.platform()} ${os.release()} / node ${process.version}`, base: base.bytes, baseMs: base.ms, edits: []};
  for (const [i, edit] of EDITS.entries()) {
    const dir = path.join(work, edit.name);
    const restore = applyEdit(edit);
    let info;
    let overlay;
    let overlayWallMs;
    try {
      info = build({out: dir, entry: 'index.ts', base: baseDir, full: true});
      const t = process.hrtime.bigint();
      overlay = build({out: `${dir}-overlay`, entry: 'index.ts', base: null, full: false, overlayFrom: baseDir});
      overlayWallMs = Math.round(Number(process.hrtime.bigint() - t) / 1e6);
    } finally {
      restore();
    }
    if (!info.link.ok) throw new Error(`${edit.name} link check failed`);
    const signedDir = path.join(work, `${edit.name}-signed`);
    const t0 = process.hrtime.bigint();
    const signed = JSON.parse(py([PUBLISH, 'sign-split', '--signing-key', key, '--vendor', path.join(dir, 'vendor.hbc'), '--app', path.join(dir, 'app.hbc'),
      '--app-alt', path.join(dir, 'app.base.hbc'), '--base-dir', baseSigned, '--build-id', `bench-${edit.name}`, '--rollback-index', String(i + 2),
      '--out-dir', signedDir]));
    const signMs = Number(process.hrtime.bigint() - t0) / 1e6;
    const verified = JSON.parse(py([PUBLISH, 'verify-split', '--trust', trust, '--dir', path.join(signedDir, 'delta'), '--base-dir', baseSigned]));
    const vendorIdentical = fs.readFileSync(path.join(dir, 'vendor.hbc')).equals(fs.readFileSync(path.join(baseDir, 'vendor.hbc')));
    let overlayReport = {mode: overlay.mode, fallback: overlay.overlayFallback || null, ms: overlay.ms, wallMs: overlayWallMs};
    if (overlay.mode === 'overlay') {
      const signedOverlay = JSON.parse(py([PUBLISH, 'sign-overlay', '--signing-key', key, '--overlay', path.join(`${dir}-overlay`, 'overlay.hbc'),
        '--base-dir', baseSigned, '--build-id', `bench-${edit.name}-ov`, '--rollback-index', String(i + 2), '--out-dir', `${signedDir}-overlay`]));
      const verifiedOverlay = JSON.parse(py([PUBLISH, 'verify-split', '--trust', trust, '--dir', path.join(`${signedDir}-overlay`, 'delta'), '--base-dir', baseSigned]));
      overlayReport = {...overlayReport, modules: overlay.overlay.overlayModules, bytes: overlay.bytes['overlay.hbc'],
        deliveryBytes: signedOverlay.deliveryBytes, compactSuggested: signedOverlay.compactSuggested, verified: verifiedOverlay.verified};
    }
    report.edits.push({
      edit: `${edit.file}: ${edit.from} -> ${edit.to}`,
      name: edit.name,
      fullHbc: info.bytes['index.android.hbc'],
      fullPatch: {plain: hpd(path.join(baseDir, 'index.android.hbc'), path.join(dir, 'index.android.hbc')),
        baseBytecode: hpd(path.join(baseDir, 'index.android.hbc'), path.join(dir, 'index.android.base.hbc'))},
      vendorHbc: info.bytes['vendor.hbc'],
      vendorIdentical,
      appHbc: info.bytes['app.hbc'],
      appCandidates: signed.candidates,
      chosen: signed.chosen,
      delivery: signed.delivery,
      deliveryBytes: signed.deliveryBytes,
      verified: verified.verified,
      ms: {...info.ms, signSplit: Math.round(signMs)},
      overlay: overlayReport,
    });
  }
  process.stdout.write(JSON.stringify(report, null, 2) + '\n');
  if (!keep && workArg < 0) fs.rmSync(work, {recursive: true, force: true});
}

if (require.main === module) {
  try { main(); } catch (error) { process.stderr.write(`${error.stack}\n`); process.exitCode = 1; }
}

module.exports = {EDITS, applyEdit};
