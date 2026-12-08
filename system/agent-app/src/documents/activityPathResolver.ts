/**
 * Pure resolver for bare filenames and relative paths clicked inside an assistant reply
 * (e.g. `bus.json`, `bus.json:12`, `src/App.tsx`).
 *
 * Resolution order:
 * 1. Explicit absolute / home-relative / URI paths are returned as-is.
 * 2. Latest matching absolute path seen in the current turn's `activity` (tool args & outputs),
 *    automatically carrying the remote `nodeId` when the matching step ran on a remote node.
 * 3. Current Bot's `paths` / `defaultCwd` fallback directories.
 * 4. Otherwise marked `unresolved` so the UI shows a clear missing-path message without
 *    sending an invalid bare filename to `files/read`.
 *
 * Free of React and React Native imports so it runs directly in Node tests.
 */
import {jsonObjects} from '../model/delegation.ts';
import type {Activity} from '../model/session.ts';
import {isAbsoluteOrUriPath, parseDocumentTarget, resolveDocumentPath} from './documentTarget.ts';

export type ActivityStepLike = Pick<Activity, 'id' | 'type' | 'titleKey' | 'name' | 'node' | 'text' | 'status'>;

export interface ResolvedActivityTarget {
  /** Resolved absolute / home-relative / URI path, or `''` when unresolved. */
  path: string;
  /** Optional 1-based start line parsed from the raw target. */
  line?: number;
  /** Optional 1-based inclusive end line parsed from the raw target. */
  endLine?: number;
  /** Remote node ID inferred from the matching activity step, if any. */
  nodeId?: string;
  /** How the path was resolved. */
  source: 'explicit' | 'activity' | 'fallback' | 'unresolved';
  /** Normalized relative/bare query string (without `:line` / `#L...`). */
  query: string;
}

const NODE_ID_RE = /^[a-z0-9][a-z0-9_-]{0,31}$/;
const LOCAL_NODE_NAMES = new Set(['local', 'phone', 'android', 'device', 'self']);

