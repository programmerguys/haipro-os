#!/usr/bin/env node
/**
 * One-command live hot reload onto a phone (Live-OS L2 track): edit `src/`, the phone's React layer changes
 * without an APK build or a process restart.
 *
 *   npm run hotpush -- --serial 192.168.1.10:5555            # one push of the current tree
 *   npm run hotpush -- --serial 192.168.1.10:5555 --watch    # push again on every save under src/
 *
 * Flags: --serial S (else $ANDROID_SERIAL) · --watch · --full (never an overlay) · --signing-key PEM
 * · --work DIR (build state, default ~/.cache/haipro-hotpush/<serial>) · --timeout-ms N (wait for the cut, 20000)
 * · --debounce-ms N (watch mode, 500).
 *
 * One push:
 * 1. Read `files/hot_slots/active_slot.json` on the phone. The rollback index is one above everything the phone
 *    has seen (its rollbackFloor and every slot's index), so a push is never refused as a downgrade.
 * 2. Build. The first push (or --full, or when the phone no longer runs this tool's base) is a full split build
 *    (`build-split-hbc.cjs`, about 15 s) signed with `hot-bundle-publish.py sign-split`; it becomes the base.
 *    Later pushes build only the changed first-party modules (`--overlay-from`, W2 overlay) and sign them with
 *    `sign-overlay`: a few KB travel. When the overlay rules do not hold the build falls back to full.
 * 3. Deliver into the root-only `files/hot_inbox` the way PR #176's device round did: stage under
 *    /data/local/tmp, copy each file in as `.part`, chown + chcon to the app, rename; manifest last.
 *    `hot_slots/auto_cut` is created if missing (the opt-in for a cut without a restart).
 * 4. Wait for `hot_inbox/last_result.json` (staged / rejected) and the HotBundle `hot-cut build=<id>` log line,
 *    then print one JSON line: status, buildId, rollbackIndex, pid before/after, firstFrameMs and the cut's
 *    segment timings.
 *
 * Signing key: --signing-key, else $HAIPRO_HOT_SIGNING_KEY, else the first of
 * ~/.haipro-ota/hot-demo-signing.pem, <main checkout>/.tmp-verify/pr140-device/keys/demo-signing.pem and
 * ~/.haipro-ota/signing.pem that exists, preferring one whose key id the phone's
 * /system_ext/etc/haipro/hot-bundle-trust.json lists. The key never leaves this Mac; only its signature does.
 */
import childProcess from 'node:child_process';
import {Buffer} from 'node:buffer';
import {createHash, randomBytes} from 'node:crypto';
import {promisify} from 'node:util';
import {createInterface} from 'node:readline';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {fileURLToPath} from 'node:url';

const APP_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const REPO_ROOT = path.resolve(APP_ROOT, '..', '..');
const PUBLISH = path.join(REPO_ROOT, 'flavors', 'haipro', 'ota', 'hot-bundle-publish.py');
const BUILD = path.join(APP_ROOT, 'scripts', 'build-split-hbc.cjs');
const PACKAGE = 'org.agentos.agent';
const APP_DATA = `/data/data/${PACKAGE}`;
const INBOX = `${APP_DATA}/files/hot_inbox`;
const SLOTS = `${APP_DATA}/files/hot_slots`;
const TRUST_FILES = ['/system_ext/etc/haipro/hot-bundle-trust.json', '/product/etc/haipro/hot-bundle-trust.json'];

