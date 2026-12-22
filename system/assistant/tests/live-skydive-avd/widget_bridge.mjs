#!/usr/bin/env node
/**
 * Mac mini LiveOS Skydive -> DeepSeek V4.1 Flash -> incremental MDX -> Pixel 9 FloatService bridge.
 *
 * Launch safely with DeepSeek credentials inherited in-process (never logged or written to disk):
 *   node --env-file="/Users/haipro/Library/Application Support/DSH-UniAPI/home/deepseek-official.env" \
 *     widget_bridge.mjs --host 0.0.0.0 --port 18095 --serial 192.168.1.10:5555
 */
import http from 'node:http';
import net from 'node:net';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import readline from 'node:readline';
import { execFile, spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';

const execFileAsync = promisify(execFile);
const HERE = path.dirname(fileURLToPath(import.meta.url));

const HOST_PKG = 'org.haipro.liveos.floatqa';
const MARK = Buffer.from('\n;globalThis.__liveFloatRegister(');
const END = Buffer.from('});\n');
const MAX_SPLIT_BYTES = 256 * 1024;
const MAX_HTML_BYTES = 512 * 1024;
const MAX_ICON_BYTES = 256;
const MAX_SLOT_IMAGES_BYTES = 512 * 1024;
const MAX_PIN_SLOT_IMAGES_BYTES = 160 * 1024;
const MAX_SLOTS = 4;
const SLOT_BOX_MARGIN = 0.03;
const SLOT_CROP_MAX_EDGE = 280;
const SLOT_CROP_QUALITY = 80;
const VISION_MAX_EDGE = 1280;
const VISION_JPEG_QUALITY = 75;
const SCREENCAP_TIMEOUT_MS = 5000;
const VISION_TIMEOUT_MS = 10000;
const SLOT_ID_RE = /^[A-Za-z0-9_-]{1,32}$/;
const DATA_IMAGE_URI_RE = /^data:image\/(?:jpeg|jpg|png|webp);base64,[A-Za-z0-9+/=]+$/;
const PNG_SIG = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
const DEEPSEEK_URL = 'https://api.deepseek.com/chat/completions';
const DEEPSEEK_MODEL = 'deepseek-flash';
const HTML_ENGINE_RE = /画板|绘画|画画|涂鸦|手绘|草稿纸|白板|写字板|练字|签名|签字|你画我猜|小?游戏|贪吃蛇|俄罗斯方块|扫雷|井字棋|五子棋|2048|打砖块|弹球|飞鸟|跳一跳|记忆翻牌|连连看|迷宫|华容道|数独|物理|粒子|烟花|星空|波形|声波|引力|弹簧|单摆|抛体|折射|干涉|模拟|流体|万花筒|分形|几何动画|旋转立方|钢琴|电子琴|木琴|鼓机|架子鼓|节拍器|调音器|和弦|音频|合成器|音乐|弹奏|计时器?|秒表|倒计时|番茄钟|沙漏|定时器|木鱼|拖拽|拖动排序|连线|自由布局|自由交互|调色盘|取色器|色轮|罗盘|指南针|水平仪|转盘|大转盘|抽签|骰子|硬币|网页|canvas|draw|sketch|paint|whiteboard|doodle|sign(?:ature)?|game|tetris|snake|pong|breakout|flappy|tic.?tac.?toe|gomoku|minesweeper|sudoku|puzzle|particle|physics|pendulum|spring|gravity|fluid|fractal|kaleidoscope|wave|orbital|simulation|animation|piano|keyboard|drum|metronome|tuner|chord|beat\s*maker|sequencer|synth|music|sound|stopwatch|timer|countdown|pomodoro|drag.?and.?drop|color.?picker|wheel|spinner|dice|compass|\b3d\b|\bhtml\b|\bsvg\b/i;
const DEFAULT_QA_ROOT = path.join(
  process.env.HOME || '',
  'haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop/float-qa',
);
const LINE_RE = /^[ \t]*([^\W\d_][\w-]{0,30})[ \t]*[:：][ \t]*/gm;
const DEFAULT_OHLC = [
  [99, 102, 98, 101],
  [101, 104, 100, 103],
  [103, 105, 101, 102],
  [102, 104, 99, 100],
  [100, 103, 99, 102],
  [102, 103, 97, 98],
  [98, 101, 97, 100],
];

function parseArgs(argv) {
  const opts = {
    host: '0.0.0.0',
    port: 18095,
    serial: process.env.ANDROID_SERIAL || '192.168.1.10:5555',
    qaRoot: DEFAULT_QA_ROOT,
    prefix: null,
  };
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    if (a === '--host') opts.host = argv[++i];
    else if (a === '--port') opts.port = Number(argv[++i]);
    else if (a === '--serial') opts.serial = argv[++i];
    else if (a === '--qa-root') opts.qaRoot = argv[++i];
    else if (a === '--prefix') opts.prefix = argv[++i];
    else throw new Error(`Unknown flag: ${a}`);
  }
  if (!Number.isInteger(opts.port) || opts.port < 1 || opts.port > 65535) {
    throw new Error(`Invalid port: ${opts.port}`);
  }
  if (!/^[A-Za-z0-9._:-]+$/.test(opts.serial)) {
    throw new Error(`Invalid ADB serial: ${opts.serial}`);
  }
  return opts;
}

function getApiKey() {
  const key = (process.env.DEEPSEEK_API_KEY || '').trim();
  if (!key || /\s/.test(key)) {
    throw new Error('DEEPSEEK_API_KEY is missing or invalid. Start with --env-file=.../deepseek-official.env.');
  }
  return key;
}

