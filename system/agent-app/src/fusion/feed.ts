// SPDX-License-Identifier: Apache-2.0
/**
 * The Fusion snapshot on the JS side (spec/fusion/feed.schema.json, contract §1.3): the -1 page's run strip and
 * tabs (FM-5) read the same `haipro.fusion-feed/1` the notch reads. Pure logic, no React or Expo import, so node
 * tests drive it; the live handle is `liveOs` (src/native/liveOsInstall.ts).
 *
 * The reader rule every Fusion client shares: only a larger `seq` replaces the held snapshot, and another `boot`
 * (the broker restarted and its seq started again) re-aligns. `watch` long-polls `fusion.feed.wait` through
 * `liveOsCallAsync` while it has listeners, so the native module needs no event of its own.
 */
import type {LiveOs, LiveOsAnswer} from '../native/liveOs';

export type FusionTaskState = 'running' | 'needs' | 'done' | 'failed' | 'stopped';
export type FusionTaskSource = 'task' | 'delegate' | 'event' | 'workspace' | 'probe';

export interface FusionTask {
  id: string;
  source: FusionTaskSource;
  state: FusionTaskState;
  title: string;
  origin: {node: string; nodeLabel: string; agent: string};
  threadId: string | null;
  startedAt: number;
  updatedAt: number;
  progress: {done: number; total: number} | null;
  needs: {askId: string; text: string; options: {id: string; label: string; primary?: boolean}[]; answerable: boolean} | null;
  result: {text: string} | null;
  ack: boolean;
  tracked: boolean;
  hidden: boolean;
}

export interface FusionFleetNode { id: string; label: string; online: boolean; agents: string[]; running: number; needs: number }

export interface FusionSnapshot {
  seq: number;
  at: number;
  boot: string;
  /** Absent until FM-1's group publishes tasks. */
  tasks?: FusionTask[];
  counts?: {running: number; needs: number; done: number};
  budget?: {hourLimit: number; hourUsed: number; dayGrown: number; daySilenced: number};
  field?: Record<string, unknown> | null;
  fleet?: {ready: boolean; nodes: FusionFleetNode[]; latest?: {title: string; endedAt: number} | null} | null;
  saved?: {count: number; latestAt: number} | null;
  sidekey?: {down: boolean; downAt: number; upAt: number; edge: number} | null;
}

export const FUSION_FEED_SCHEMA = 'haipro.fusion-feed/1';
export const FUSION_WAIT_MS = 25_000;

type Json = Record<string, unknown>;
class Invalid extends Error {}

const isRecord = (v: unknown): v is Json => v !== null && typeof v === 'object' && !Array.isArray(v);
const need = (condition: boolean): void => { if (!condition) throw new Invalid(); };
const whole = (v: unknown): number => { need(typeof v === 'number' && Number.isInteger(v) && v >= 0); return v as number; };
const text = (v: unknown, max: number): string => { need(typeof v === 'string' && v.length <= max); return v as string; };
const bool = (v: unknown): boolean => { need(typeof v === 'boolean'); return v as boolean; };
const exact = (o: unknown, keys: string[]): Json => {
  need(isRecord(o));
  const record = o as Json;
  need(Object.keys(record).length === keys.length && keys.every(k => k in record));
  return record;
};
const record = (o: unknown, required: string[], optional: string[] = []): Json => {
  need(isRecord(o));
  const r = o as Json;
  for (const key of Object.keys(r)) need(required.includes(key) || optional.includes(key));
  for (const key of required) need(key in r);
  return r;
};

const TOP = ['schema', 'seq', 'at', 'boot', 'tasks', 'counts', 'budget', 'field', 'fleet', 'saved', 'sidekey'];
const SOURCES = new Set(['task', 'delegate', 'event', 'workspace', 'probe']);
const STATES = new Set(['running', 'needs', 'done', 'failed', 'stopped']);
const TASK_KEYS = ['id', 'source', 'state', 'title', 'origin', 'threadId', 'startedAt', 'updatedAt', 'progress', 'needs', 'result', 'ack', 'tracked', 'hidden'];

