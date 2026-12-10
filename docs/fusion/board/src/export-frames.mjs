// SPDX-License-Identifier: Apache-2.0
// Exports the board's phone frames as QA reference images (spec §3.11, route ②): every frame of board.src.js `F`,
// alone at 412 x 917 dp and device scale 2.625 (Pixel 9: 1082 x 2407 px), in light and dark.
// usage: node export-frames.mjs [--html=out/fusion-board/board.html] [--out=docs/fusion/board/frames] [--only=run,d1]
//        [--themes=light,dark]
// Needs the built board (python3 build.py) and Chrome (CHROME=… overrides the default path; see shoot.mjs).
import {spawnSync} from 'node:child_process';
import {mkdirSync, statSync} from 'node:fs';
import {dirname, join, resolve} from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '../../../..');
const opt = Object.fromEntries(process.argv.slice(2).map(a => { const m = a.match(/^--([^=]+)=(.*)$/s); return m ? [m[1], m[2]] : [a.replace(/^--/, ''), '1']; }));
const html = resolve(REPO, opt.html || 'out/fusion-board/board.html');
const out = resolve(REPO, opt.out || 'docs/fusion/board/frames');
// The 24 frames of the board, in board order (section 01 … 06). Kept literal so a renamed frame fails loudly.
const FRAMES = ['run', 'needs', 'done', 'open', 'a1', 'a2', 'a3', 'a4', 'b1', 'b2', 'b3', 'b4',
  'c1', 'c2', 'c3', 'c4', 'd1', 'd2', 'd3', 'd4', 'e1', 'e2', 'e3', 'e4'];
const frames = opt.only ? opt.only.split(',') : FRAMES;
const themes = (opt.themes || 'light,dark').split(',');
mkdirSync(out, {recursive: true});
let failed = 0, bytes = 0;
for (const frame of frames) {
  for (const theme of themes) {
    const file = join(out, `${frame}-${theme}.png`);
    const url = `${pathToFileURL(html).href}?frame=${encodeURIComponent(frame)}&theme=${theme}`;
    // Animations (the sweeping line, key pop-in) are captured 1.6 s in, after every entrance has finished.
    const run = spawnSync(process.execPath, [join(HERE, 'shoot.mjs'), url, file, '--w=412', '--h=917', '--scale=2.625', '--wait=1600'],
      {encoding: 'utf8', env: {...process.env, SHOOT_TMP: process.env.SHOOT_TMP || join(REPO, 'out')}});
    let report = null;
    try { report = JSON.parse(run.stdout.trim().split('\n').pop()); } catch { /* reported below */ }
    if (run.status !== 0 || !report || report.ready !== '1' || report.errors.length) {
      failed++;
      console.error(`FAIL ${frame}-${theme}: status ${run.status} ${run.stderr.slice(-400)} ${run.stdout.slice(-400)}`);
      continue;
    }
    bytes += statSync(file).size;
    console.log(`${frame}-${theme}.png`);
  }
}
console.log(JSON.stringify({frames: frames.length, themes, bytes, failed}));
process.exit(failed ? 1 : 0);