export function parseArgs(argv, env = process.env) {
  const args = {serial: env.ANDROID_SERIAL || null, watch: false, full: false, signingKey: null, work: null,
    timeoutMs: 20000, debounceMs: 500, help: false};
  const takesValue = {'--serial': 'serial', '--signing-key': 'signingKey', '--work': 'work', '--timeout-ms': 'timeoutMs',
    '--debounce-ms': 'debounceMs'};
  for (let i = 0; i < argv.length; i += 1) {
    const raw = argv[i];
    const [flag, inline] = raw.startsWith('--') && raw.includes('=') ? [raw.slice(0, raw.indexOf('=')), raw.slice(raw.indexOf('=') + 1)] : [raw, null];
    if (flag === '--watch') args.watch = true;
    else if (flag === '--full') args.full = true;
    else if (flag === '--help' || flag === '-h') args.help = true;
    else if (takesValue[flag]) {
      const value = inline ?? argv[++i];
      if (value === undefined || value.startsWith('--')) throw new Error(`${flag} needs a value`);
      args[takesValue[flag]] = value;
    } else throw new Error(`unknown argument ${raw}`);
  }
  for (const key of ['timeoutMs', 'debounceMs']) {
    const n = Number(args[key]);
    if (!Number.isInteger(n) || n < 0) throw new Error(`--${key === 'timeoutMs' ? 'timeout-ms' : 'debounce-ms'} must be a whole number of ms`);
    args[key] = n;
  }
  if (!args.help && !args.serial) throw new Error('--serial SERIAL is required (or set ANDROID_SERIAL); run `adb devices`');
  return args;
}

/** One above everything the phone has seen: its rollbackFloor and the index of every slot it holds. */
export function nextRollbackIndex(slotState) {
  const indexes = [Number(slotState?.rollbackFloor) || 0];
  for (const slot of Object.values(slotState?.slots || {})) indexes.push(Number(slot?.rollbackIndex) || 0);
  return Math.max(...indexes) + 1;
}

/** `live-<sha8>[-dirty]-<base36 time>`: matches hot-bundle-publish.py's BUILD_ID rule (≤ 64, [A-Za-z0-9._-]). */
export function makeBuildId(sha, dirty, now = Date.now(), kind = 'base') {
  return `live-${String(sha).slice(0, 8)}${dirty ? '-dirty' : ''}-${kind === 'overlay' ? 'ov' : 'b'}${now.toString(36)}`;
}

/** The timings in HotCutCoordinator.logLine(): `hot-cut build=ID trigger=T barrierMs=.. frameMs=.. | seg=ms ...`. */
export function parseHotCutLine(line, buildId) {
  const at = line.indexOf(`hot-cut build=${buildId} `);
  if (at < 0) return null;
  const out = {};
  for (const m of line.slice(at).matchAll(/(\w+)=(-|\d+(?:\.\d+)?)/g)) {
    if (m[1] === 'build') continue;
    out[m[1]] = m[2] === '-' ? null : Number(m[2]);
  }
  return out;
}

/**
 * Runs `task` one at a time. A trigger while a run is in flight does not start a second run: it marks one
 * rerun, and any number of further triggers fold into that same rerun (a save storm costs at most one extra push).
 */
export class SerialQueue {
  constructor(task) {
    this.task = task;
    this.running = null;
    this.rerun = false;
  }

  trigger() {
    if (this.running) {
      this.rerun = true;
      return this.running;
    }
    this.running = (async () => {
      try {
        do {
          this.rerun = false;
          try {
            await this.task();
          } catch (error) {
            console.error(`hotpush: ${error.message}`);
          }
        } while (this.rerun);
      } finally {
        this.running = null;
      }
    })();
    return this.running;
  }
}

export function debounce(fn, ms, timers = {setTimeout, clearTimeout}) {
  let handle = null;
  return (...args) => {
    if (handle) timers.clearTimeout(handle);
    handle = timers.setTimeout(() => {
      handle = null;
      fn(...args);
    }, ms);
  };
}

/** Which edits under src/ should push: source files, not tests, fixtures or editor temp files. */
export function isPushableChange(file) {
  if (!file) return true;
  const base = path.basename(file);
  if (base.startsWith('.') || base.endsWith('~') || /\.(swp|tmp)$/.test(base)) return false;
  if (/\.test\.(m?js|cjs|tsx?)$/.test(base)) return false;
  return /\.(tsx?|jsx?|mjs|cjs|json)$/.test(base);
}