function task(value: unknown): FusionTask {
  const t = exact(value, TASK_KEYS);
  need(SOURCES.has(t.source as string) && STATES.has(t.state as string));
  const id = text(t.id, 128);
  need(id.length > 0);
  const origin = exact(t.origin, ['node', 'nodeLabel', 'agent']);
  let progress: FusionTask['progress'] = null;
  if (t.progress !== null) {
    const p = exact(t.progress, ['done', 'total']);
    progress = {done: whole(p.done), total: whole(p.total)};
    need(progress.total >= 1);
  }
  let needs: FusionTask['needs'] = null;
  if (t.needs !== null) {
    const n = exact(t.needs, ['askId', 'text', 'options', 'answerable']);
    need(Array.isArray(n.options) && (n.options as unknown[]).length <= 8);
    const askId = text(n.askId, 128);
    need(askId.length > 0);
    needs = {askId, text: text(n.text, 600), answerable: bool(n.answerable), options: (n.options as unknown[]).map(item => {
      const o = record(item, ['id', 'label'], ['primary']);
      const optionId = text(o.id, 64);
      need(optionId.length > 0);
      return {id: optionId, label: text(o.label, 80), ...('primary' in o ? {primary: bool(o.primary)} : {})};
    })};
  }
  let result: FusionTask['result'] = null;
  if (t.result !== null) result = {text: text(exact(t.result, ['text']).text, 4800)};
  return {
    id, source: t.source as FusionTaskSource, state: t.state as FusionTaskState, title: text(t.title, 240),
    origin: {node: text(origin.node, 128), nodeLabel: text(origin.nodeLabel, 128), agent: text(origin.agent, 64)},
    threadId: t.threadId === null ? null : text(t.threadId, 128),
    startedAt: whole(t.startedAt), updatedAt: whole(t.updatedAt), progress, needs, result,
    ack: bool(t.ack), tracked: bool(t.tracked), hidden: bool(t.hidden),
  };
}

function strict(value: unknown): FusionSnapshot {
  const o = record(value, ['schema', 'seq', 'at', 'boot'], TOP);
  need(o.schema === FUSION_FEED_SCHEMA);
  const boot = text(o.boot, 64);
  need(boot.length > 0);
  const out: FusionSnapshot = {seq: whole(o.seq), at: whole(o.at), boot};
  if ('tasks' in o) {
    need(Array.isArray(o.tasks) && (o.tasks as unknown[]).length <= 64);
    out.tasks = (o.tasks as unknown[]).map(task);
  }
  if ('counts' in o) {
    const c = exact(o.counts, ['running', 'needs', 'done']);
    out.counts = {running: whole(c.running), needs: whole(c.needs), done: whole(c.done)};
  }
  if ('budget' in o) {
    const b = exact(o.budget, ['hourLimit', 'hourUsed', 'dayGrown', 'daySilenced']);
    out.budget = {hourLimit: whole(b.hourLimit), hourUsed: whole(b.hourUsed), dayGrown: whole(b.dayGrown), daySilenced: whole(b.daySilenced)};
  }
  if ('field' in o) { need(o.field === null || isRecord(o.field)); out.field = o.field as Json | null; }
  if ('fleet' in o) {
    if (o.fleet === null) out.fleet = null;
    else {
      const f = record(o.fleet, ['ready', 'nodes'], ['latest']);
      need(Array.isArray(f.nodes) && (f.nodes as unknown[]).length <= 32);
      const nodes = (f.nodes as unknown[]).map(item => {
        const n = exact(item, ['id', 'label', 'online', 'agents', 'running', 'needs']);
        need(Array.isArray(n.agents) && (n.agents as unknown[]).length <= 16);
        const nodeId = text(n.id, 128);
        need(nodeId.length > 0);
        return {id: nodeId, label: text(n.label, 128), online: bool(n.online), agents: (n.agents as unknown[]).map(a => text(a, 64)),
          running: whole(n.running), needs: whole(n.needs)};
      });
      let latest: {title: string; endedAt: number} | null | undefined;
      if ('latest' in f) latest = f.latest === null ? null : (() => { const l = exact(f.latest, ['title', 'endedAt']); return {title: text(l.title, 240), endedAt: whole(l.endedAt)}; })();
      out.fleet = {ready: bool(f.ready), nodes, ...(latest !== undefined ? {latest} : {})};
    }
  }
  if ('saved' in o) {
    out.saved = o.saved === null ? null : (() => { const s = exact(o.saved, ['count', 'latestAt']); return {count: whole(s.count), latestAt: whole(s.latestAt)}; })();
  }
  if ('sidekey' in o) {
    out.sidekey = o.sidekey === null ? null : (() => {
      const k = exact(o.sidekey, ['down', 'downAt', 'upAt', 'edge']);
      return {down: bool(k.down), downAt: whole(k.downAt), upAt: whole(k.upAt), edge: whole(k.edge)};
    })();
  }
  return out;
}