function resolvePrefix(qaRoot, explicit) {
  if (explicit) {
    if (!fs.existsSync(explicit)) throw new Error(`Prefix not found: ${explicit}`);
    return explicit;
  }
  for (const rel of [
    'action-scenes/prefix.js',
    'multi-fit/prefix.js',
    'short-fit/prefix.js',
    'short-delta/prefix.js',
    'prefix.js',
  ]) {
    const candidate = path.join(qaRoot, rel);
    if (fs.existsSync(candidate)) return candidate;
  }
  throw new Error(`No prefix.js found under ${qaRoot}`);
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function sha256(buf) {
  return crypto.createHash('sha256').update(buf).digest();
}

function stripHtmlFences(text) {
  return String(text || '')
    .trim()
    .replace(/^```(?:html|htm)?\s*\n?/i, '')
    .replace(/\n?```\s*$/i, '')
    .trim();
}

function extractAndValidateHtml(rawText) {
  let html = stripHtmlFences(rawText);
  if (!html) throw new Error('Empty HTML output.');
  const docStart = html.search(/<!doctype\s+html\b|<html\b/i);
  if (docStart > 0) html = html.slice(docStart).trim();
  const docEnd = html.search(/<\/html\s*>/i);
  if (docEnd >= 0) html = html.slice(0, docEnd + html.slice(docEnd).indexOf('>') + 1).trim();
  if (!/<(?:html|body|canvas|svg|div|main|section|script|style)\b/i.test(html)) {
    throw new Error('Missing HTML document markup.');
  }
  const byteLen = Buffer.byteLength(html, 'utf8');
  if (byteLen > MAX_HTML_BYTES) {
    throw new Error(`HTML exceeds ${MAX_HTML_BYTES} bytes (${byteLen}).`);
  }
  if (/<script\b[^>]*\bsrc\s*=\s*["']?https?:\/\//i.test(html) ||
      /<link\b[^>]*\bhref\s*=\s*["']?https?:\/\//i.test(html)) {
    throw new Error('External CDN script/link is forbidden; inline all CSS and JS.');
  }
  if (!/<!doctype\s+html\b/i.test(html) && !/<html\b/i.test(html)) {
    html = `<!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no"><style>html,body{background:transparent;margin:0;padding:0;}</style></head><body>${html}</body></html>`;
  }
  return html;
}

function detectEngine(body, label, request, savedPin = null) {
  const explicit = typeof body.engine === 'string' ? body.engine.trim().toLowerCase() : '';
  if (explicit === 'html' || explicit === 'webview' || explicit === 'canvas') return 'html';
  if (explicit === 'rn' || explicit === 'mdx') return 'rn';
  if (typeof body.html === 'string' && body.html.trim()) return 'html';
  if (savedPin?.engine === 'html' && typeof savedPin.html === 'string' && savedPin.html.trim()) return 'html';
  if (body.case === 'short' || body.actionViews === false) return 'rn';
  return HTML_ENGINE_RE.test(`${label} ${request}`) ? 'html' : 'rn';
}

function stripFences(text) {
  return String(text || '')
    .trim()
    .replace(/^```(?:mdx|jsx|tsx)?\s*\n/, '')
    .replace(/\n```\s*$/, '')
    .trim();
}

function normalizeIconMatrix(raw) {
  if (typeof raw !== 'string') return null;
  let cleaned = raw.trim().replace(/^["'`]+|["'`]+$/g, '').trim();
  if (!cleaned || cleaned.length > 512) return null;
  // Support '/', '|', or newline row separators, ignoring whitespace around delimiters.
  const parts = cleaned
    .split(/\s*(?:\/|\||\r?\n)\s*/)
    .map((row) => row.trim().replace(/\s+/g, ''))
    .filter(Boolean);
  if (parts.length !== 8) return null;
  let litCount = 0;
  const rows = [];
  for (const row of parts) {
    if (row.length !== 8) return null;
    let out = '';
    for (let i = 0; i < 8; i += 1) {
      const ch = row[i];
      if (ch === '.' || ch === '0' || ch === '_') out += '.';
      else if (ch === '#' || ch === 'X' || ch === 'x' || ch === '1') { out += '#'; litCount += 1; }
      else if (ch === '*' || ch === 'o' || ch === 'O' || ch === '!' || ch === '2') { out += '*'; litCount += 1; }
      else return null;
    }
    rows.push(out);
  }
  if (litCount === 0) return null;
  return rows.join('/');
}

function extractAndStripRnIcon(raw) {
  const cleaned = stripFences(raw);
  const m = cleaned.match(/^[ \t]*icon[ \t]*[:：][ \t]*([^\r\n]+)(?:\r?\n|$)/i);
  if (!m) return { iconMatrix: null, text: cleaned };
  const iconMatrix = normalizeIconMatrix(m[1]);
  const text = (cleaned.slice(0, m.index) + cleaned.slice(m.index + m[0].length)).trim();
  return { iconMatrix, text };
}

function extractHtmlIcon(raw) {
  const head = stripHtmlFences(raw).slice(0, 600);
  const m = head.match(/<!--\s*icon\s*[:：]\s*([^>]*?)-->/i);
  if (!m) return null;
  return normalizeIconMatrix(m[1]);
}

function unquoteAttr(val) {
  const s = String(val || '').trim();
  if ((s.startsWith('"') && s.endsWith('"')) || (s.startsWith("'") && s.endsWith("'"))) {
    return s.slice(1, -1).trim();
  }
  return s;
}

function parseTagAttrs(attrText) {
  const attrs = {};
  const re = /([A-Za-z_:][\w:.-]*)\s*=\s*(?:\{\s*(?:"([^"]*)"|'([^']*)')\s*\}|"([^"]*)"|'([^']*)')/g;
  let m;
  while ((m = re.exec(attrText)) !== null) {
    const key = m[1];
    const val = m[2] ?? m[3] ?? m[4] ?? m[5] ?? '';
    attrs[key] = val.trim();
  }
  return attrs;
}

function extractRnSlots(input, limit = MAX_SLOTS) {
  const combined = typeof input === 'string'
    ? input
    : input && typeof input === 'object'
      ? Object.values(input).filter((v) => typeof v === 'string').join('\n')
      : '';
  if (!combined || !combined.includes('SlotImage')) return [];
  const slots = [];
  const seen = new Set();
  const re = /<SlotImage\b([^>]*?)(?:\/>|>)/g;
  let m;
  while ((m = re.exec(combined)) !== null && slots.length < limit) {
    const attrs = parseTagAttrs(m[1]);
    const id = unquoteAttr(attrs.id);
    const query = unquoteAttr(attrs.query);
    if (!SLOT_ID_RE.test(id) || !query || seen.has(id)) continue;
    seen.add(id);
    slots.push({ id, query: query.slice(0, 80) });
  }
  return slots;
}

function extractHtmlSlots(html, limit = MAX_SLOTS) {
  const text = String(html || '');
  if (!text) return [];
  const slots = [];
  const seen = new Set();
  const push = (idRaw, queryRaw) => {
    if (slots.length >= limit) return;
    const id = unquoteAttr(idRaw);
    const query = unquoteAttr(queryRaw);
    if (!SLOT_ID_RE.test(id) || !query || seen.has(id)) return;
    // Ignore obvious JS template/placeholder expressions like ${...}.
    if (query.includes('${') || query.includes("'+") || query.includes('"+')) return;
    seen.add(id);
    slots.push({ id, query: query.slice(0, 80) });
  };

  // 1) Optional explicit metadata comment: <!-- slots: [{"id":"egg","query":"煮鸡蛋"}] -->
  const metaRe = /<!--\s*slots\s*[:：]\s*(\[[\s\S]*?\])\s*-->/gi;
  let mm;
  while ((mm = metaRe.exec(text)) !== null && slots.length < limit) {
    try {
      const arr = JSON.parse(mm[1]);
      if (Array.isArray(arr)) {
        for (const item of arr) push(item?.id ?? item?.slot, item?.query);
      }
    } catch {}
  }

  // 2) Static HTML attributes in any order: <img data-slot="egg" data-query="煮鸡蛋" />
  if (/data-slot\s*=/i.test(text) && slots.length < limit) {
    const re = /<[A-Za-z][A-Za-z0-9-]*\b([^>]*?\bdata-slot\s*=[^>]*)>/gi;
    let m;
    while ((m = re.exec(text)) !== null && slots.length < limit) {
      const attrs = parseTagAttrs(m[1]);
      push(attrs['data-slot'], attrs['data-query'] || attrs.alt || attrs.title);
    }
  }

  // 3) Dynamic JS-rendered templates referencing data-slot with array objects ({id:'egg', query:'煮鸡蛋'}).
  if (slots.length < limit && /data-slot|dataset\.slot/i.test(text)) {
    const scriptBlocks = text.match(/<script\b[^>]*>[\s\S]*?<\/script>/gi) || [];
    for (const block of scriptBlocks) {
      const objRe = /\{[^{}]*\}/g;
      let om;
      while ((om = objRe.exec(block)) !== null && slots.length < limit) {
        const obj = om[0];
        const idMatch = obj.match(/\b(?:id|slot)\s*:\s*(?:"([^"]+)"|'([^']+)')/);
        const qMatch = obj.match(/\bquery\s*:\s*(?:"([^"]+)"|'([^']+)')/);
        if (idMatch && qMatch) {
          push(idMatch[1] ?? idMatch[2], qMatch[1] ?? qMatch[2]);
        }
      }
    }
  }

  return slots;
}

function clampSlotBox(box, marginRatio = SLOT_BOX_MARGIN) {
  if (!Array.isArray(box) || box.length !== 4) return null;
  const nums = box.map((n) => Number(n));
  if (nums.some((n) => !Number.isFinite(n))) return null;
  let [ymin, xmin, ymax, xmax] = nums;
  ymin = Math.max(0, Math.min(1000, ymin));
  xmin = Math.max(0, Math.min(1000, xmin));
  ymax = Math.max(0, Math.min(1000, ymax));
  xmax = Math.max(0, Math.min(1000, xmax));
  const h = ymax - ymin;
  const w = xmax - xmin;
  if (h < 10 || w < 10) return null;
  const padY = h * Math.max(0, marginRatio);
  const padX = w * Math.max(0, marginRatio);
  return [
    Math.max(0, Math.floor(ymin - padY)),
    Math.max(0, Math.floor(xmin - padX)),
    Math.min(1000, Math.ceil(ymax + padY)),
    Math.min(1000, Math.ceil(xmax + padX)),
  ];
}

function sanitizeSlotImagesPayload(raw) {
  if (!raw || typeof raw !== 'object') return null;
  const images = {};
  if (raw.images && typeof raw.images === 'object' && !Array.isArray(raw.images)) {
    for (const [k, v] of Object.entries(raw.images)) {
      if (Object.keys(images).length >= 8) break;
      if (!SLOT_ID_RE.test(k)) continue;
      if (typeof v !== 'string' || v.length > 256 * 1024 || !DATA_IMAGE_URI_RE.test(v)) continue;
      images[k] = v;
    }
  }
  const missing = [];
  const seenMissing = new Set();
  if (Array.isArray(raw.missing)) {
    for (const k of raw.missing) {
      if (missing.length >= 8) break;
      if (typeof k !== 'string' || !SLOT_ID_RE.test(k)) continue;
      if (Object.prototype.hasOwnProperty.call(images, k) || seenMissing.has(k)) continue;
      seenMissing.add(k);
      missing.push(k);
    }
  }
  if (!Object.keys(images).length && !missing.length) return null;
  return { images, missing };
}

function encodeSlotImagesFrame(slot, turn, rawPayload) {
  if (!Number.isInteger(slot) || slot < 0 || slot > 3) {
    throw new Error(`Invalid slot index: ${slot}`);
  }
  if (!Number.isInteger(turn) || turn < 1 || turn > 1_000_000) {
    throw new Error(`Invalid turn: ${turn}`);
  }
  const payload = sanitizeSlotImagesPayload(rawPayload);
  if (!payload) return null;
  const jsonBuf = Buffer.from(JSON.stringify(payload), 'utf8');
  if (jsonBuf.length < 1 || jsonBuf.length > MAX_SLOT_IMAGES_BYTES) {
    throw new Error(`Slot images payload exceeds ${MAX_SLOT_IMAGES_BYTES} bytes (${jsonBuf.length})`);
  }
  const hdr = Buffer.alloc(16);
  hdr.writeInt32BE(-4, 0);
  hdr.writeInt32BE(slot, 4);
  hdr.writeInt32BE(turn, 8);
  hdr.writeInt32BE(jsonBuf.length, 12);
  return {
    buf: Buffer.concat([hdr, jsonBuf]),
    payload,
    jsonBytes: jsonBuf.length,
    imageCount: Object.keys(payload.images).length,
    missingCount: payload.missing.length,
  };
}

function runPythonBuffer(script, args, inputBuf, timeoutMs = 8000) {
  return new Promise((resolve, reject) => {
    const child = spawn('python3', ['-c', script, ...args], {
      stdio: ['pipe', 'pipe', 'pipe'],
    });
    const out = [];
    const err = [];
    let done = false;
    const timer = setTimeout(() => {
      if (!done) {
        done = true;
        child.kill('SIGKILL');
        reject(new Error('python3 image helper timed out'));
      }
    }, timeoutMs);
    child.stdout.on('data', (c) => out.push(c));
    child.stderr.on('data', (c) => err.push(c));
    child.on('error', (e) => {
      if (!done) {
        done = true;
        clearTimeout(timer);
        reject(e);
      }
    });
    child.on('close', (code) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      if (code !== 0) {
        reject(new Error(`python3 image helper failed (${code}): ${Buffer.concat(err).toString('utf8').trim().slice(0, 240)}`));
        return;
      }
      resolve(Buffer.concat(out));
    });
    if (inputBuf) child.stdin.write(inputBuf);
    child.stdin.end();
  });
}

const PY_PREPARE_VISION = `
import io, sys
from PIL import Image
max_edge = int(sys.argv[1])
quality = int(sys.argv[2])
img = Image.open(io.BytesIO(sys.stdin.buffer.read())).convert("RGB")
img.thumbnail((max_edge, max_edge), Image.Resampling.LANCZOS)
out = io.BytesIO()
img.save(out, format="JPEG", quality=quality, optimize=True)
sys.stdout.buffer.write(out.getvalue())
`;

const PY_CROP_SLOTS = `
import base64, io, json, math, sys
from PIL import Image
spec = json.loads(sys.argv[1])
max_edge = int(sys.argv[2])
quality = int(sys.argv[3])
img = Image.open(io.BytesIO(sys.stdin.buffer.read())).convert("RGB")
w, h = img.size
images = {}
sizes = {}
missing = []
for item in spec:
    sid = item["id"]
    ymin, xmin, ymax, xmax = item["box"]
    left = max(0, min(w - 1, math.floor(xmin / 1000.0 * w)))
    top = max(0, min(h - 1, math.floor(ymin / 1000.0 * h)))
    right = max(left + 1, min(w, math.ceil(xmax / 1000.0 * w)))
    bottom = max(top + 1, min(h, math.ceil(ymax / 1000.0 * h)))
    if right - left < 8 or bottom - top < 8:
        missing.append(sid)
        continue
    crop = img.crop((left, top, right, bottom))
    crop.thumbnail((max_edge, max_edge), Image.Resampling.LANCZOS)
    buf = io.BytesIO()
    crop.save(buf, format="JPEG", quality=quality, optimize=True)
    raw = buf.getvalue()
    sizes[sid] = len(raw)
    images[sid] = "data:image/jpeg;base64," + base64.b64encode(raw).decode("ascii")
sys.stdout.write(json.dumps({"images": images, "sizes": sizes, "missing": missing}))
`;

async function prepareVisionJpeg(pngBuf, maxEdge = VISION_MAX_EDGE, quality = VISION_JPEG_QUALITY) {
  return runPythonBuffer(PY_PREPARE_VISION, [String(maxEdge), String(quality)], pngBuf, 6000);
}

async function cropSlotsFromPng(pngBuf, boxes, maxEdge = SLOT_CROP_MAX_EDGE, quality = SLOT_CROP_QUALITY) {
  if (!boxes.length) return { images: {}, sizes: {}, missing: [] };
  const raw = await runPythonBuffer(
    PY_CROP_SLOTS,
    [JSON.stringify(boxes), String(maxEdge), String(quality)],
    pngBuf,
    8000,
  );
  return JSON.parse(raw.toString('utf8'));
}

async function callDeepSeekVisionBoxes(apiKey, visionJpegBuf, slots, signal = null, timeoutMs = VISION_TIMEOUT_MS) {
  const t0 = performance.now();
  const controller = new AbortController();
  const onParentAbort = () => controller.abort(signal?.reason);
  if (signal) {
    if (signal.aborted) throw new Error('ABORTED');
    signal.addEventListener('abort', onParentAbort, { once: true });
  }
  const timer = setTimeout(() => controller.abort(new Error('VISION_TIMEOUT')), timeoutMs);
  try {
    const queryList = slots.map((s) => ({ id: s.id, query: s.query }));
    const promptText =
      '你是手机屏幕视觉定位器。请在这张手机截图中定位下列实物/元素（紧贴物体边缘，不要包含大面积无关文字或空白）。\n' +
      '只返回 JSON：{"slots":[{"id":string,"found":boolean,"box":[ymin,xmin,ymax,xmax]}]}\n' +
      '其中坐标是 0 到 1000 的归一化整数（0=上/左，1000=下/右）。' +
      '如果画面中不存在、太模糊或无法确定该物体，必须返回 found:false 且 box:[0,0,0,0]。\n' +
      `待定位清单：${JSON.stringify(queryList)}`;
    const res = await fetch(DEEPSEEK_URL, {
      method: 'POST',
      signal: controller.signal,
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${apiKey}`,
      },
      body: JSON.stringify({
        model: DEEPSEEK_MODEL,
        thinking: { type: 'disabled' },
        temperature: 0,
        max_tokens: 400,
        response_format: { type: 'json_object' },
        messages: [{
          role: 'user',
          content: [
            { type: 'text', text: promptText },
            {
              type: 'image_url',
              image_url: { url: `data:image/jpeg;base64,${visionJpegBuf.toString('base64')}` },
            },
          ],
        }],
      }),
    });
    if (!res.ok) {
      throw new Error(`DeepSeek Vision HTTP ${res.status}: ${(await res.text()).slice(0, 240)}`);
    }
    const json = await res.json();
    const rawContent = String(json.choices?.[0]?.message?.content || '').trim();
    const stripped = rawContent.replace(/^```(?:json)?\s*\n?/i, '').replace(/\n?```\s*$/i, '').trim();
    const parsed = JSON.parse(stripped);
    const items = Array.isArray(parsed?.slots) ? parsed.slots : [];
    const byId = new Map();
    for (const item of items) {
      if (item && typeof item.id === 'string' && !byId.has(item.id)) byId.set(item.id, item);
    }
    const found = [];
    const missing = [];
    for (const slot of slots) {
      const hit = byId.get(slot.id);
      const clamped = hit?.found ? clampSlotBox(hit.box) : null;
      if (clamped) found.push({ id: slot.id, box: clamped });
      else missing.push(slot.id);
    }
    return {
      found,
      missing,
      model: json.model || DEEPSEEK_MODEL,
      usage: json.usage || null,
      visionMs: Math.round(performance.now() - t0),
    };
  } finally {
    clearTimeout(timer);
    if (signal) signal.removeEventListener('abort', onParentAbort);
  }
}

function parseRegions(raw, complete) {
  let text = String(raw || '').replace(
    /^([^\n]+?:[ \t]*<View\b[^\n]*?<\/Text>)[ \t]*\r?\n[ \t]*[^\W\d_][\w-]{0,30}[ \t]*[:：][ \t]*(<Scrub\b[^\n]*?\/>)[ \t]*(?:\r?\n[ \t]*)?<\/View>[ \t]*$/gm,
    '$1$2</View>',
  );
  LINE_RE.lastIndex = 0;
  const matches = [];
  let m;
  while ((m = LINE_RE.exec(text)) !== null) {
    matches.push({ start: m.index, end: m.index + m[0].length, key: m[1] });
  }
  if (!matches.length || text.slice(0, matches[0].start).trim()) {
    if (complete) throw new Error('Each line needs a name: followed by JSX.');
    return {};
  }
  const result = {};
  for (let i = 0; i < matches.length; i += 1) {
    const cur = matches[i];
    const last = i === matches.length - 1;
    if (last && !complete && !text.endsWith('\n')) break;
    const nextStart = last ? text.length : matches[i + 1].start;
    const part = text.slice(cur.end, nextStart).trim();
    if (!part.startsWith('<') || !part.endsWith('>')) {
      if (complete) throw new Error(`Incomplete JSX in ${cur.key}`);
      break;
    }
    if (
      Object.prototype.hasOwnProperty.call(result, cur.key) ||
      cur.key === 'constructor' ||
      cur.key === 'prototype' ||
      Object.keys(result).length >= 24
    ) {
      throw new Error('Use each distinct region name only once.');
    }
    result[cur.key] = part;
  }
  return result;
}

function bindRegion(source, ohlc = DEFAULT_OHLC) {
  let out = source.replace(
    /(<Text(?:\s[^<>]*)?>)([^<>{}\n]*ui\.p[^<>{}\n]*)<\/Text>/g,
    (_, open, body) => `${open}${body.replace(/(?<![A-Za-z0-9_$.])ui\.p(?![A-Za-z0-9_$.])/g, '{ui.p}')}</Text>`,
  );
  out = out.replace(/(?<=<\/Text>)[ \t]*\r?\n[ \t]*(?=<Next\b)/g, '');
  out = out.replace(
    /<Next\s*>([^<>{}&\n]+)<\/Next>/g,
    (_, label) => `<Next label={${JSON.stringify(label.trim())}} />`,
  );
  out = out.replace(/(<Next\s+)question(\s*=\s*["'])/g, '$1label$2');
  return out.replace(
    /(\bdata\s*=\s*\{)\s*ui\.ohlc\s*\}/g,
    (_, lead) => `${lead}${JSON.stringify(ohlc)}}`,
  );
}

function extractScrubBounds(regions) {
  for (const src of Object.values(regions)) {
    const scrub = src.match(/<Scrub\b[^>]*>/);
    if (!scrub) continue;
    const tag = scrub[0];
    const minMatch = tag.match(/\bmin\s*=\s*\{\s*(-?\d+(?:\.\d+)?)\s*\}/);
    const maxMatch = tag.match(/\bmax\s*=\s*\{\s*(-?\d+(?:\.\d+)?)\s*\}/);
    if (minMatch && maxMatch) {
      const min = Number(minMatch[1]);
      const max = Number(maxMatch[1]);
      if (Number.isFinite(min) && Number.isFinite(max) && max > min) {
        return { min, max };
      }
    }
  }
  return null;
}

function inferStart(explicitStart, regions) {
  const bounds = extractScrubBounds(regions);
  if (typeof explicitStart === 'number' && Number.isFinite(explicitStart)) {
    if (bounds) return Math.round(Math.min(bounds.max, Math.max(bounds.min, explicitStart)));
    return Math.round(explicitStart);
  }
  if (bounds) return Math.round((bounds.min + bounds.max) / 2);
  return 50;
}

function buildPatch(slot, turn, pending, changes, initial, footerKeys = []) {
  const members = Object.entries(changes).map(
    ([k, buf]) => Buffer.concat([Buffer.from(`${JSON.stringify(k)}:`), buf]),
  );
  return Buffer.concat([
    Buffer.from(`\n;globalThis.__liveFloatMount(${slot},function(React,require,exports){exports.initial=${Math.round(initial)};exports.footer=${JSON.stringify(footerKeys)};exports.regions={`),
    ...members.flatMap((m, i) => (i === 0 ? [m] : [Buffer.from(','), m])),
    Buffer.from(`};},${pending ? 'true' : 'false'},${turn},null,true);\n`),
  ]);
}

function splitIncrementalBatches(srcMap) {
  const partials = [];
  const finals = [];
  for (const [k, v] of Object.entries(srcMap)) {
    if (v.includes('<Next')) finals.push(k);
    else partials.push(k);
  }
  if (!finals.length && partials.length) {
    finals.push(partials.pop());
  }
  return { partials, finals };
}

class RegionCompiler {
  constructor(prefixPath) {
    this.prefixPath = prefixPath;
    this.header = fs.readFileSync(prefixPath);
    this.cache = new Map();
    this.proc = null;
    this.rl = null;
    this.pending = [];
    this.readyPromise = null;
    this.queue = Promise.resolve();
  }

  async ensureStarted() {
    if (this.proc && !this.proc.killed && this.proc.exitCode === null) {
      return this.readyPromise;
    }
    this.proc = spawn(process.execPath, [path.join(HERE, 'float-js/compile.mjs'), this.prefixPath, '--turns'], {
      stdio: ['pipe', 'pipe', 'pipe'],
    });
    this.rl = readline.createInterface({ input: this.proc.stdout });
    const stderrChunks = [];
    this.proc.stderr.on('data', (chunk) => {
      if (stderrChunks.length < 16) stderrChunks.push(chunk.toString('utf8'));
    });

    this.readyPromise = new Promise((resolve, reject) => {
      let settled = false;
      const timer = setTimeout(() => {
        if (!settled) {
          settled = true;
          reject(new Error('compile.mjs READY timeout'));
        }
      }, 15000);
      this.rl.on('line', (line) => {
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          if (line.trim() === 'READY') resolve();
          else reject(new Error(`compile.mjs not ready: ${line}`));
          return;
        }
        const waiter = this.pending.shift();
        if (waiter) {
          clearTimeout(waiter.timer);
          waiter.resolve(line);
        }
      });
      this.proc.on('exit', (code) => {
        const errText = stderrChunks.join('').trim().slice(0, 300);
        const err = new Error(`compile.mjs exited (${code})${errText ? `: ${errText}` : ''}`);
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          reject(err);
        }
        while (this.pending.length) {
          const waiter = this.pending.shift();
          clearTimeout(waiter.timer);
          waiter.reject(err);
        }
        this.proc = null;
      });
    });
    return this.readyPromise;
  }

  compile(source, start) {
    const task = this.queue.then(() => this._compileUnlocked(source, start));
    this.queue = task.catch(() => {});
    return task;
  }

  async _compileUnlocked(source, start) {
    const normStart = Math.round(Number.isFinite(start) ? start : 50);
    const cacheKey = `${normStart}\0${source}`;
    if (this.cache.has(cacheKey)) return this.cache.get(cacheKey);
    await this.ensureStarted();
    const hasOwnPageHook = /^\s*export\s+function\s+usePage\s*\(/.test(source);
    const bound = bindRegion(source);
    const wrapped = hasOwnPageHook
      ? bound
      : `export function usePage(){const [p,setP]=useState(${normStart});return {p,setP}}\n\n<View style={{paddingHorizontal:18}}>${bound}</View>`;
    const linePromise = new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        const idx = this.pending.findIndex((w) => w.timer === timer);
        if (idx >= 0) this.pending.splice(idx, 1);
        reject(new Error('compile.mjs compile timeout'));
      }, 15000);
      this.pending.push({ resolve, reject, timer });
    });
    this.proc.stdin.write(
      `${JSON.stringify({ source: wrapped, stream: 'partial', state: {}, region: !hasOwnPageHook })}\n`,
    );
    const line = await linePromise;
    const result = JSON.parse(line);
    if (result.issue) throw new Error(result.issue);
    const bundle = Buffer.concat([this.header, Buffer.from(result.module, 'utf8')]);
    const first = bundle.indexOf(MARK);
    const second = first >= 0 ? bundle.indexOf(MARK, first + MARK.length) : -1;
    if (first < 0 || second >= 0 || !bundle.subarray(bundle.length - END.length).equals(END)) {
      throw new Error('Unexpected region module wrapper');
    }
    const body = Buffer.concat([bundle.subarray(first + MARK.length, bundle.length - END.length), Buffer.from('}')]);
    if (this.cache.size > 512) this.cache.clear();
    this.cache.set(cacheKey, body);
    return body;
  }

  close() {
    if (this.proc) {
      try { this.proc.stdin.end(); } catch {}
      try { this.proc.kill('SIGTERM'); } catch {}
      this.proc = null;
    }
  }
}

async function compileValidatedRegions(rawText, nextTurn, mountedSrc, start, compiler, alreadySent = false) {
  const { iconMatrix, text: cleaned } = extractAndStripRnIcon(rawText);
  const parsed = parseRegions(cleaned, true);
  if (!Object.keys(parsed).length) throw new Error('No named regions produced.');
  const controls = Object.entries(mountedSrc)
    .filter(([, v]) => v.includes('<Scrub'))
    .map(([k]) => k);
  const effectiveStart = nextTurn === 1 ? inferStart(start, parsed) : Math.round(start);
  const finalSrc = {};
  const finalMod = {};
  for (const [k, v] of Object.entries(parsed)) {
    if (nextTurn > 1 && controls.includes(k)) continue;
    if (mountedSrc[k] === v) continue;
    finalMod[k] = await compiler.compile(v, effectiveStart);
    finalSrc[k] = v;
  }
  const merged = { ...mountedSrc, ...finalSrc };
  if (!Object.keys(merged).length) {
    throw new Error('No regions produced.');
  }
  if (!Object.keys(finalMod).length && !alreadySent) {
    throw new Error('No updated regions produced.');
  }
  return { finalSrc, finalMod, start: effectiveStart, cleaned, iconMatrix };
}

async function streamDeepSeekChat(apiKey, messages, onCompletePrefix, signal, maxTokens = 1800) {
  const tStart = performance.now();
  let ttftMs = null;
  let reportedModel = null;
  const res = await fetch(DEEPSEEK_URL, {
    method: 'POST',
    signal,
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${apiKey}`,
      Accept: 'text/event-stream',
    },
    body: JSON.stringify({
      model: DEEPSEEK_MODEL,
      stream: true,
      thinking: { type: 'disabled' },
      temperature: 0.12,
      max_tokens: maxTokens,
      messages,
    }),
  });
  if (!res.ok) {
    const detail = (await res.text()).slice(0, 300);
    throw new Error(`DeepSeek API HTTP ${res.status}: ${detail}`);
  }
  const decoder = new TextDecoder('utf-8');
  let sseBuf = '';
  let lineBuf = '';
  let full = '';
  for await (const chunk of res.body) {
    sseBuf += decoder.decode(chunk, { stream: true });
    let nl;
    while ((nl = sseBuf.indexOf('\n')) >= 0) {
      const rawLine = sseBuf.slice(0, nl).trim();
      sseBuf = sseBuf.slice(nl + 1);
      if (!rawLine.startsWith('data:')) continue;
      const data = rawLine.slice(5).trim();
      if (!data || data === '[DONE]') continue;
      let payload;
      try {
        payload = JSON.parse(data);
      } catch {
        continue;
      }
      if (typeof payload.model === 'string' && payload.model) {
        reportedModel = payload.model;
        if (!payload.model.toLowerCase().includes('flash')) {
          throw new Error(`Unexpected DeepSeek response model: ${payload.model}`);
        }
      }
      const delta = payload.choices?.[0]?.delta?.content;
      if (typeof delta !== 'string' || !delta) continue;
      if (ttftMs === null) ttftMs = Math.round(performance.now() - tStart);
      full += delta;
      lineBuf += delta;
      const lastNl = lineBuf.lastIndexOf('\n');
      if (lastNl >= 0) {
        const trailing = lineBuf.length - (lastNl + 1);
        const prefix = full.slice(0, full.length - trailing);
        lineBuf = lineBuf.slice(lastNl + 1);
        if (onCompletePrefix) await onCompletePrefix(prefix);
      }
    }
  }
  return {
    text: full,
    ttftMs,
    streamMs: Math.round(performance.now() - tStart),
    reportedModel,
  };
}

function buildHtmlSystemGuide() {
  return fs.readFileSync(path.join(HERE, 'float-js/html-widget.md'), 'utf8');
}

function buildHtmlTurnPrompt(nextTurn, clickedLabel, spec) {
  if (nextTurn === 1) {
    return `请为需求「${spec.label}」直接生成一个完整、离线可运行、通透极简的单文件 HTML5 互动微应用。第 1 行先输出 \`<!-- icon: 8行8字符用/分隔 -->\` 专属点阵图标（\`.\` 空白、\`#\` 主墨 #1B1B1B、\`*\` 橙色强调点 #FF5A1F），紧接着输出 HTML 文档（不要 markdown 代码块，不要外部 CDN，背景透明，默认紧凑 260–380px 高，初始化后调用 window.LiveFloat?.ready(Math.ceil(document.documentElement.scrollHeight))）。仅当当前需求明显受益于展示屏幕实物图（如食物/食材/菜品/商品/穿搭/局部参考图）时，可在合适位置放最多 4 个 \`<img data-slot="id" data-query="中文物体名" alt="中文物体名" style="width:64px;height:64px;border-radius:12px;object-fit:cover;background:rgba(0,0,0,0.06);" />\`（静态直出最优；若用 JS 循环渲染，请同时在对象中写明 \`id\` 与 \`query\` 字段；不要填 src，不要外部 URL；无需图片时完全不要放）：\n${spec.request}`;
  }
  return `用户点击了交互按钮「${clickedLabel}」。请基于当前需求「${spec.label}」返回升级/切换后的完整自包含 HTML5 单文件文档（仍保持背景透明、无外部 CDN、紧凑一屏、调用 window.LiveFloat?.ready(...)）。不要输出 markdown 代码块或解释。`;
}

function buildSystemGuide(actionViews) {
  const guidePath = path.join(HERE, actionViews ? 'float-js/action-views.md' : 'float-js/short-delta.md');
  const guide = fs.readFileSync(guidePath, 'utf8');
  return `${guide}\n\n注意：不要调用 publish 工具，首轮第 1 行可输出 \`icon: 8行×8字符用/分隔\` 点阵图标，随后直接输出按行命名的 MDX 区域（每行 \`区域名: <JSX>\`），不要输出 markdown 代码块、注释或额外解释。`;
}

function buildTurnUserPrompt(nextTurn, clickedLabel, mountedSrc, historyLabels, spec) {
  if (nextTurn === 1) {
    if (spec.actionViews) {
      return `${spec.request}\n第 1 行先输出一枚贴合主题的专属 8×8 点阵图标：\`icon: ......../..####../...\`（8 行以 \`/\` 分隔，每行 8 字符，\`.\` 空白、\`#\` 主墨 #1B1B1B、\`*\` 品牌橙 #FF5A1F 强调点 1–5 颗）。\n随后输出命名 MDX 区域（每行 \`区域名: <JSX>\`）：无白名单限制，也不强制要求 Scrub 或 Next！如需连续调节参数可放可选的 input 行（含简短数值 Text 和 <Scrub min={...} max={...} step={...} value={ui.p} onChange={ui.setP} />）；work 行设计干净通透的主视觉 View（不要套深色/黑色/彩色整块底板，默认紧凑约 180-230dp，善用 rgba(0,0,0,0.06) 12dp 浅灰内嵌块、rgba(0,0,0,0.08) 细分割线、克制单点强调色 #FF5A1F，可自由使用 Pressable、useState、ScrollView、TextInput 以及全部内置组件如 StatTile/RangeMeter/SegmentBar/InfoRow/StatusTag/TaskList/ChoiceSet/StepControl/Accordion/CardDeck/ScoreKeeper/SwitchRow/SlotImage 等）；仅当需求明显受益于屏幕实物裁图（食材/菜品/商品/穿搭等）时，最多放置 4 个 \`<SlotImage id="egg" query="煮鸡蛋" width={64} height={64} radius={12} />\`（无需图片时完全不声明）；如有后续 AI 切换操作可放可选的 q 行（<Next label="一个操作" />）。`;
    }
    return spec.request.replace(/\[\[.*?\]\]/, 'ui.ohlc（已绑定）');
  }
  const controls = Object.entries(mountedSrc)
    .filter(([, v]) => v.includes('<Scrub'))
    .map(([k]) => k);
  const replace = Object.keys(mountedSrc).filter((k) => !controls.includes(k));
  const payload = {
    click: clickedLabel,
    value: 'ui.p',
    keep: controls,
    replace,
    asked: historyLabels.slice(1),
  };
  const extra = spec.actionViews
    ? '只输出变动的 work（以及可选 q）区域，如有 input 保持不变；work 继续保持白底通透无整块彩底、一屏紧凑构图（180-260dp）。'
    : '只输出变动的区域，先回答，再给新问题。';
  return `${JSON.stringify(payload)}\n${extra}`;
}

class AdbDevice {
  constructor(serial) {
    this.serial = serial;
  }

  async run(args, { input = null, timeout = 15000, check = true, encoding = 'utf8' } = {}) {
    return new Promise((resolve, reject) => {
      const child = spawn('adb', ['-s', this.serial, ...args], {
        stdio: ['pipe', 'pipe', 'pipe'],
      });
      const out = [];
      const err = [];
      let done = false;
      const timer = setTimeout(() => {
        if (!done) {
          done = true;
          child.kill('SIGKILL');
          reject(new Error(`adb ${args.join(' ')} timed out`));
        }
      }, timeout);
      child.stdout.on('data', (c) => out.push(c));
      child.stderr.on('data', (c) => err.push(c));
      child.on('error', (e) => {
        if (!done) {
          done = true;
          clearTimeout(timer);
          reject(e);
        }
      });
      child.on('close', (code) => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        const stdoutBuf = Buffer.concat(out);
        const stderrText = Buffer.concat(err).toString('utf8').trim();
        if (check && code !== 0) {
          reject(new Error(`adb ${args.join(' ')} failed (${code}): ${stderrText || stdoutBuf.toString('utf8').trim()}`));
          return;
        }
        resolve(encoding === 'buffer' ? stdoutBuf : stdoutBuf.toString(encoding));
      });
      if (input !== null) {
        child.stdin.write(input);
      }
      child.stdin.end();
    });
  }

  async ensureReady() {
    let state = (await this.run(['get-state'], { check: false })).trim();
    if (state !== 'device' && this.serial.includes(':')) {
      await execFileAsync('adb', ['connect', this.serial], { timeout: 10000 }).catch(() => {});
      state = (await this.run(['get-state'], { check: false })).trim();
    }
    if (state !== 'device') {
      throw new Error(`Device ${this.serial} not ready (state=${state || 'offline'})`);
    }
    const pkgs = await this.run(['shell', 'pm', 'list', 'packages', HOST_PKG]);
    if (!pkgs.split(/\r?\n/).some((line) => line.trim() === `package:${HOST_PKG}`)) {
      throw new Error(`${HOST_PKG} is not installed on ${this.serial}`);
    }
    await this.run(['shell', 'cmd', 'appops', 'set', HOST_PKG, 'SYSTEM_ALERT_WINDOW', 'allow']);
    const power = await this.run(['shell', 'dumpsys', 'power']);
    if (!power.includes('mWakefulness=Awake')) {
      await this.run(['shell', 'input', 'keyevent', 'KEYCODE_WAKEUP']);
      await sleep(350);
    }
  }

  async read(name, { raw = false } = {}) {
    if (!/^[a-z0-9._-]+$/.test(name)) throw new Error(`Bad private filename: ${name}`);
    const text = (await this.run(['exec-out', `run-as ${HOST_PKG} cat files/${name} 2>/dev/null || true`])).trim();
    if (raw || !text) return text;
    return JSON.parse(text);
  }

  async write(name, data) {
    if (!/^[a-z0-9._-]+$/.test(name)) throw new Error(`Bad private filename: ${name}`);
    const payload = Buffer.isBuffer(data) ? data : Buffer.from(String(data), 'utf8');
    await this.run(
      ['shell', '-T', `run-as ${HOST_PKG} sh -c 'mkdir -p files && cd files && umask 077 && cat > ${name}.tmp && mv ${name}.tmp ${name}'`],
      { input: payload },
    );
  }

  async stopSession() {
    try {
      await this.run(['shell', 'run-as', HOST_PKG, 'touch', 'files/stop'], { check: false, timeout: 5000 });
      for (let i = 0; i < 30; i += 1) {
        if (!(await this.read('armed', { raw: true }))) return;
        await sleep(80);
      }
    } catch {}
  }

  async launchHost() {
    await this.stopSession();
    await this.write('fast-enable', '1');
    await this.run(['shell', 'am', 'start', '-W', '-n', `${HOST_PKG}/.MainActivity`], { timeout: 20000 });
    for (let i = 0; i < 60; i += 1) {
      const armed = await this.read('armed', { raw: true });
      const sockName = await this.read('fast-socket', { raw: true });
      if (armed && /^livefloat_[0-9a-f]{32}$/.test(sockName)) {
        return sockName;
      }
      const err = (await this.read('error', { raw: true })) || (await this.read('closed', { raw: true }));
      if (err && !armed) throw new Error(`FloatService failed to arm: ${err}`);
      await sleep(80);
    }
    throw new Error('Timed out waiting for FloatService fast-socket');
  }

  async publishShell(bundle) {
    const sha = sha256(bundle).toString('hex');
    await this.write('index.android.bundle', bundle);
    await this.write('ready', sha);
    for (let n = 0; n < 200; n += 1) {
      if ((await this.read('visible', { raw: true })) === sha) return sha;
      if (n % 10 === 9) {
        const err = (await this.read('error', { raw: true })) || (await this.read('closed', { raw: true }));
        if (err) throw new Error(`Initial bundle failed: ${err}`);
      }
      await sleep(30);
    }
    throw new Error('Timed out waiting for initial bundle receipt');
  }

  async waitButtons(timeoutMs = 8000) {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      const data = await this.read('buttons.json');
      if (Array.isArray(data) && data.length) return data;
      await sleep(40);
    }
    throw new Error('Timed out waiting for floating pill receipt');
  }

  async tap(x, y) {
    await this.run(['shell', 'input', 'touchscreen', 'tap', String(Math.round(x)), String(Math.round(y))]);
  }

  async captureScreenPng(timeoutMs = SCREENCAP_TIMEOUT_MS) {
    const buf = await this.run(['exec-out', 'screencap', '-p'], {
      encoding: 'buffer',
      timeout: timeoutMs,
    });
    if (!Buffer.isBuffer(buf) || buf.length < 16 || !buf.subarray(0, 8).equals(PNG_SIG)) {
      throw new Error(`Invalid screencap PNG (${buf?.length || 0} bytes)`);
    }
    return buf;
  }
}

class DeviceLane {
  constructor(adb, socketName) {
    this.adb = adb;
    this.socketName = socketName;
    this.port = null;
    this.sock = null;
    this.closed = false;
    this.failure = '';
    this.events = [];
    this.waiters = new Set();
    this.turnSignal = false;
  }

  async connect() {
    const portStr = (await this.adb.run(['forward', 'tcp:0', `localabstract:${this.socketName}`])).trim();
    if (!/^\d+$/.test(portStr)) throw new Error(`Unexpected adb forward output: ${portStr}`);
    this.port = portStr;
    await new Promise((resolve, reject) => {
      const sock = net.createConnection({ host: '127.0.0.1', port: Number(portStr) });
      sock.setNoDelay(true);
      sock.once('connect', () => {
        this.sock = sock;
        resolve();
      });
      sock.once('error', (err) => {
        reject(err);
      });
      let buf = '';
      sock.on('data', (chunk) => {
        buf += chunk.toString('utf8');
        let nl;
        while ((nl = buf.indexOf('\n')) >= 0) {
          const line = buf.slice(0, nl);
          buf = buf.slice(nl + 1);
          if (!line.trim()) continue;
          try {
            const event = JSON.parse(line);
            this.events.push(event);
            if (event.type === 'error') {
              this._fail(event.reason || 'FAST_ERROR');
            } else {
              this._notify();
            }
          } catch (e) {
            this._fail(`BAD_EVENT: ${e.message}`);
          }
        }
      });
      sock.on('close', () => {
        if (!this.closed) this._fail(this.failure || 'LANE_DISCONNECTED');
      });
      sock.on('error', (e) => {
        if (!this.closed) this._fail(`SOCKET_ERROR: ${e.message}`);
      });
    });
    const { event: ready } = await this.waitWithIndex((e) => e.type === 'ready', 0, 5000);
    this.turnSignal = ready.turnSignal === true;
  }

  _notify() {
    for (const w of Array.from(this.waiters)) w.check();
  }

  _fail(reason) {
    if (!this.failure) this.failure = reason;
    this._notify();
  }

  alive() {
    return !this.closed && !this.failure;
  }

  async waitWithIndex(predicate, startIdx = 0, timeoutMs = 5000, signal = null) {
    return new Promise((resolve, reject) => {
      let cursor = startIdx;
      let timer = null;
      let finished = false;
      const finish = (fn, val) => {
        if (finished) return;
        finished = true;
        if (timer) clearTimeout(timer);
        if (signal) signal.removeEventListener('abort', onAbort);
        this.waiters.delete(waiter);
        fn(val);
      };
      const onAbort = () => finish(reject, new Error('ABORTED'));
      const waiter = {
        check: () => {
          for (let i = cursor; i < this.events.length; i += 1) {
            if (predicate(this.events[i], i)) {
              finish(resolve, { event: this.events[i], index: i });
              return;
            }
          }
          cursor = this.events.length;
          if (this.closed || this.failure) {
            finish(reject, new Error(this.failure || 'LANE_CLOSED'));
          }
        },
      };
      this.waiters.add(waiter);
      if (signal?.aborted) {
        onAbort();
        return;
      }
      timer = setTimeout(() => finish(reject, new Error('LANE_EVENT_TIMEOUT')), timeoutMs);
      if (signal) signal.addEventListener('abort', onAbort, { once: true });
      waiter.check();
    });
  }

  modelStarted(slot, turn) {
    if (!this.turnSignal || !this.alive() || !this.sock) return;
    const pkt = Buffer.alloc(12);
    pkt.writeInt32BE(-1, 0);
    pkt.writeInt32BE(slot, 4);
    pkt.writeInt32BE(turn, 8);
    this.sock.write(pkt);
  }

  async push(codeBuf, revision, timeoutMs = 10000, signal = null) {
    if (codeBuf.length > MAX_SPLIT_BYTES) {
      throw new Error(`Split exceeds ${MAX_SPLIT_BYTES} bytes (${codeBuf.length})`);
    }
    if (!this.alive() || !this.sock) throw new Error(this.failure || 'LANE_CLOSED');
    const digest = sha256(codeBuf);
    const digestHex = digest.toString('hex');
    const pos = this.events.length;
    const lenBuf = Buffer.alloc(4);
    lenBuf.writeInt32BE(codeBuf.length, 0);
    this.sock.write(Buffer.concat([lenBuf, digest, codeBuf]));
    const { event } = await this.waitWithIndex(
      (e) => e.type === 'tree' && e.tree?.revision === revision && e.frame?.sha256 === digestHex,
      pos,
      timeoutMs,
      signal,
    );
    return { sha: digestHex, tree: event.tree, frame: event.frame };
  }

  pushIcon(slot, iconMatrix) {
    const norm = normalizeIconMatrix(iconMatrix);
    if (!norm || !this.alive() || !this.sock) return false;
    const iconBuf = Buffer.from(norm, 'utf8');
    if (iconBuf.length < 1 || iconBuf.length > MAX_ICON_BYTES) return false;
    const hdr = Buffer.alloc(12);
    hdr.writeInt32BE(-3, 0);
    hdr.writeInt32BE(slot, 4);
    hdr.writeInt32BE(iconBuf.length, 8);
    this.sock.write(Buffer.concat([hdr, iconBuf]));
    return true;
  }

  async pushHtml(slot, turn, html, timeoutMs = 12000, signal = null) {
    const htmlBuf = Buffer.from(String(html), 'utf8');
    if (htmlBuf.length < 1 || htmlBuf.length > MAX_HTML_BYTES) {
      throw new Error(`HTML exceeds ${MAX_HTML_BYTES} bytes (${htmlBuf.length})`);
    }
    if (!this.alive() || !this.sock) throw new Error(this.failure || 'LANE_CLOSED');
    const digest = sha256(htmlBuf);
    const digestHex = digest.toString('hex');
    const pos = this.events.length;
    const hdr = Buffer.alloc(16);
    hdr.writeInt32BE(-2, 0);
    hdr.writeInt32BE(slot, 4);
    hdr.writeInt32BE(turn, 8);
    hdr.writeInt32BE(htmlBuf.length, 12);
    this.sock.write(Buffer.concat([hdr, digest, htmlBuf]));
    const { event } = await this.waitWithIndex(
      (e) => e.type === 'html_ready' && e.slot === slot && e.turn === turn && e.sha256 === digestHex,
      pos,
      timeoutMs,
      signal,
    );
    return { sha: digestHex, bounds: event };
  }

  async pushSlotImages(slot, turn, rawPayload, timeoutMs = 6000, signal = null) {
    if (!this.alive() || !this.sock) return null;
    const encoded = encodeSlotImagesFrame(slot, turn, rawPayload);
    if (!encoded) return null;
    const pos = this.events.length;
    this.sock.write(encoded.buf);
    try {
      const { event } = await this.waitWithIndex(
        (e) => (e.type === 'slot_images' || e.type === 'slot_images_rejected') &&
          e.slot === slot && e.turn === turn,
        pos,
        timeoutMs,
        signal,
      );
      return {
        acked: event.type === 'slot_images',
        jsonBytes: encoded.jsonBytes,
        imageCount: encoded.imageCount,
        missingCount: encoded.missingCount,
        payload: encoded.payload,
      };
    } catch {
      return {
        acked: false,
        jsonBytes: encoded.jsonBytes,
        imageCount: encoded.imageCount,
        missingCount: encoded.missingCount,
        payload: encoded.payload,
      };
    }
  }

  async close() {
    if (this.closed) return;
    this.closed = true;
    this._notify();
    if (this.sock) {
      try { this.sock.destroy(); } catch {}
      this.sock = null;
    }
    if (this.port) {
      const p = this.port;
      this.port = null;
      await this.adb.run(['forward', '--remove', `tcp:${p}`], { check: false, timeout: 5000 }).catch(() => {});
    }
  }
}

function normalizeWidgetBody(body, pins = []) {
  const label = String(body.label || '工具卡').replace(/\s+/g, ' ').trim().slice(0, 10) || '工具卡';
  const request = String(body.request || body.prompt || '').trim();
  const id = typeof body.id === 'string' && body.id.trim() ? body.id.trim().slice(0, 128) : null;
  const source = typeof body.source === 'string' ? body.source : 'api';
  const savedPin = id && source === 'panel-pin' ? pins.find((item) => item.id === id) : null;
  const effectiveRequest = request || savedPin?.request || '';
  if (!effectiveRequest && !(typeof body.html === 'string' && body.html.trim()) && !savedPin?.html) {
    throw new Error('Missing widget request/prompt');
  }
  const screenW = Number(body.screenWidth) > 0 ? Number(body.screenWidth) : 1080;
  const screenH = Number(body.screenHeight) > 0 ? Number(body.screenHeight) : 2424;
  let x = Number(body.x);
  let y = Number(body.y);
  if (!Number.isFinite(x)) x = 0.5;
  if (!Number.isFinite(y)) y = 0.22;
  if (x > 1) x = x / screenW;
  if (y > 1) y = y / screenH;
  x = Math.min(0.92, Math.max(0.08, x));
  y = Math.min(0.86, Math.max(0.14, y));
  const bg = /^#[0-9a-fA-F]{6}$/.test(body.bg || '') ? body.bg : '#1B1B1B';
  const fg = /^#[0-9a-fA-F]{6}$/.test(body.fg || '') ? body.fg : '#FFFFFF';
  const shape = body.shape === 'rounded' ? 'rounded' : 'pill';
  const engine = detectEngine(body, label, effectiveRequest, savedPin);
  const isShortCase =
    engine === 'rn' &&
    (body.case === 'short' ||
      (body.actionViews === false && /K\s*线|做空|回补价|ohlc/i.test(`${label} ${effectiveRequest}`)));
  const start =
    typeof body.start === 'number' && Number.isFinite(body.start)
      ? Math.round(body.start)
      : isShortCase
        ? 100
        : null;
  const initialHtml =
    engine === 'html'
      ? (typeof body.html === 'string' && body.html.trim()
          ? body.html
          : typeof savedPin?.html === 'string' && savedPin.html.trim()
            ? savedPin.html
            : null)
      : null;
  const iconMatrix = normalizeIconMatrix(body.iconMatrix) || normalizeIconMatrix(savedPin?.iconMatrix) || null;
  const initialSlotImages = sanitizeSlotImagesPayload(body.slotImages || savedPin?.slotImages);
  return {
    id,
    label,
    request: effectiveRequest || label,
    engine,
    x,
    y,
    bg,
    fg,
    shape,
    start,
    iconMatrix,
    initialSlotImages,
    actionViews: isShortCase ? false : body.actionViews !== false,
    autoOpen: body.autoOpen === true,
    pinned: source === 'panel-pin',
    initialHtml,
    initialRegions:
      body.initialRegions && typeof body.initialRegions === 'object' && !Array.isArray(body.initialRegions)
        ? body.initialRegions
        : savedPin?.regions && typeof savedPin.regions === 'object' && !Array.isArray(savedPin.regions)
          ? savedPin.regions
          : null,
    source,
  };
}

function shellQuote(value) {
  return `'${String(value).replace(/'/g, `'\\''`)}'`;
}

class WidgetBridgeServer {
  constructor(opts, apiKey) {
    this.opts = opts;
    this.apiKey = apiKey;
    this.prefixPath = resolvePrefix(opts.qaRoot, opts.prefix);
    this.compiler = new RegionCompiler(this.prefixPath);
    this.adb = new AdbDevice(opts.serial);
    this.active = null;
    this.lastSummary = null;
    this.launchChain = Promise.resolve();
    this.pinsPath = path.join(opts.qaRoot, 'pinned-widgets.json');
    this.pins = this._loadPins();
  }

  _loadPins() {
    try {
      if (fs.existsSync(this.pinsPath)) {
        const parsed = JSON.parse(fs.readFileSync(this.pinsPath, 'utf8'));
        if (Array.isArray(parsed)) return parsed;
      }
    } catch {}
    return [];
  }

  _savePins() {
    try {
      fs.mkdirSync(path.dirname(this.pinsPath), { recursive: true });
      const tmp = `${this.pinsPath}.tmp`;
      fs.writeFileSync(tmp, JSON.stringify(this.pins, null, 2), 'utf8');
      fs.renameSync(tmp, this.pinsPath);
    } catch (err) {
      this.log(`[pin save error] ${err.message}`);
    }
  }

  async _handlePinEvent(session, payload) {
    const id = String(payload?.id || session.spec.id || `pin-${session.id}`).slice(0, 128);
    const isHtml = session.spec.engine === 'html';
    const defaultTexts = isHtml ? [session.spec.label, 'HTML5 互动工具'] : [];
    const incomingTexts = Array.isArray(payload?.texts) && payload.texts.length ? payload.texts : defaultTexts;
    const iconMatrix = normalizeIconMatrix(payload?.iconMatrix) || session.iconMatrix || session.spec.iconMatrix || null;
    const sanitizedSlotImages = sanitizeSlotImagesPayload(session.slotImages);
    const slotImagesBytes = sanitizedSlotImages ? Buffer.byteLength(JSON.stringify(sanitizedSlotImages), 'utf8') : 0;
    const includeSlotImages = sanitizedSlotImages && Object.keys(sanitizedSlotImages.images).length > 0 && slotImagesBytes <= MAX_PIN_SLOT_IMAGES_BYTES;
    const enriched = {
      ...payload,
      id,
      sessionId: session.id,
      engine: isHtml ? 'html' : 'rn',
      title: String(payload?.title || session.spec.label || '工具卡').slice(0, 40),
      request: String(payload?.request || session.spec.request || '').slice(0, 2000),
      actionViews: session.spec.actionViews,
      texts: incomingTexts,
      ...(iconMatrix ? { iconMatrix } : {}),
      ...(includeSlotImages ? { slotImages: sanitizedSlotImages } : {}),
      ...(isHtml
        ? (session.htmlSource ? { html: session.htmlSource } : {})
        : { regions: { ...session.mountedSrc } }),
      updatedAt: Date.now(),
    };
    if (!isHtml && typeof enriched.p !== 'number' && typeof session.startValue === 'number') {
      enriched.p = session.startValue;
    }
    const idx = this.pins.findIndex((item) => item.id === id);
    if (idx >= 0) this.pins[idx] = { ...this.pins[idx], ...enriched };
    else this.pins.unshift(enriched);
    this.pins = this.pins.slice(0, 48);
    this._savePins();
    this.log(
      isHtml
        ? `[session ${session.id}] pinned id=${id} engine=html title=${JSON.stringify(enriched.title)} htmlBytes=${Buffer.byteLength(enriched.html || '', 'utf8')}`
        : `[session ${session.id}] pinned id=${id} engine=rn title=${JSON.stringify(enriched.title)} regions=${JSON.stringify(Object.keys(enriched.regions || {}))}`,
    );
    try {
      const syncPayload = { ...enriched };
      if (isHtml) delete syncPayload.html;
      delete syncPayload.slotImages;
      const cmd = `content call --uri content://org.agentos.agent.pinned-panels --method upsert --arg ${shellQuote(JSON.stringify(syncPayload))}`;
      await this.adb.run(['shell', cmd], { check: false, timeout: 10000 });
    } catch (err) {
      this.log(`[pin sync warn] ${err.message}`);
    }
  }

  _handleUnpinEvent(session, id) {
    const key = String(id || '').trim();
    if (!key) return;
    this.pins = this.pins.filter((item) => item.id !== key);
    this._savePins();
    this.log(`[session ${session.id}] unpinned id=${key}`);
  }

  log(msg) {
    const ts = new Date().toISOString();
    console.log(`[${ts}] ${msg}`);
  }

  statusSnapshot() {
    const cur = this.active;
    return {
      ok: true,
      model: DEEPSEEK_MODEL,
      provider: 'deepseek',
      serial: this.opts.serial,
      prefix: this.prefixPath,
      activeSession: cur
        ? {
            sessionId: cur.id,
            label: cur.spec.label,
            engine: cur.spec.engine,
            source: cur.spec.source,
            state: cur.state,
            turn: cur.turn,
            revision: cur.revision,
            prefetchReady: !!cur.prefetchReady,
            pill: cur.pill,
            htmlBounds: cur.htmlBounds || null,
            iconMatrix: cur.iconMatrix || null,
            slotImagesCount: cur.slotImages ? Object.keys(cur.slotImages.images || {}).length : 0,
            lastTimings: cur.lastTimings,
            stage2Timings: cur.lastStage2Timings || null,
            lastError: cur.lastError,
            startedAt: cur.startedAt,
          }
        : null,
      pinnedCount: this.pins.length,
      lastSummary: this.lastSummary,
    };
  }

  async stopActive() {
    const prev = this.active;
    if (!prev) {
      await this.adb.stopSession();
      return;
    }
    this.active = null;
    prev.state = 'stopping';
    prev.abort.abort();
    await prev.lane?.close().catch(() => {});
    await this.adb.stopSession();
    this.lastSummary = {
      sessionId: prev.id,
      label: prev.spec.label,
      turns: prev.turn,
      revision: prev.revision,
      lastTimings: prev.lastTimings,
      stage2Timings: prev.lastStage2Timings || null,
      lastError: prev.lastError,
      endedAt: new Date().toISOString(),
    };
  }

  async startWidget(rawBody) {
    const spec = normalizeWidgetBody(rawBody, this.pins);
    const queued = this.launchChain.then(() => this._startWidgetUnlocked(spec));
    this.launchChain = queued.catch(() => {});
    return queued;
  }

  async _startWidgetUnlocked(spec) {
    await this.stopActive();
    await this.adb.ensureReady();
    if (spec.engine === 'rn') {
      await this.compiler.ensureStarted();
    }

    const sessionId = crypto.randomBytes(6).toString('hex');
    const cardId = spec.id || `pin-${sessionId}`;
    const abort = new AbortController();
    const session = {
      id: sessionId,
      cardId,
      spec: { ...spec, id: cardId },
      abort,
      lane: null,
      state: 'arming',
      pill: null,
      turn: 0,
      revision: 0,
      startValue: spec.start,
      mountedSrc: {},
      htmlSource: null,
      htmlBounds: null,
      iconMatrix: spec.iconMatrix || null,
      cleanScreenPng: null,
      screenCaptureMs: null,
      screenCaptureTask: null,
      slotImages: null,
      slotImagesTurn: 0,
      lastStage2Timings: null,
      prefetchReady: false,
      lastTimings: null,
      lastError: null,
      startedAt: new Date().toISOString(),
    };
    this.active = session;

    // Capture a clean pre-overlay screen frame in parallel with host arming & Stage 1 prefetch.
    // Never blocks POST /widget or Stage 1; silently degrades to null on timeout/error.
    const needsScreen = !((spec.initialHtml || spec.initialRegions) && spec.source === 'panel-pin');
    if (needsScreen) {
      const capStart = performance.now();
      session.screenCaptureTask = this.adb.captureScreenPng(SCREENCAP_TIMEOUT_MS)
        .then((buf) => {
          session.cleanScreenPng = buf;
          session.screenCaptureMs = Math.round(performance.now() - capStart);
          this.log(`[session ${sessionId}] clean screencap ready in ${session.screenCaptureMs}ms bytes=${buf.length}`);
          return buf;
        })
        .catch((err) => {
          session.screenCaptureMs = Math.round(performance.now() - capStart);
          this.log(`[session ${sessionId}] clean screencap skipped (${session.screenCaptureMs}ms): ${err.message}`);
          return null;
        });
    } else {
      session.screenCaptureTask = Promise.resolve(null);
    }

    let sockName;
    let lane;
    try {
      sockName = await this.adb.launchHost();
      lane = new DeviceLane(this.adb, sockName);
      session.lane = lane;
      await lane.connect();
    } catch (err) {
      if (this.active === session) this.active = null;
      await lane?.close().catch(() => {});
      throw err;
    }

    const trigger = {
      widgets: [{
        id: cardId,
        sessionId,
        label: spec.label,
        request: spec.request.slice(0, 1000),
        actionViews: spec.actionViews,
        engine: spec.engine,
        pinned: spec.pinned,
        ...(spec.iconMatrix ? { iconMatrix: spec.iconMatrix } : {}),
        x: spec.x,
        y: spec.y,
        bg: spec.bg,
        fg: spec.fg,
        shape: spec.shape,
      }],
    };
    await this.adb.write('trigger', JSON.stringify(trigger));
    const buttons = await this.adb.waitButtons(8000);
    const pill = buttons[0];
    session.pill = pill;

    if (spec.engine === 'rn') {
      const modeFlag = spec.actionViews ? 'true' : 'false';
      const shell = Buffer.concat([
        this.compiler.header,
        Buffer.from(`\n;globalThis.__liveFloatStart(${JSON.stringify([spec.label])},-1,null,false,true,${modeFlag});\n`),
      ]);
      await this.adb.publishShell(shell);
      await lane.waitWithIndex((e) => e.type === 'tree' && e.tree?.revision === 0, 0, 10000, abort.signal);
    }

    session.state = 'pill_ready';
    this.log(
      `[session ${sessionId}] pill ready engine=${spec.engine} label=${JSON.stringify(spec.label)} pos=(${pill.x},${pill.y},${pill.w}x${pill.h}) source=${spec.source}`,
    );

    if (spec.autoOpen) {
      await sleep(220);
      await this.adb.tap(pill.x + pill.w / 2, pill.y + pill.h / 2);
      session.state = 'opening';
    }

    const loopPromise = spec.engine === 'html'
      ? this._runHtmlSessionLoop(session)
      : this._runSessionLoop(session);
    loopPromise.catch((err) => {
      if (err.message !== 'ABORTED') {
        session.lastError = err.message;
        this.log(`[session ${sessionId}] loop error: ${err.message}`);
      }
      if (this.active === session) {
        this.active = null;
        this.lastSummary = {
          sessionId: session.id,
          label: session.spec.label,
          engine: session.spec.engine,
          turns: session.turn,
          revision: session.revision,
          lastTimings: session.lastTimings,
          stage2Timings: session.lastStage2Timings || null,
          lastError: session.lastError,
          endedAt: new Date().toISOString(),
        };
      }
      lane.close().catch(() => {});
    });

    return {
      ok: true,
      sessionId,
      engine: spec.engine,
      status: session.state,
      pill,
      label: spec.label,
      model: DEEPSEEK_MODEL,
    };
  }

  _dispatchStage2SlotImages(session, turn, slots, { stage1MountedPromise = Promise.resolve(), stage1MountedAtRef = null, fromPinnedCache = false } = {}) {
    if (!Array.isArray(slots) || !slots.length) return;
    const { lane, abort, spec } = session;
    const task = async () => {
      const t0 = performance.now();
      const allIds = slots.map((s) => s.id);
      if (fromPinnedCache) {
        await stage1MountedPromise;
        if (abort.signal.aborted || !lane.alive() || session.turn !== turn) return;
        const cached = sanitizeSlotImagesPayload(spec.initialSlotImages);
        const images = cached?.images || {};
        const missing = allIds.filter((id) => !Object.prototype.hasOwnProperty.call(images, id));
        const payload = sanitizeSlotImagesPayload({ images, missing });
        if (!payload) return;
        const pushed = await lane.pushSlotImages(0, turn, payload, 6000, abort.signal);
        session.slotImages = payload;
        session.slotImagesTurn = turn;
        const totalMs = Math.round(performance.now() - t0);
        session.lastStage2Timings = {
          turn,
          source: 'pinned-cache',
          slots: allIds,
          foundCount: Object.keys(payload.images).length,
          missingIds: payload.missing,
          totalMs,
          jsonBytes: pushed?.jsonBytes || 0,
          acked: !!pushed?.acked,
        };
        if (session.lastTimings && session.lastTimings.turn === turn) {
          session.lastTimings.stage2 = session.lastStage2Timings;
        }
        this.log(`[session ${session.id}] stage2 turn=${turn} pinned-cache found=${Object.keys(payload.images).length} missing=${JSON.stringify(payload.missing)} totalMs=${totalMs}ms`);
        return;
      }

      this.log(`[session ${session.id}] stage2 started turn=${turn} slots=${JSON.stringify(slots)}`);
      const waitScreenStart = performance.now();
      const png = await (session.screenCaptureTask || Promise.resolve(null));
      const screenWaitMs = Math.round(performance.now() - waitScreenStart);
      if (abort.signal.aborted || !lane.alive()) return;

      let payload = { images: {}, missing: allIds };
      let visionPrepMs = 0;
      let visionMs = 0;
      let cropMs = 0;
      let imageSizes = {};
      let visionModel = null;
      let visionUsage = null;
      let stage2Error = null;

      if (png) {
        try {
          const prepStart = performance.now();
          const visionJpeg = await prepareVisionJpeg(png);
          visionPrepMs = Math.round(performance.now() - prepStart);
          const vis = await callDeepSeekVisionBoxes(this.apiKey, visionJpeg, slots, abort.signal, VISION_TIMEOUT_MS);
          visionMs = vis.visionMs;
          visionModel = vis.model;
          visionUsage = vis.usage;
          const missingSet = new Set(vis.missing);
          let images = {};
          if (vis.found.length) {
            const cropStart = performance.now();
            const cropped = await cropSlotsFromPng(png, vis.found);
            cropMs = Math.round(performance.now() - cropStart);
            images = cropped.images || {};
            imageSizes = cropped.sizes || {};
            for (const mid of cropped.missing || []) missingSet.add(mid);
          }
          payload = { images, missing: allIds.filter((id) => missingSet.has(id) || !images[id]) };
        } catch (err) {
          if (err.message === 'ABORTED' || abort.signal.aborted) return;
          stage2Error = err.message;
          this.log(`[session ${session.id}] stage2 warn turn=${turn}: ${err.message}`);
          payload = { images: {}, missing: allIds };
        }
      } else {
        stage2Error = 'NO_CLEAN_SCREENCAP';
      }

      await stage1MountedPromise;
      if (abort.signal.aborted || !lane.alive() || session.turn !== turn) return;

      const cleanPayload = sanitizeSlotImagesPayload(payload) || { images: {}, missing: allIds };
      const pushStart = performance.now();
      const pushed = await lane.pushSlotImages(0, turn, cleanPayload, 6000, abort.signal);
      const pushMs = Math.round(performance.now() - pushStart);
      const finishedAt = performance.now();
      const postStage1PatchMs = stage1MountedAtRef?.at != null
        ? Math.max(0, Math.round(finishedAt - stage1MountedAtRef.at))
        : null;

      session.slotImages = cleanPayload;
      session.slotImagesTurn = turn;
      const timings = {
        turn,
        slots: allIds,
        foundCount: Object.keys(cleanPayload.images).length,
        missingIds: cleanPayload.missing,
        screenCaptureMs: session.screenCaptureMs,
        screenWaitMs,
        visionPrepMs,
        visionMs,
        cropMs,
        pushMs,
        totalMs: Math.round(finishedAt - t0),
        postStage1PatchMs,
        jsonBytes: pushed?.jsonBytes || 0,
        imageBytes: imageSizes,
        visionModel,
        visionTokens: visionUsage?.total_tokens ?? null,
        acked: !!pushed?.acked,
        ...(stage2Error ? { error: stage2Error } : {}),
      };
      session.lastStage2Timings = timings;
      if (session.lastTimings && session.lastTimings.turn === turn) {
        session.lastTimings.stage2 = timings;
      }
      this.log(`[session ${session.id}] stage2 turn=${turn} patched ${JSON.stringify(timings)}`);
    };
    void task().catch((err) => {
      if (err?.message !== 'ABORTED') {
        this.log(`[session ${session.id}] stage2 unexpected err: ${err.message}`);
      }
    });
  }

  async _runHtmlSessionLoop(session) {
    const { lane, abort, spec } = session;
    const messages = [{ role: 'system', content: buildHtmlSystemGuide() }];

    const watchPinEvents = (async () => {
      let idx = 0;
      while (lane.alive() && !abort.signal.aborted) {
        try {
          const { event, index } = await lane.waitWithIndex(
            (e) => e.type === 'pin' || e.type === 'unpin',
            idx,
            30 * 60 * 1000,
            abort.signal,
          );
          idx = index + 1;
          if (event.type === 'pin') await this._handlePinEvent(session, event.payload || {});
          else if (event.type === 'unpin') this._handleUnpinEvent(session, event.id);
        } catch {
          break;
        }
      }
    })();
    void watchPinEvents;

    let resolveHtmlMounted;
    const htmlMountedPromise = new Promise((resolve) => { resolveHtmlMounted = resolve; });
    const htmlMountedAtRef = { at: null };

    // Eager Prefetch: generate the single-file offline HTML5 app right away on /widget arrival.
    const prefetch = { html: null, slots: [], timings: null, error: null, done: false };
    const startHtmlPrefetch = async () => {
      const t0 = performance.now();
      if (spec.initialHtml) {
        const iconFromHtml = extractHtmlIcon(spec.initialHtml);
        if (iconFromHtml && !session.iconMatrix) session.iconMatrix = iconFromHtml;
        const html = extractAndValidateHtml(spec.initialHtml);
        const slots = extractHtmlSlots(html);
        const totalMs = Math.round(performance.now() - t0);
        messages.push({ role: 'user', content: buildHtmlTurnPrompt(1, null, spec) });
        messages.push({ role: 'assistant', content: html });
        prefetch.html = html;
        prefetch.slots = slots;
        prefetch.iconMatrix = session.iconMatrix || null;
        prefetch.timings = {
          turn: 1, engine: 'html', ttftMs: 0, streamMs: 0, totalMs,
          bytes: Buffer.byteLength(html, 'utf8'), model: 'pinned-cache', attempt: 1, prefetched: true,
          hasIcon: !!session.iconMatrix, slotCount: slots.length,
        };
        session.htmlSource = html;
        session.prefetchReady = true;
        this.log(`[session ${session.id}] html turn=1 pinned-cache ready in ${totalMs}ms bytes=${prefetch.timings.bytes} icon=${!!session.iconMatrix} slots=${slots.length}`);
        if (slots.length) {
          this._dispatchStage2SlotImages(session, 1, slots, {
            stage1MountedPromise: htmlMountedPromise,
            stage1MountedAtRef: htmlMountedAtRef,
            fromPinnedCache: true,
          });
        }
        return;
      }

      messages.push({ role: 'user', content: buildHtmlTurnPrompt(1, null, spec) });
      this.log(`[session ${session.id}] html eager prefetch started (DeepSeek Flash)`);
      for (let attempt = 0; attempt < 3; attempt += 1) {
        const gen = await streamDeepSeekChat(this.apiKey, messages, null, abort.signal, 4096);
        try {
          const iconMatrix = extractHtmlIcon(gen.text);
          if (iconMatrix) session.iconMatrix = iconMatrix;
          const html = extractAndValidateHtml(gen.text);
          const slots = extractHtmlSlots(html);
          const totalMs = Math.round(performance.now() - t0);
          messages.push({ role: 'assistant', content: html });
          prefetch.html = html;
          prefetch.slots = slots;
          prefetch.iconMatrix = session.iconMatrix || null;
          prefetch.timings = {
            turn: 1, engine: 'html', ttftMs: gen.ttftMs, streamMs: gen.streamMs, totalMs,
            bytes: Buffer.byteLength(html, 'utf8'), model: gen.reportedModel || DEEPSEEK_MODEL,
            attempt: attempt + 1, prefetched: true, hasIcon: !!session.iconMatrix, slotCount: slots.length,
          };
          session.htmlSource = html;
          session.prefetchReady = true;
          this.log(`[session ${session.id}] html eager prefetch ready in ${totalMs}ms ttft=${gen.ttftMs}ms bytes=${prefetch.timings.bytes} icon=${session.iconMatrix || 'none'} slots=${slots.length}`);
          if (slots.length) {
            this._dispatchStage2SlotImages(session, 1, slots, {
              stage1MountedPromise: htmlMountedPromise,
              stage1MountedAtRef: htmlMountedAtRef,
              fromPinnedCache: false,
            });
          }
          return;
        } catch (err) {
          this.log(`[session ${session.id}] html prefetch repair attempt=${attempt + 1} err=${err.message}`);
          if (attempt === 2) throw err;
          messages.push({ role: 'assistant', content: stripHtmlFences(gen.text).slice(0, 12000) });
          messages.push({
            role: 'user',
            content: `HTML 预检未通过：${err.message}。请重新输出完整单文件 HTML5（无外部 CDN、无 markdown 代码块）。`,
          });
        }
      }
    };

    const prefetchTask = startHtmlPrefetch()
      .catch((err) => { prefetch.error = err; })
      .finally(() => { prefetch.done = true; });

    await lane.waitWithIndex((e) => e.type === 'selection' && e.index === 0, 0, 30 * 60 * 1000, abort.signal);
    const tapAt = performance.now();
    session.turn = 1;
    session.state = 'generating';
    this.log(`[session ${session.id}] html slot 0 tapped (prefetchReady=${session.prefetchReady})`);

    await prefetchTask;
    if (abort.signal.aborted) return;
    if (prefetch.error || !prefetch.html) throw prefetch.error || new Error('HTML generation failed');

    if (session.iconMatrix) lane.pushIcon(0, session.iconMatrix);
    const mounted = await lane.pushHtml(0, 1, prefetch.html, 15000, abort.signal);
    session.revision += 1;
    session.htmlBounds = mounted.bounds;
    session.lastTimings = { ...prefetch.timings, tapToRenderMs: Math.round(performance.now() - tapAt) };
    session.state = 'ready';
    htmlMountedAtRef.at = performance.now();
    resolveHtmlMounted();
    this.log(`[session ${session.id}] html turn=1 ready tapToRenderMs=${session.lastTimings.tapToRenderMs} slots=${prefetch.slots.length} bounds=(${mounted.bounds.x},${mounted.bounds.bodyY},${mounted.bounds.w}x${mounted.bounds.bodyH})`);

    let cursor = 0;
    while (lane.alive() && !abort.signal.aborted) {
      const { event, index } = await lane.waitWithIndex(
        (e) => e.type === 'html_next' && e.slot === 0 && e.label,
        cursor,
        30 * 60 * 1000,
        abort.signal,
      );
      cursor = index + 1;
      const nextTurn = session.turn + 1;
      session.turn = nextTurn;
      session.state = 'generating';
      const t0 = performance.now();
      this.log(`[session ${session.id}] html_next clicked: ${JSON.stringify(event.label)}`);
      messages.push({ role: 'user', content: buildHtmlTurnPrompt(nextTurn, event.label, spec) });
      for (let attempt = 0; attempt < 3; attempt += 1) {
        const gen = await streamDeepSeekChat(this.apiKey, messages, null, abort.signal, 4096);
        try {
          const nextIcon = extractHtmlIcon(gen.text);
          if (nextIcon) {
            session.iconMatrix = nextIcon;
            lane.pushIcon(0, nextIcon);
          }
          const html = extractAndValidateHtml(gen.text);
          const slots = extractHtmlSlots(html);
          const nextMount = await lane.pushHtml(0, nextTurn, html, 15000, abort.signal);
          session.revision += 1;
          session.htmlSource = html;
          session.htmlBounds = nextMount.bounds;
          messages.push({ role: 'assistant', content: html });
          session.lastTimings = {
            turn: nextTurn, engine: 'html', ttftMs: gen.ttftMs, streamMs: gen.streamMs,
            totalMs: Math.round(performance.now() - t0), bytes: Buffer.byteLength(html, 'utf8'),
            model: gen.reportedModel || DEEPSEEK_MODEL, attempt: attempt + 1, slotCount: slots.length,
          };
          session.state = 'ready';
          this.log(`[session ${session.id}] html turn=${nextTurn} ready timings=${JSON.stringify(session.lastTimings)}`);
          if (slots.length) {
            this._dispatchStage2SlotImages(session, nextTurn, slots, {
              stage1MountedPromise: Promise.resolve(),
              stage1MountedAtRef: { at: performance.now() },
              fromPinnedCache: false,
            });
          }
          break;
        } catch (err) {
          this.log(`[session ${session.id}] html next repair attempt=${attempt + 1} err=${err.message}`);
          if (attempt === 2) throw err;
          messages.push({ role: 'assistant', content: stripHtmlFences(gen.text).slice(0, 12000) });
          messages.push({
            role: 'user',
            content: `HTML 预检未通过：${err.message}。请重新输出完整单文件 HTML5。`,
          });
        }
      }
    }
  }

  async _runSessionLoop(session) {
    const { lane, abort, spec } = session;
    const messages = [{ role: 'system', content: buildSystemGuide(spec.actionViews) }];
    const mountedSrc = session.mountedSrc;
    const historyLabels = [];
    let lastActionSerial = 0;

    // Watch Pin / Unpin events from FloatService in parallel.
    const watchPinEvents = (async () => {
      let idx = 0;
      while (lane.alive() && !abort.signal.aborted) {
        try {
          const { event, index } = await lane.waitWithIndex(
            (e) => e.type === 'pin' || e.type === 'unpin',
            idx,
            30 * 60 * 1000,
            abort.signal,
          );
          idx = index + 1;
          if (event.type === 'pin') await this._handlePinEvent(session, event.payload || {});
          else if (event.type === 'unpin') this._handleUnpinEvent(session, event.id);
        } catch {
          break;
        }
      }
    })();
    void watchPinEvents;

    const footerKeysOf = (srcMap) => {
      const keys = Object.entries(srcMap).filter(([, v]) => String(v).includes('<Next')).map(([k]) => k);
      return keys;
    };

    const pushRegions = async (nextTurn, pending, srcMap, modMap, explicitFooter = null) => {
      const startVal = session.startValue ?? 50;
      const mergedSrc = { ...mountedSrc, ...srcMap };
      const footerKeys = explicitFooter ?? footerKeysOf(mergedSrc);
      const code = buildPatch(0, nextTurn, pending, modMap, startVal, footerKeys);
      const res = await lane.push(code, session.revision + 1, 10000, abort.signal);
      session.revision += 1;
      Object.assign(mountedSrc, srcMap);
      this.log(
        `[session ${session.id}] patch turn=${nextTurn} rev=${session.revision} pending=${pending} regions=${JSON.stringify(Object.keys(modMap))} footer=${JSON.stringify(footerKeys)} bytes=${code.length}`,
      );
      return res;
    };

    // Eager Prefetch for Turn 1: start DeepSeek streaming + compiling immediately when /widget arrives,
    // without waiting for the user to tap the floating pill.
    const prefetch = {
      queue: [],
      waiters: [],
      done: false,
      error: null,
      sentAny: false,
      finalData: null,
    };
    const pushQueue = (item) => {
      prefetch.queue.push(item);
      while (prefetch.waiters.length) prefetch.waiters.shift()();
    };
    const nextQueueItem = () => new Promise((resolve) => {
      if (prefetch.queue.length || prefetch.done) { resolve(); return; }
      const onAbort = () => resolve();
      abort.signal.addEventListener('abort', onAbort, { once: true });
      prefetch.waiters.push(() => {
        abort.signal.removeEventListener('abort', onAbort);
        resolve();
      });
    });

    let resolveRnMounted;
    const rnMountedPromise = new Promise((resolve) => { resolveRnMounted = resolve; });
    const rnMountedAtRef = { at: null };

    const startTurn1Prefetch = async () => {
      const turnStart = performance.now();
      let firstRegionMs = null;
      // Fast-path when reopening a pinned card with cached MDX region sources.
      if (spec.initialRegions && Object.keys(spec.initialRegions).length > 0) {
        try {
          const validSrc = {};
          const validMod = {};
          const effectiveStart = inferStart(session.startValue, spec.initialRegions);
          for (const [k, v] of Object.entries(spec.initialRegions)) {
            if (typeof v !== 'string' || !v.trim()) continue;
            validMod[k] = await this.compiler.compile(v, effectiveStart);
            validSrc[k] = v;
          }
          if (Object.keys(validMod).length > 0) {
            session.startValue = effectiveStart;
            const slots = extractRnSlots(validSrc);
            const totalMs = Math.round(performance.now() - turnStart);
            const cleaned = Object.entries(validSrc).map(([k, v]) => `${k}: ${v}`).join('\n');
            const timings = { turn: 1, ttftMs: 0, firstRegionMs: totalMs, totalMs, streamMs: 0, model: 'pinned-cache', regions: Object.keys(validSrc), attempt: 1, prefetched: true, slotCount: slots.length };
            messages.push({ role: 'user', content: buildTurnUserPrompt(1, null, {}, historyLabels, spec) });
            prefetch.finalData = { srcMap: validSrc, modMap: validMod, startValue: effectiveStart, cleaned, timings, slots };
            session.prefetchReady = true;
            this.log(`[session ${session.id}] turn=1 pinned-cache ready in ${totalMs}ms regions=${JSON.stringify(Object.keys(validSrc))} slots=${slots.length}`);
            if (slots.length) {
              this._dispatchStage2SlotImages(session, 1, slots, {
                stage1MountedPromise: rnMountedPromise,
                stage1MountedAtRef: rnMountedAtRef,
                fromPinnedCache: true,
              });
            }
            pushQueue({ kind: 'final', ...prefetch.finalData });
            return;
          }
        } catch (err) {
          this.log(`[session ${session.id}] pinned-cache fallback to DeepSeek: ${err.message}`);
        }
      }

      const userMsg = buildTurnUserPrompt(1, null, {}, historyLabels, spec);
      messages.push({ role: 'user', content: userMsg });
      this.log(`[session ${session.id}] eager prefetch started (DeepSeek Flash)`);

      const sentSrc = {};
      const sentMod = {};
      let compileChain = Promise.resolve();

      const enqueuePartial = (prefix) => {
        compileChain = compileChain.then(async () => {
          if (abort.signal.aborted) return;
          const { iconMatrix, text } = extractAndStripRnIcon(prefix);
          if (iconMatrix && !session.iconMatrix) {
            session.iconMatrix = iconMatrix;
            this.log(`[session ${session.id}] rn icon captured: ${iconMatrix}`);
          }
          let parsed;
          try { parsed = parseRegions(text, false); } catch { return; }
          if (session.startValue === null) {
            const bounds = extractScrubBounds(parsed);
            if (bounds) session.startValue = Math.round((bounds.min + bounds.max) / 2);
          }
          const batchSrc = {};
          const batchMod = {};
          for (const [k, v] of Object.entries(parsed)) {
            if (v.includes('<Next') || sentSrc[k] === v) continue;
            try {
              batchMod[k] = await this.compiler.compile(v, session.startValue ?? 50);
              batchSrc[k] = v;
            } catch { continue; }
          }
          if (Object.keys(batchMod).length) {
            Object.assign(sentSrc, batchSrc);
            Object.assign(sentMod, batchMod);
            if (firstRegionMs === null) firstRegionMs = Math.round(performance.now() - turnStart);
            pushQueue({ kind: 'partial', srcMap: batchSrc, modMap: batchMod, startValue: session.startValue ?? 50 });
          }
        }).catch(() => {});
      };

      for (let attempt = 0; attempt < 3; attempt += 1) {
        const gen = await streamDeepSeekChat(
          this.apiKey,
          messages,
          attempt === 0 ? enqueuePartial : null,
          abort.signal,
        );
        await compileChain;
        try {
          const compiled = await compileValidatedRegions(
            gen.text,
            1,
            sentSrc,
            session.startValue,
            this.compiler,
            Object.keys(sentSrc).length > 0,
          );
          session.startValue = compiled.start;
          if (compiled.iconMatrix && !session.iconMatrix) {
            session.iconMatrix = compiled.iconMatrix;
            this.log(`[session ${session.id}] rn icon captured: ${compiled.iconMatrix}`);
          }
          const allSrc = { ...sentSrc, ...compiled.finalSrc };
          const allMod = { ...sentMod, ...compiled.finalMod };
          const slots = extractRnSlots(allSrc);
          const totalMs = Math.round(performance.now() - turnStart);
          const timings = {
            turn: 1,
            ttftMs: gen.ttftMs,
            firstRegionMs: firstRegionMs ?? totalMs,
            totalMs,
            streamMs: gen.streamMs,
            model: gen.reportedModel || DEEPSEEK_MODEL,
            regions: Object.keys(allSrc),
            attempt: attempt + 1,
            prefetched: true,
            hasIcon: !!session.iconMatrix,
            slotCount: slots.length,
          };
          prefetch.finalData = {
            srcMap: compiled.finalSrc,
            modMap: compiled.finalMod,
            allSrc,
            allMod,
            startValue: compiled.start,
            cleaned: compiled.cleaned,
            timings,
            slots,
          };
          session.prefetchReady = true;
          this.log(`[session ${session.id}] eager prefetch ready in ${totalMs}ms regions=${JSON.stringify(Object.keys(allSrc))} slots=${slots.length}`);
          if (slots.length) {
            this._dispatchStage2SlotImages(session, 1, slots, {
              stage1MountedPromise: rnMountedPromise,
              stage1MountedAtRef: rnMountedAtRef,
              fromPinnedCache: false,
            });
          }
          pushQueue({ kind: 'final', ...prefetch.finalData });
          return;
        } catch (err) {
          this.log(`[session ${session.id}] prefetch repair attempt=${attempt + 1} err=${err.message}`);
          if (attempt === 2) throw err;
          messages.push({ role: 'assistant', content: stripFences(gen.text) });
          messages.push({
            role: 'user',
            content: `预检未通过，请仅输出修正后的 \`区域名: <JSX>\` 行：${err.message.slice(0, 420)}`,
          });
        }
      }
    };

    const prefetchTask = startTurn1Prefetch()
      .catch((err) => { prefetch.error = err; })
      .finally(() => {
        prefetch.done = true;
        while (prefetch.waiters.length) prefetch.waiters.shift()();
      });

    // Wait for the user to tap the floating pill (while DeepSeek is already generating in parallel!).
    await lane.waitWithIndex((e) => e.type === 'selection' && e.index === 0, 0, 30 * 60 * 1000, abort.signal);
    const tapAt = performance.now();
    session.turn = 1;
    session.state = 'generating';
    this.log(`[session ${session.id}] slot 0 tapped (prefetchReady=${session.prefetchReady})`);

    let pushedIcon = null;
    const syncIcon = () => {
      if (session.iconMatrix && session.iconMatrix !== pushedIcon) {
        if (lane.pushIcon(0, session.iconMatrix)) pushedIcon = session.iconMatrix;
      }
    };

    if (prefetch.done && !prefetch.error && prefetch.finalData) {
      // Zero-wait instant mount! Flush the full Turn 1 card in one single patch.
      const fd = prefetch.finalData;
      session.startValue = fd.startValue;
      syncIcon();
      await pushRegions(1, false, fd.allSrc || fd.srcMap, fd.allMod || fd.modMap, footerKeysOf(fd.allSrc || fd.srcMap));
      messages.push({ role: 'assistant', content: fd.cleaned });
      session.lastTimings = { ...fd.timings, tapToRenderMs: Math.round(performance.now() - tapAt) };
      session.state = 'ready';
      rnMountedAtRef.at = performance.now();
      resolveRnMounted();
      this.log(`[session ${session.id}] turn=1 INSTANT-MOUNT tapToRenderMs=${session.lastTimings.tapToRenderMs} icon=${session.iconMatrix || 'none'} slots=${fd.slots?.length || 0}`);
    } else {
      lane.modelStarted(0, 1);
      syncIcon();
      while (true) {
        if (!prefetch.queue.length && !prefetch.done) await nextQueueItem();
        if (abort.signal.aborted) return;
        const item = prefetch.queue.shift();
        if (!item) {
          if (prefetch.done) {
            if (prefetch.error) {
              await lane.push(Buffer.from('\n;globalThis.__liveFloatFail(0);\n'), session.revision + 1, 5000, abort.signal).catch(() => {});
              throw prefetch.error;
            }
            break;
          }
          continue;
        }
        if (item.kind === 'partial' && !prefetch.done) {
          session.startValue = item.startValue;
          syncIcon();
          await pushRegions(1, true, item.srcMap, item.modMap);
          prefetch.sentAny = true;
        } else if (item.kind === 'final') {
          session.startValue = item.startValue;
          syncIcon();
          const useAll = !prefetch.sentAny && item.allSrc && item.allMod;
          await pushRegions(
            1,
            false,
            useAll ? item.allSrc : item.srcMap,
            useAll ? item.allMod : item.modMap,
            footerKeysOf(item.allSrc || { ...mountedSrc, ...item.srcMap }),
          );
          messages.push({ role: 'assistant', content: item.cleaned });
          session.lastTimings = { ...item.timings, tapToRenderMs: Math.round(performance.now() - tapAt) };
          session.state = 'ready';
          rnMountedAtRef.at = performance.now();
          resolveRnMounted();
          this.log(`[session ${session.id}] turn=1 ready tapToRenderMs=${session.lastTimings.tapToRenderMs} slots=${item.slots?.length || 0}`);
          break;
        }
      }
    }
    await prefetchTask;

    const runTurn = async (nextTurn, clickedLabel) => {
      session.turn = nextTurn;
      session.state = 'generating';
      const turnStart = performance.now();
      let firstRegionMs = null;
      const userMsg = buildTurnUserPrompt(nextTurn, clickedLabel, mountedSrc, historyLabels, spec);
      messages.push({ role: 'user', content: userMsg });
      lane.modelStarted(0, nextTurn);

      const sentSrc = {};
      let pushChain = Promise.resolve();

      const enqueuePartial = (prefix) => {
        pushChain = pushChain.then(async () => {
          if (abort.signal.aborted) return;
          let parsed;
          try {
            const { text } = extractAndStripRnIcon(prefix);
            parsed = parseRegions(text, false);
          } catch {
            return;
          }
          const controls = Object.entries(mountedSrc)
            .filter(([, v]) => v.includes('<Scrub'))
            .map(([k]) => k);
          const batchSrc = {};
          const batchMod = {};
          for (const [k, v] of Object.entries(parsed)) {
            if (v.includes('<Next') || sentSrc[k] === v || mountedSrc[k] === v) continue;
            if (controls.includes(k)) continue;
            try {
              batchMod[k] = await this.compiler.compile(v, session.startValue ?? 50);
              batchSrc[k] = v;
            } catch {
              continue;
            }
          }
          if (Object.keys(batchMod).length) {
            await pushRegions(nextTurn, true, batchSrc, batchMod);
            Object.assign(sentSrc, batchSrc);
            if (firstRegionMs === null) firstRegionMs = Math.round(performance.now() - turnStart);
          }
        }).catch(() => {});
      };

      for (let attempt = 0; attempt < 3; attempt += 1) {
        const gen = await streamDeepSeekChat(
          this.apiKey,
          messages,
          attempt === 0 ? enqueuePartial : null,
          abort.signal,
        );
        await pushChain;
        try {
          const compiled = await compileValidatedRegions(
            gen.text,
            nextTurn,
            mountedSrc,
            session.startValue,
            this.compiler,
            Object.keys(sentSrc).length > 0,
          );
          const { partials, finals } = splitIncrementalBatches(compiled.finalSrc);
          if (attempt > 0 && partials.length) {
            for (const k of partials) {
              await pushRegions(nextTurn, true, { [k]: compiled.finalSrc[k] }, { [k]: compiled.finalMod[k] });
              if (firstRegionMs === null) firstRegionMs = Math.round(performance.now() - turnStart);
            }
          }
          const finalKeys = attempt > 0 ? finals : Object.keys(compiled.finalMod);
          const fSrc = {};
          const fMod = {};
          for (const k of finalKeys) {
            fSrc[k] = compiled.finalSrc[k];
            fMod[k] = compiled.finalMod[k];
          }
          await pushRegions(nextTurn, false, fSrc, fMod);
          messages.push({ role: 'assistant', content: compiled.cleaned });
          const slots = extractRnSlots(compiled.finalSrc);
          const totalMs = Math.round(performance.now() - turnStart);
          session.lastTimings = {
            turn: nextTurn,
            ttftMs: gen.ttftMs,
            firstRegionMs: firstRegionMs ?? totalMs,
            totalMs,
            streamMs: gen.streamMs,
            model: gen.reportedModel || DEEPSEEK_MODEL,
            regions: Object.keys({ ...sentSrc, ...compiled.finalSrc }),
            attempt: attempt + 1,
            slotCount: slots.length,
          };
          session.state = 'ready';
          this.log(`[session ${session.id}] turn=${nextTurn} ready timings=${JSON.stringify(session.lastTimings)}`);
          if (slots.length) {
            this._dispatchStage2SlotImages(session, nextTurn, slots, {
              stage1MountedPromise: Promise.resolve(),
              stage1MountedAtRef: { at: performance.now() },
              fromPinnedCache: false,
            });
          }
          return;
        } catch (err) {
          this.log(`[session ${session.id}] repair attempt=${attempt + 1} err=${err.message}`);
          if (attempt === 2) {
            await lane.push(Buffer.from('\n;globalThis.__liveFloatFail(0);\n'), session.revision + 1, 5000, abort.signal).catch(() => {});
            throw err;
          }
          messages.push({ role: 'assistant', content: stripFences(gen.text) });
          messages.push({
            role: 'user',
            content: `预检未通过，请仅输出修正后的 \`区域名: <JSX>\` 行：${err.message.slice(0, 420)}`,
          });
        }
      }
    };

    let cursor = 0;
    while (lane.alive() && !abort.signal.aborted) {
      const { event, index } = await lane.waitWithIndex(
        (e) =>
          e.type === 'tree' &&
          e.tree?.event?.slot === 0 &&
          e.tree?.event?.turn === session.turn &&
          (e.tree?.event?.serial || 0) > lastActionSerial,
        cursor,
        30 * 60 * 1000,
        abort.signal,
      );
      cursor = index + 1;
      const act = event.tree.event;
      lastActionSerial = act.serial;
      historyLabels.push(act.label);
      this.log(`[session ${session.id}] Next clicked: ${JSON.stringify(act.label)}`);
      await runTurn(session.turn + 1, act.label);
    }
  }

  async testGenerate(rawBody = {}) {
    const spec = normalizeWidgetBody({
      label: rawBody.label || '咖啡配比',
      request: rawBody.request || '帮我做一个手冲咖啡粉水比计算卡：粉量范围 10 到 30 克，默认 18 克，固定比例 1:15，实时显示总注水量（ml）。',
      start: rawBody.start,
      engine: rawBody.engine,
      actionViews: rawBody.actionViews !== false,
    }, this.pins);
    if (spec.engine === 'html') {
      const messages = [
        { role: 'system', content: buildHtmlSystemGuide() },
        { role: 'user', content: buildHtmlTurnPrompt(1, null, spec) },
      ];
      const t0 = performance.now();
      const gen = await streamDeepSeekChat(this.apiKey, messages, null, null, 4096);
      const iconMatrix = extractHtmlIcon(gen.text);
      const html = extractAndValidateHtml(gen.text);
      const slots = extractHtmlSlots(html);
      const totalMs = Math.round(performance.now() - t0);
      return {
        ok: true,
        engine: 'html',
        model: gen.reportedModel || DEEPSEEK_MODEL,
        ttftMs: gen.ttftMs,
        streamMs: gen.streamMs,
        totalMs,
        bytes: Buffer.byteLength(html, 'utf8'),
        iconMatrix,
        slots,
      };
    }
    await this.compiler.ensureStarted();
    const messages = [
      { role: 'system', content: buildSystemGuide(spec.actionViews) },
      { role: 'user', content: buildTurnUserPrompt(1, null, {}, [], spec) },
    ];
    const t0 = performance.now();
    const gen = await streamDeepSeekChat(this.apiKey, messages, null, null, 1200);
    const compiled = await compileValidatedRegions(gen.text, 1, {}, spec.start, this.compiler, false);
    const slots = extractRnSlots(compiled.finalSrc);
    const totalMs = Math.round(performance.now() - t0);
    return {
      ok: true,
      engine: 'rn',
      model: gen.reportedModel || DEEPSEEK_MODEL,
      ttftMs: gen.ttftMs,
      streamMs: gen.streamMs,
      totalMs,
      start: compiled.start,
      iconMatrix: compiled.iconMatrix || null,
      slots,
      regions: Object.keys(compiled.finalMod),
      bytes: Object.fromEntries(Object.entries(compiled.finalMod).map(([k, b]) => [k, b.length])),
    };
  }
}