// Matches quoted absolute or home-relative paths (supports spaces inside quotes).
const QUOTED_PATH_RE = /(["'`])((?:~\/|\/(?!\/))[^"'`\r\n]+?)\1/g;

// Matches unquoted Unix absolute or home-relative paths after a non-path boundary.
// Stops before `:`, whitespace, quotes, brackets, and common trailing punctuation so
// `/data/local/agentos/events/bus.json:12` cleanly yields `/data/local/agentos/events/bus.json`.
const UNQUOTED_PATH_RE = /(?:^|[\s"'`([{=,:;<>])((?:~\/|\/(?!\/))[A-Za-z0-9._@+%-]+(?:\/[A-Za-z0-9._@+%-]+)*)/g;

const NODE_FLAG_RE = /(?:(?:--node-id|--node)[\s=]+|(?:nodeId|node_id)=|remote:)([a-z0-9][a-z0-9_-]{0,31})\b/gi;

function normalizeRemoteNodeId(raw: unknown): string | undefined {
  if (typeof raw !== 'string') return undefined;
  const trimmed = raw.trim().toLowerCase();
  if (!trimmed || LOCAL_NODE_NAMES.has(trimmed)) return undefined;
  return NODE_ID_RE.test(trimmed) ? trimmed : undefined;
}

function asRecord(value: unknown): Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : {};
}

function cleanCandidatePath(raw: string): string {
  const trimmed = raw.trim().replace(/[),.;]+$/, '');
  if (!trimmed) return '';
  // Strip any `:line` / `#L...` suffix attached inside quoted paths.
  const parsed = parseDocumentTarget(trimmed);
  return parsed.path.replace(/\/+$/, '');
}

/** Extract absolute and home-relative filesystem paths appearing in a block of tool text, in order. */
export function extractAbsolutePathsFromText(text: string): string[] {
  if (!text) return [];
  const matches: {index: number; path: string}[] = [];
  const quotedRanges: [number, number][] = [];

  QUOTED_PATH_RE.lastIndex = 0;
  let m: RegExpExecArray | null;
  while ((m = QUOTED_PATH_RE.exec(text)) !== null) {
    const cleaned = cleanCandidatePath(m[2]);
    if (cleaned && (cleaned.startsWith('/') || cleaned.startsWith('~/'))) {
      matches.push({index: m.index, path: cleaned});
      quotedRanges.push([m.index, m.index + m[0].length]);
    }
  }

  UNQUOTED_PATH_RE.lastIndex = 0;
  while ((m = UNQUOTED_PATH_RE.exec(text)) !== null) {
    const start = m.index + m[0].length - m[1].length;
    if (quotedRanges.some(([qStart, qEnd]) => start >= qStart && start < qEnd)) {
      continue;
    }
    const cleaned = cleanCandidatePath(m[1]);
    if (cleaned && (cleaned.startsWith('/') || cleaned.startsWith('~/'))) {
      matches.push({index: start, path: cleaned});
    }
  }

  matches.sort((a, b) => a.index - b.index);
  return matches.map(item => item.path);
}

/** Infer a remote `nodeId` from an activity step's metadata, JSON payloads, or CLI flags. */
export function inferActivityNodeId(item: Partial<ActivityStepLike>): string | undefined {
  const direct = normalizeRemoteNodeId(item.node);
  if (direct) return direct;

  const text = item.text || '';
  if (!text) return undefined;

  for (const obj of jsonObjects(text, 16)) {
    const candidates: unknown[] = [
      obj.nodeId,
      obj.node_id,
      obj.node,
      asRecord(obj.params).nodeId,
      asRecord(obj.result).nodeId,
      asRecord(obj.data).nodeId,
      asRecord(obj.card).nodeId,
    ];
    for (const candidate of candidates) {
      const id = normalizeRemoteNodeId(candidate);
      if (id) return id;
    }
  }

  NODE_FLAG_RE.lastIndex = 0;
  let lastFlagNode: string | undefined;
  let m: RegExpExecArray | null;
  while ((m = NODE_FLAG_RE.exec(text)) !== null) {
    const id = normalizeRemoteNodeId(m[1]);
    if (id) lastFlagNode = id;
  }
  return lastFlagNode;
}

/** True when an absolute path clearly belongs to local Android storage rather than a remote Mac. */
export function isLocalAndroidPath(path: string): boolean {
  return (
    path.startsWith('/data/') ||
    path.startsWith('/sdcard/') ||
    path.startsWith('/storage/') ||
    path.startsWith('/system/') ||
    path.startsWith('/vendor/')
  );
}

function normalizeFallbackPaths(
  fallbackPaths?: readonly (string | undefined | null)[] | string,
): string[] {
  if (!fallbackPaths) return [];
  const list = typeof fallbackPaths === 'string' ? [fallbackPaths] : fallbackPaths;
  const out: string[] = [];
  for (const entry of list) {
    if (typeof entry !== 'string') continue;
    const trimmed = entry.trim();
    if (trimmed && isAbsoluteOrUriPath(trimmed)) {
      out.push(trimmed);
    }
  }
  return out;
}

/**
 * Resolve a bare filename or relative path (e.g. `bus.json`, `bus.json:12`, `src/App.tsx`)
 * using the current turn's `activity` first, then `fallbackPaths` (`paths` / `defaultCwd`).
 */
export function resolveBareFilenameFromActivity(
  rawTarget: string,
  activity?: readonly Partial<ActivityStepLike>[],
  fallbackPaths?: readonly (string | undefined | null)[] | string,
): ResolvedActivityTarget {
  const parsed = parseDocumentTarget(rawTarget);
  const lineFields = {
    ...(parsed.line !== undefined ? {line: parsed.line} : {}),
    ...(parsed.endLine !== undefined ? {endLine: parsed.endLine} : {}),
  };

  if (!parsed.path) {
    return {path: '', ...lineFields, source: 'unresolved', query: ''};
  }

  if (isAbsoluteOrUriPath(parsed.path)) {
    return {
      path: parsed.path,
      ...lineFields,
      source: 'explicit',
      query: parsed.path,
    };
  }

  const rel = parsed.path.replace(/^\.\//, '').replace(/\/+$/, '');
  if (!rel) {
    return {path: '', ...lineFields, source: 'unresolved', query: ''};
  }

  const suffix = `/${rel}`;

  // 1. Search the current turn's activity from newest step to oldest, and latest occurrence within each step.
  if (activity?.length) {
    for (let i = activity.length - 1; i >= 0; i--) {
      const item = activity[i];
      if (!item?.text) continue;
      const paths = extractAbsolutePathsFromText(item.text);
      for (let j = paths.length - 1; j >= 0; j--) {
        const candidate = paths[j];
        if (candidate === suffix || candidate.endsWith(suffix)) {
          const nodeId = inferActivityNodeId(item);
          return {
            path: candidate,
            ...lineFields,
            ...(nodeId ? {nodeId} : {}),
            source: 'activity',
            query: rel,
          };
        }
      }
    }
  }

  // 2. Fallback to Bot `paths` / `defaultCwd`.
  const bases = normalizeFallbackPaths(fallbackPaths);
  if (bases.length > 0) {
    return {
      path: resolveDocumentPath(rel, bases[0]),
      ...lineFields,
      source: 'fallback',
      query: rel,
    };
  }

  // 3. Unresolvable bare filename — do not send an invalid relative path to `files/read`.
  return {
    path: '',
    ...lineFields,
    source: 'unresolved',
    query: rel,
  };
}