/** The snapshot in [value] (an object or its JSON text), or null when it does not fit the schema. Never throws. */
export function parseSnapshot(value: unknown): FusionSnapshot | null {
  try {
    const parsed = typeof value === 'string' ? JSON.parse(value) as unknown : value;
    return strict(parsed);
  } catch {
    return null;
  }
}

/** The shared reader rule: does [next] replace [held]? */
export function replaces(held: FusionSnapshot | null, next: FusionSnapshot): boolean {
  return held === null || next.boot !== held.boot || next.seq > held.seq;
}

export interface FeedOptions {
  /** Pause after a failed wait before the next one (ms). */
  retryMs?: number;
  sleep?: (ms: number) => Promise<void>;
}

/** Codes that mean "this runtime has no Fusion feed at all": the loop stops instead of retrying. */
const ABSENT = new Set(['LIVEOS_UNAVAILABLE', 'LIVEOS_UNKNOWN_CALL']);

export function createFeed(liveOs: LiveOs, options: FeedOptions = {}) {
  const retryMs = options.retryMs ?? 2_000;
  const sleep = options.sleep ?? ((ms: number) => new Promise<void>(resolve => setTimeout(resolve, ms)));
  const listeners = new Set<(snapshot: FusionSnapshot) => void>();
  let latest: FusionSnapshot | null = null;
  let running = false;

  const accept = (answer: LiveOsAnswer): 'stop' | 'retry' | 'ok' => {
    if (!answer.ok) return ABSENT.has(answer.code) ? 'stop' : 'retry';
    const next = parseSnapshot(answer.snapshot);
    if (next && replaces(latest, next)) {
      latest = next;
      for (const listener of [...listeners]) {
        try { listener(next); } catch { /* one listener's error must not stop the feed */ }
      }
    }
    return 'ok';
  };

  async function loop() {
    running = true;
    try {
      while (listeners.size > 0) {
        const answer = await liveOs.callAsync('fusion.feed.wait', {
          afterSeq: latest?.seq ?? -1, timeoutMs: FUSION_WAIT_MS, ...(latest ? {boot: latest.boot} : {}),
        });
        const verdict = accept(answer);
        if (verdict === 'stop') return;
        if (verdict === 'retry' && listeners.size > 0) await sleep(retryMs);
      }
    } finally {
      running = false;
    }
  }

  return {
    /** The latest snapshot this feed has seen (null before the first one). */
    read(): FusionSnapshot | null {
      return latest;
    },
    /** Calls [listener] with every newer snapshot; polling runs while at least one listener is registered. */
    watch(listener: (snapshot: FusionSnapshot) => void): {remove(): void} {
      listeners.add(listener);
      if (latest) listener(latest);
      if (!running) void loop();
      return {remove() { listeners.delete(listener); }};
    },
  };
}

export type FusionFeed = ReturnType<typeof createFeed>;
