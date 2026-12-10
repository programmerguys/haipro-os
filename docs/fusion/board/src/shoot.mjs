// SPDX-License-Identifier: Apache-2.0
// Headless Chrome screenshots over the DevTools protocol. No dependencies (Node 22+ WebSocket).
// usage: node shoot.mjs <url> <out.png> [--w=2000] [--h=0 (0 = full page)] [--scale=2] [--eval=js] [--wait=ms] [--sel=css]
import {spawn} from 'node:child_process';
import {mkdtempSync, readFileSync, writeFileSync, existsSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';

const [url, out, ...rest] = process.argv.slice(2);
const opt = Object.fromEntries(rest.map(a => { const m = a.match(/^--([^=]+)=(.*)$/s); return m ? [m[1], m[2]] : [a.replace(/^--/, ''), '1']; }));
const W = +(opt.w || 2000), H = +(opt.h || 0), SCALE = +(opt.scale || 2), WAIT = +(opt.wait || 400);
const CHROME = process.env.CHROME || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const profile = mkdtempSync(join(process.env.SHOOT_TMP || tmpdir(), 'shoot-'));
const chrome = spawn(CHROME, ['--headless=new', '--remote-debugging-port=0', `--user-data-dir=${profile}`, '--hide-scrollbars', '--no-first-run', '--no-default-browser-check', '--disable-gpu', '--force-color-profile=srgb', '--font-render-hinting=none', `--window-size=${W},${H || 1200}`, 'about:blank'], {stdio: ['ignore', 'ignore', 'pipe']});
let stderr = '';
chrome.stderr.on('data', d => { stderr += d; });
const sleep = ms => new Promise(r => setTimeout(r, ms));
const done = (code, msg) => { if (msg) console.error(msg); try { chrome.kill('SIGKILL'); } catch {} try { rmSync(profile, {recursive: true, force: true}); } catch {} process.exit(code); };
const watchdog = setTimeout(() => done(2, 'timeout\n' + stderr.slice(-800)), +(opt.timeout || 90000));

let port;
for (let i = 0; i < 100 && !port; i++) { await sleep(100); const f = join(profile, 'DevToolsActivePort'); if (existsSync(f)) port = readFileSync(f, 'utf8').split('\n')[0]; }
if (!port) done(2, 'chrome did not start\n' + stderr.slice(-800));
const targets = await (await fetch(`http://127.0.0.1:${port}/json/list`)).json();
const page = targets.find(t => t.type === 'page');
const ws = new WebSocket(page.webSocketDebuggerUrl);
await new Promise((res, rej) => { ws.onopen = res; ws.onerror = rej; });
let id = 0; const pending = new Map(); const events = [];
ws.onmessage = m => { const d = JSON.parse(m.data); if (d.id && pending.has(d.id)) { const {res, rej} = pending.get(d.id); pending.delete(d.id); d.error ? rej(new Error(d.error.message)) : res(d.result); } else if (d.method) events.push(d); };
const send = (method, params = {}) => new Promise((res, rej) => { const i = ++id; pending.set(i, {res, rej}); ws.send(JSON.stringify({id: i, method, params})); });
const evalJs = async (expression, awaitPromise = true) => { const r = await send('Runtime.evaluate', {expression, awaitPromise, returnByValue: true}); if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || r.exceptionDetails.text); return r.result.value; };

await send('Page.enable'); await send('Runtime.enable'); await send('Log.enable');
await send('Emulation.setDeviceMetricsOverride', {width: W, height: H || 1200, deviceScaleFactor: SCALE, mobile: opt.mobile === '1'});
if (opt.mobile === '1') await send('Emulation.setTouchEmulationEnabled', {enabled: true});
await send('Page.navigate', {url});
for (let i = 0; i < 300; i++) { await sleep(100); if (await evalJs('document.readyState === "complete"', false).catch(() => false)) break; }
await evalJs('document.fonts.ready.then(() => true)');
// Touch every face the page uses so lazily loaded CJK subsets are in before the capture.
await evalJs(`(async () => { const t = document.body.innerText; await Promise.all(['400 16px "Noto Sans SC"', '500 16px "Noto Sans SC"', '400 16px "Hanken Zh"', '500 16px "Hanken Zh"', '400 16px "Space Zh"', '900 16px "Doto"'].map(f => document.fonts.load(f, t).catch(() => null))); await document.fonts.ready; return true; })()`);
await sleep(WAIT);
if (opt.eval) { await evalJs(`(async () => { ${opt.eval} })()`); await sleep(+(opt.after || 500)); }
const info = await evalJs(`JSON.stringify({h: Math.ceil(document.documentElement.scrollHeight), w: Math.ceil(document.documentElement.scrollWidth), ready: document.documentElement.dataset.ready || '', noto: document.fonts.check('500 16px "Noto Sans SC"', '刘海任务三态'), faces: [...document.fonts].filter(f => f.status === 'loaded').map(f => f.family.replace(/"/g, '')).filter((v, i, a) => a.indexOf(v) === i)})`, false);
const meta = JSON.parse(info);
let clip;
if (opt.sel) {
  const r = JSON.parse(await evalJs(`(() => { const r = document.querySelector(${JSON.stringify(opt.sel)}).getBoundingClientRect(); return JSON.stringify({x: r.left + scrollX, y: r.top + scrollY, width: r.width, height: r.height}); })()`, false));
  clip = {...r, scale: 1};
} else if (!H) {
  await send('Emulation.setDeviceMetricsOverride', {width: W, height: meta.h, deviceScaleFactor: SCALE, mobile: opt.mobile === '1'});
  await sleep(300);
  clip = {x: 0, y: 0, width: W, height: meta.h, scale: 1};
}
const shot = await send('Page.captureScreenshot', {format: 'png', captureBeyondViewport: !!clip, ...(clip ? {clip} : {})});
writeFileSync(out, Buffer.from(shot.data, 'base64'));
const logs = events.filter(e => e.method === 'Runtime.exceptionThrown' || (e.method === 'Log.entryAdded' && e.params.entry.level === 'error') || (e.method === 'Runtime.consoleAPICalled' && e.params.type === 'error')).map(e => e.params.exceptionDetails?.exception?.description || e.params.entry?.text || JSON.stringify(e.params.args?.map(a => a.value)));
console.log(JSON.stringify({out, page: {w: meta.w, h: meta.h}, ready: meta.ready, noto: meta.noto, faces: meta.faces, errors: logs}));
clearTimeout(watchdog);
done(0);