/** The key candidates in order: flag, env, then the local dev keys this repo's device rounds used. */
export function signingKeyCandidates({flag, env = process.env, home = os.homedir(), mainCheckout}) {
  if (flag) return [path.resolve(flag.replace(/^~(?=$|\/)/, home))];
  if (env.HAIPRO_HOT_SIGNING_KEY) return [path.resolve(env.HAIPRO_HOT_SIGNING_KEY.replace(/^~(?=$|\/)/, home))];
  const list = [path.join(home, '.haipro-ota', 'hot-demo-signing.pem')];
  if (mainCheckout) list.push(path.join(mainCheckout, '.tmp-verify', 'pr140-device', 'keys', 'demo-signing.pem'));
  list.push(path.join(home, '.haipro-ota', 'signing.pem'));
  return list;
}

/** First existing candidate whose key id the phone trusts; else the first existing one (trust unknown). */
export function pickSigningKey(candidates, {exists, keyIdOf, trustedIds}) {
  const present = candidates.filter(exists);
  if (!present.length) {
    throw new Error(`no hot-bundle signing key found. Looked for:\n  ${candidates.join('\n  ')}\n` +
      'Pass --signing-key PEM or set HAIPRO_HOT_SIGNING_KEY to an Ed25519 key the phone trusts ' +
      '(its key id must be in /system_ext/etc/haipro/hot-bundle-trust.json).');
  }
  if (!trustedIds) return {key: present[0], keyId: keyIdOf(present[0]), trusted: null};
  for (const key of present) {
    const keyId = keyIdOf(key);
    if (trustedIds.has(keyId)) return {key, keyId, trusted: true};
  }
  throw new Error(`none of the signing keys is trusted by the phone (trusted: ${[...trustedIds].join(', ')}):\n  ` +
    present.map((k) => `${k} -> ${keyIdOf(k)}`).join('\n  '));
}