async function readJsonBody(req) {
  const chunks = [];
  let total = 0;
  for await (const c of req) {
    total += c.length;
    if (total > 64 * 1024) throw new Error('Request body too large');
    chunks.push(c);
  }
  const raw = Buffer.concat(chunks).toString('utf8').trim();
  return raw ? JSON.parse(raw) : {};
}

function sendJson(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
  });
  res.end(body);
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  const apiKey = getApiKey();
  const bridge = new WidgetBridgeServer(opts, apiKey);
  await bridge.compiler.ensureStarted();

  const server = http.createServer(async (req, res) => {
    try {
      const url = new URL(req.url || '/', `http://${req.headers.host || '127.0.0.1'}`);
      if (req.method === 'GET' && (url.pathname === '/health' || url.pathname === '/status')) {
        sendJson(res, 200, bridge.statusSnapshot());
        return;
      }
      if (req.method === 'POST' && url.pathname === '/widget') {
        const body = await readJsonBody(req);
        const result = await bridge.startWidget(body);
        sendJson(res, 202, result);
        return;
      }
      if (req.method === 'GET' && url.pathname === '/pins') {
        sendJson(res, 200, { ok: true, items: bridge.pins });
        return;
      }
      if (req.method === 'POST' && (url.pathname === '/session/stop' || url.pathname === '/session/clear')) {
        await bridge.stopActive();
        sendJson(res, 200, { ok: true, status: 'stopped' });
        return;
      }
      if (req.method === 'POST' && url.pathname === '/test/generate') {
        const body = await readJsonBody(req);
        const result = await bridge.testGenerate(body);
        sendJson(res, 200, result);
        return;
      }
      sendJson(res, 404, { ok: false, error: 'Not found' });
    } catch (err) {
      bridge.log(`[http error] ${req.method} ${req.url}: ${err.message}`);
      sendJson(res, 400, { ok: false, error: err.message });
    }
  });

  const shutdown = async () => {
    await bridge.stopActive().catch(() => {});
    bridge.compiler.close();
    server.close(() => process.exit(0));
  };
  process.on('SIGINT', shutdown);
  process.on('SIGTERM', shutdown);

  server.listen(opts.port, opts.host, () => {
    bridge.log(`Widget bridge listening on http://${opts.host}:${opts.port} (model=${DEEPSEEK_MODEL}, serial=${opts.serial})`);
  });
}

export {
  detectEngine,
  extractAndValidateHtml,
  normalizeWidgetBody,
  parseRegions,
  compileValidatedRegions,
  normalizeIconMatrix,
  extractAndStripRnIcon,
  extractHtmlIcon,
  extractRnSlots,
  extractHtmlSlots,
  clampSlotBox,
  sanitizeSlotImagesPayload,
  encodeSlotImagesFrame,
  cropSlotsFromPng,
  prepareVisionJpeg,
};

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((err) => {
    console.error(`[fatal] ${err.message}`);
    process.exit(1);
  });
}