function sh(cmd, args, opts = {}) {
  const r = childProcess.spawnSync(cmd, args, {encoding: 'utf8', maxBuffer: 64 * 1024 * 1024, ...opts});
  if (r.error) throw r.error;
  if (r.status !== 0 && !opts.allowFail) {
    throw new Error(`${cmd} ${args.slice(0, 4).join(' ')} … exited ${r.status}: ${(r.stderr || r.stdout || '').trim().slice(-800)}`);
  }
  return r;
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const quote = (s) => `'${String(s).replace(/'/g, `'\\''`)}'`;

// HotInboxDebouncer recognises this proof of a complete delivery. The digest
// covers the exact signed envelope, including its final newline. The device
// still verifies the signature, rollback index and layer hashes before cutting.
function atomicDesktopCopy(files, stage) {
  const delta = files.map(f => path.basename(f)).sort();
  if (delta.length !== 2 || delta[0] !== 'manifest.json' || delta[1] !== 'overlay.hbc') {
    throw new Error('unexpected-desktop-delta');
  }
  const manifest = files.find(f => path.basename(f) === 'manifest.json');
  const digest = createHash('sha256').update(fs.readFileSync(manifest)).digest('hex');
  const names = ['overlay.hbc', '.atomic', 'manifest.json'];
  const parts = names.map(name => name + '.part').join(' ');
  // Single writer, set -e. Prepare and label *all* parts before any rename.
  // Refuse a pending manifest or another writer's data, including dangling links.
  return `test ! -L ${INBOX}; cd ${INBOX}; umask 077; ` +
    `for f in manifest.json overlay.hbc ${parts}; do test ! -e "$f"; test ! -L "$f"; done; ` +
    `test ! -L .atomic; test ! -d .atomic; trap 'rm -f ${parts}; rm -rf ${stage}' EXIT; ` +
    `rm -f last_result.json; cp ${stage}/overlay.hbc overlay.hbc.part; ` +
    `printf '%s' ${digest} > .atomic.part; cp ${stage}/manifest.json manifest.json.part; ` +
    `chown $u:$u ${parts}; chcon $ctx ${parts}; ` +
    names.map(n => `mv ${n}.part ${n}`).join('; ');
}

export class Device {
  constructor(serial) {
    this.serial = serial;
    this.root = null;
  }

  adb(args, opts) {
    return sh('adb', ['-s', this.serial, ...args], opts);
  }

  /** A root shell: adbd as root directly, else `su 0`. */
  rootShell(script, opts = {}) {
    if (this.root === null) {
      const id = this.adb(['shell', 'id -u'], {allowFail: true}).stdout.trim();
      this.root = id === '0' ? 'direct' : 'su';
    }
    const cmd = this.root === 'direct' ? script : `su 0 sh -c ${quote(script)}`;
    return this.adb(opts.input ? ['shell','-T',cmd] : ['shell', cmd], opts);
  }

  // Only for the read-only snapshot after synchronous device initialization.
  async inspectShell(script) {
    if (this.root === null) throw new Error('unverified-shell');
    const cmd = this.root === 'direct' ? script : `su 0 sh -c ${quote(script)}`;
    const r = await promisify(childProcess.execFile)('adb',
      ['-s', this.serial, 'shell', cmd], {encoding:'utf8',timeout:8000});
    return r.stdout;
  }

  readJson(file) {
    const r = this.rootShell(`cat ${file} 2>/dev/null`, {allowFail: true});
    try {
      return JSON.parse(r.stdout);
    } catch {
      return null;
    }
  }

  /** Awake / Dozing / Asleep: a cut's first frame (and so its COMMIT) waits for the screen to show Home. */
  wakefulness() {
    const out = this.adb(['shell', 'dumpsys power'], {allowFail: true}).stdout;
    return /mWakefulness=(\w+)/.exec(out)?.[1] ?? null;
  }

  pid() {
    return this.adb(['shell', `pidof ${PACKAGE}`], {allowFail: true}).stdout.trim() || null;
  }

  trustedKeyIds() {
    const ids = new Set();
    let read = false;
    for (const file of TRUST_FILES) {
      const doc = this.readJson(file);
      if (!doc) continue;
      read = true;
      for (const k of doc.keys || []) if (k.keyId) ids.add(k.keyId);
    }
    return read ? ids : null;
  }

  logMark() {
    return this.adb(['shell', 'date +"%m-%d %H:%M:%S.000"']).stdout.trim();
  }

  /** Stage under /data/local/tmp, then copy into the inbox as the app (owner + SELinux label), manifest last. */
  deliver(files, {desktopOverlay = false} = {}) {
    const compact = desktopOverlay && this.serial === 'emulator-5588';
    const stage = '/data/local/tmp/hotpush-' + (compact ? randomBytes(12).toString('hex') : process.pid);
    const atomic = compact ? atomicDesktopCopy(files, stage) : null;
    let receive = '', input;
    if (atomic) {
      // The inbox is untouched until both files arrive intact over one ADB pipe.
      const parts = ['overlay.hbc','manifest.json'].map(n=>fs.readFileSync(files.find(f=>path.basename(f)===n)));
      if (parts.some(b=>!b.length)) throw new Error('empty-desktop-delta');
      input = Buffer.concat(parts);
      const sha = createHash('sha256').update(input).digest('hex');
      receive = `umask 077; mkdir ${stage}; trap 'rm -rf ${stage}' EXIT; cat > ${stage}/pair; ` +
        `test "$(sha256sum ${stage}/pair | cut -d' ' -f1)" = "${sha}"; ` +
        `head -c ${parts[0].length} ${stage}/pair > ${stage}/overlay.hbc; ` +
        `tail -c ${parts[1].length} ${stage}/pair > ${stage}/manifest.json; `;
    } else {
      this.rootShell(`rm -rf ${stage}; mkdir -p ${stage}`);
      this.adb(['push', ...files, `${stage}/`]);
    }
    const names = files.map((f) => path.basename(f));
    const ordered = [...names.filter((n) => n !== 'manifest.json'), 'manifest.json'];
    const copy = atomic ?? (ordered.map((n) => `cp ${stage}/${n} ${INBOX}/${n}.part && chown $u:$u ${INBOX}/${n}.part && chcon $ctx ${INBOX}/${n}.part && mv ${INBOX}/${n}.part ${INBOX}/${n}`).join(' && ') + `; rm -rf ${stage}`);
    this.rootShell(`set -e; ${receive}ctx=$(stat -c %C ${APP_DATA}); u=$(stat -c %u ${APP_DATA}); mkdir -p ${INBOX}; ` +
      (atomic ? `trap 'rm -rf ${stage}' EXIT; ` : `rm -f ${INBOX}/last_result.json; `) +
      `if [ ! -e ${SLOTS}/auto_cut ]; then touch ${SLOTS}/auto_cut; chown $u:$u ${SLOTS}/auto_cut; chcon $ctx ${SLOTS}/auto_cut; fi; ` +
      copy, input ? {input, timeout:15000} : {});
  }
}

// One status snapshot ties the object ID and dirty bit to the same tree
// observation. Never invoke an upstream comparison on this hot path.
export function gitIdentity(status) {
  const lines=status.split(/\r?\n/);
  const sha=lines.find(l=>l.startsWith('# branch.oid '))?.slice('# branch.oid '.length);
  if (!/^(?:[0-9a-f]{40}|[0-9a-f]{64})$/.test(sha || '')) throw new Error('unknown-source-revision');
  return {sha, dirty:lines.some(l=>l && !l.startsWith('# '))};
}
function gitInfo() {
  return gitIdentity(sh('git', ['--no-optional-locks', 'status', '--porcelain=v2', '--branch',
    '--no-ahead-behind', '--', 'src'], {cwd:APP_ROOT}).stdout);
}

function keyIdOf(key) {
  const trust = JSON.parse(sh('python3', [PUBLISH, 'trust', '--signing-key', key]).stdout);
  return trust.keys[0].keyId;
}

function readState(work) {
  try {
    return JSON.parse(fs.readFileSync(path.join(work, 'state.json'), 'utf8'));
  } catch {
    return {};
  }
}

function writeState(work, state) {
  const tmp=path.join(work, '.state-'+process.pid);
  fs.writeFileSync(tmp, JSON.stringify(state, null, 2)+'\n', {mode:0o600});
  fs.renameSync(tmp,path.join(work,'state.json'));
}

/** Session-local private pipe. The writer lock covers every request through its receipt. */
export async function openOverlaySigner(work, key) {
  const script=path.join(APP_ROOT,'scripts','live-overlay-signer.py');
  const child=childProcess.spawn('python3',['-u',script,PUBLISH,work,key],{stdio:['pipe','pipe','ignore']});
  const exited=new Promise(resolve=>child.once('close',resolve));
  const lines=createInterface({input:child.stdout,crlfDelay:Infinity})[Symbol.asyncIterator]();
  let seq=0, dead=false, busy=false;
  const terminate=()=>{dead=true;child.kill('SIGKILL');};
  child.on('error',terminate);
  child.stdin.on('error',terminate);
  async function read() {
    const timer=setTimeout(terminate,12000);
    try {
      const {value,done}=await lines.next();
      if(dead || done || !value || value.length>128) throw new Error('signer-offline');
      return JSON.parse(value);
    } finally {clearTimeout(timer);}
  }
  async function close() {
    if (!dead) { dead=true; child.stdin.end(); }
    const timer=setTimeout(terminate,2000);
    try{await exited;}finally{clearTimeout(timer);}
  }
  try {
    if ((await read()).ready!==true) throw new Error('bad-ready');
  } catch {terminate();await exited;throw new Error('signer-offline');}
  return {close, async sign({overlay,buildId,rollbackIndex}) {
    if(dead||busy)throw new Error('unavailable-signer');
    const id=++seq;
    busy=true;
    try {
      child.stdin.write(JSON.stringify({id,overlay,buildId,rollbackIndex})+'\n');
      const reply=await read();
      if (reply.ok!==true || reply.id!==id) throw new Error('bad-receipt');
    } catch {
      terminate();
      await exited;
      throw new Error('overlay-signing-failed');
    } finally {busy=false;}
  }};
}

/** Build + sign. Returns {buildId, kind, deliver: [files], buildMs, signMs}. */
async function buildAndSign({work, key, rollbackIndex, state, deviceBuildId, forceFull, desktop}) {
  const {sha, dirty} = gitInfo();
  const baseBuild = path.join(work, 'base-build');
  const baseSigned = path.join(work, 'base-signed');
  // An overlay only lands on the base this tool pushed, while the phone still runs it or an overlay on it.
  const canOverlay = !forceFull && state.baseBuildId && fs.existsSync(path.join(baseSigned, 'manifest.json')) &&
    [state.baseBuildId, state.lastBuildId].includes(deviceBuildId);
  if (desktop && !canOverlay) throw new Error('new-base-required');
  const t0 = Date.now();
  if (canOverlay) {
    const out = path.join(work, 'overlay-build');
    // Optional, explicitly scoped desktop edit session. A graph miss uses the
    // normal exporter, and both paths share the original signer and delivery.
    const warmed = desktop?.compile(state.baseBuildId);
    if (!warmed) {
      fs.rmSync(out, {recursive: true, force: true});
      sh('node', [BUILD, '--out', out, '--overlay-from', baseBuild], {cwd: APP_ROOT});
    }
    const info = warmed ? {mode: 'overlay'} : JSON.parse(fs.readFileSync(path.join(out, 'build-info.json'), 'utf8'));
    const buildMs = warmed ? warmed.ms.total : Date.now() - t0;
    if (info.mode === 'overlay') {
      const buildId = makeBuildId(sha, dirty, Date.now(), 'overlay');
      const signed = path.join(work, 'overlay-signed');
      fs.rmSync(signed, {recursive: true, force: true});
      const t1 = Date.now();
      if (desktop?.sign && warmed) {
        await desktop.sign({overlay:warmed.filename,buildId,rollbackIndex});
      } else sh('python3', [PUBLISH, 'sign-overlay', '--signing-key', key, '--overlay', warmed?.filename ?? path.join(out, 'overlay.hbc'), '--base-dir', baseSigned,
        '--build-id', buildId, '--rollback-index', String(rollbackIndex), '--out-dir', signed]);
      const delta = path.join(signed, 'delta');
      return {buildId, incremental: warmed?.ms, kind: 'overlay', baseBuildId: state.baseBuildId, buildMs, signMs: Date.now() - t1,
        deliver: fs.readdirSync(delta).map((n) => path.join(delta, n))};
    }
    if (desktop) throw new Error('new-base-required');
    console.error(`hotpush: overlay not possible (${info.overlayFallback}); pushing a full build`);
    fs.rmSync(baseBuild, {recursive: true, force: true});
    fs.renameSync(out, baseBuild);
  } else {
    fs.rmSync(baseBuild, {recursive: true, force: true});
    sh('node', [BUILD, '--out', baseBuild], {cwd: APP_ROOT});
  }
  const buildMs = Date.now() - t0;
  const buildId = makeBuildId(sha, dirty, Date.now(), 'base');
  fs.rmSync(baseSigned, {recursive: true, force: true});
  const t1 = Date.now();
  sh('python3', [PUBLISH, 'sign-split', '--signing-key', key, '--vendor', path.join(baseBuild, 'vendor.hbc'), '--app', path.join(baseBuild, 'app.hbc'),
    '--build-id', buildId, '--rollback-index', String(rollbackIndex), '--out-dir', baseSigned]);
  return {buildId, kind: 'base', baseBuildId: buildId, buildMs, signMs: Date.now() - t1,
    deliver: ['vendor.hbc', 'app.hbc', 'manifest.json'].map((n) => path.join(baseSigned, n))};
}

/** A slot describes the *current* bundle. Never attribute an older slot's success to this push. */
export function candidateStatus(after, buildId, outcome) {
  if (outcome === 'rejected') return 'REJECTED';
  if (outcome === 'rollback') return 'ROLLED_BACK';
  if (buildId && after.launch?.buildId === buildId) return after.status ?? null;
  return null;
}

export function rolledBack(log, buildId) {
  return log.split('\n').some(line => line.includes('HotBundle') &&
    (line.includes(' rollback ') || line.includes(' rolled back ')) && line.includes('(' + buildId + ') ->'));
}

async function waitForCut(device, {buildId, mark, timeoutMs}) {
  const deadline = Date.now() + timeoutMs;
  let staged = null;
  while (Date.now() < deadline) {
    if (!staged) {
      const result = device.readJson(`${INBOX}/last_result.json`);
      if (result && (result.buildId === buildId || result.result === 'rejected')) {
        staged = result;
        if (result.result === 'rejected') return {staged, cut: null, outcome: 'rejected'};
      }
    }
    const log = device.adb(['logcat', '-d', '-T', mark, '-s', 'HotBundle'], {allowFail: true}).stdout;
    if (rolledBack(log, buildId)) return {staged, cut:null, outcome:'rollback'};
    const line = log.split('\n').reverse().find((l) => l.includes(`hot-cut build=${buildId} `));
    if (line) return {staged, cut: parseHotCutLine(line, buildId), outcome: 'cut'};
    if (/inbox parked until the running TRIAL settles/.test(log)) return {staged, cut: null, outcome: 'parked'};
    await sleep(250);
  }
  return {staged, cut: null, outcome: staged ? 'held' : 'timeout'};
}

export function activeCommit(report) {
  return !!report.buildId && report.status === 'COMMITTED' && report.activeBuildId === report.buildId &&
    report.outcome === 'cut' && !!report.pidBefore && report.pidBefore === report.pidAfter &&
    Number.isFinite(report.firstFrameMs) && report.firstFrameMs >= 0;
}

export function withWriterLock(work, action) {
  const lock = path.join(work,'.writer.lock');
  const fd = fs.openSync(lock, 'wx', 0o600);
  fs.writeFileSync(fd,String(process.pid));
  fs.closeSync(fd);
  return Promise.resolve().then(action).finally(() => fs.unlinkSync(lock));
}

export async function pushOnce(args, ctx) {
  return withWriterLock(ctx.work, () => publish(args,ctx));
}

async function publish(args, ctx) {
  const {device, work, key, desktop} = ctx;
  const t0 = Date.now();
  const snapshot = await desktop?.inspect();
  const inspected = Date.now();
  const before = snapshot?.slot ?? device.readJson(`${SLOTS}/active_slot.json`) ?? {};
  const pidBefore = snapshot?.pid ?? device.pid();
  const screen = snapshot?.screen ?? device.wakefulness();
  const rollbackIndex = nextRollbackIndex(before);
  const state = readState(work);
  if (desktop && state.lastBuildId !== before.launch?.buildId) throw new Error('stale-device');
  desktop?.prepareSource();
  const buildStart = Date.now();
  const built = await buildAndSign({work, key, rollbackIndex, state, deviceBuildId: before.launch?.buildId ?? null, forceFull: args.full, desktop});
  const verifiedStart = Date.now();
  const mark = desktop ? desktop.verify(snapshot) : device.logMark();
  const t1 = Date.now();
  if (desktop) desktop.dispatch(built.buildId);
  device.deliver(built.deliver, {desktopOverlay: !!desktop && built.kind === 'overlay'});
  const deliverMs = Date.now() - t1;
  const wait = await waitForCut(device, {buildId: built.buildId, mark, timeoutMs: args.timeoutMs});
  const after = device.readJson(`${SLOTS}/active_slot.json`) || {};
  const report = {
    status: candidateStatus(after, built.buildId, wait.outcome),
    activeBuildId: after.launch?.buildId ?? null,
    outcome: wait.outcome,
    buildId: built.buildId,
    kind: built.kind,
    rollbackIndex,
    rollbackFloor: after.rollbackFloor ?? null,
    pidBefore,
    pidAfter: device.pid(),
    screen,
    firstFrameMs: wait.cut?.frameMs ?? null,
    firstCommitMs: wait.cut?.commitMs ?? null,
    // The hot cut keeps the Activity, so Android never reports "Fully drawn" for it; the slot COMMITs on the first
    // frame, which is the last thing the phone measures. Null until something calls reportFullyDrawn after a cut.
    fullyDrawnMs: null,
    deliveryBytes: built.deliver.reduce((n, f) => n + fs.statSync(f).size, 0),
    ms: {build: built.buildMs, sign: built.signMs, deliver: deliverMs, total: Date.now() - t0},
    ...(desktop ? {incremental: built.incremental ?? null, host: {
      inspectAndCheck:inspected-t0, prepare:buildStart-inspected, buildAndSign:verifiedStart-buildStart,
      recheck:t1-verifiedStart, waiting: Date.now()-t1-deliverMs,
    }} : {}),
    segments: wait.cut,
    staged: wait.staged,
  };
  if (wait.outcome === 'held') {
    report.hint = `staged, but no first frame within ${args.timeoutMs} ms (screen ${screen ?? 'unknown'}): check the active slot and Home before retrying`;
  }
  if (wait.outcome === 'parked') report.hint = 'the phone is still on TRIAL with an earlier push; it stages this one once that settles';
  if (desktop ? activeCommit(report) : (report.status === 'COMMITTED' || report.status === 'TRIAL')) {
    writeState(work, {...state, baseBuildId: built.baseBuildId, lastBuildId: built.buildId, serial: args.serial});
  }
  if (!desktop) console.log(JSON.stringify(report));
  return report;
}

function usage() {
  const text = fs.readFileSync(fileURLToPath(import.meta.url), 'utf8');
  return text.slice(text.indexOf('/**') + 3, text.indexOf('*/')).replace(/^ \* ?/gm, '').trim();
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.help) {
    console.log(usage());
    return;
  }
  const device = new Device(args.serial);
  if (!/\bdevice$/m.test(device.adb(['get-state'], {allowFail: true}).stdout)) throw new Error(`adb device ${args.serial} is not connected (adb connect ${args.serial})`);
  const work = path.resolve(args.work || path.join(os.homedir(), '.cache', 'haipro-hotpush', args.serial.replace(/[^\w.-]/g, '_')));
  fs.mkdirSync(work, {recursive: true});
  const common = path.resolve(APP_ROOT, sh('git', ['rev-parse', '--git-common-dir'], {cwd: APP_ROOT}).stdout.trim());
  const mainCheckout = path.dirname(common);
  const picked = pickSigningKey(signingKeyCandidates({flag: args.signingKey, mainCheckout}),
    {exists: (f) => fs.existsSync(f), keyIdOf, trustedIds: device.trustedKeyIds()});
  console.error(`hotpush: ${args.serial}, key ${picked.keyId}${picked.trusted ? ' (trusted by the phone)' : ' (phone trust not readable)'}, work ${work}`);
  const ctx = {device, work, key: picked.key};
  if (!args.watch) {
    const report = await pushOnce(args, ctx);
    process.exitCode = ['COMMITTED', 'TRIAL'].includes(report.status) && report.buildId ? 0 : 1;
    return;
  }
  const queue = new SerialQueue(() => pushOnce(args, ctx));
  await queue.trigger();
  const onChange = debounce(() => queue.trigger(), args.debounceMs);
  fs.watch(path.join(APP_ROOT, 'src'), {recursive: true}, (_event, file) => {
    if (isPushableChange(file)) onChange();
  });
  console.error(`hotpush: watching ${path.join(APP_ROOT, 'src')} (debounce ${args.debounceMs} ms); Ctrl-C to stop`);
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((error) => {
    console.error(`hotpush: ${error.message}`);
    process.exit(2);
  });
}
