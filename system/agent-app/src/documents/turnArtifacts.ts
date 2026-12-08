/**
 * Pure parser for extracting Artifact deliverables published or marked during an assistant turn
 * (`artifacts/publish` / `artifacts/mark` tool calls in `block.activity`).
 *
 * Supports both shell `content call` / CLI invocations and MCP / dynamic tool calls
 * (`haipro_artifacts_publish`, `haipro_artifacts_mark`, etc.), with deduplication by `artifactId`.
 * Free of React and React Native imports so it runs directly in Node tests.
 */
import {jsonObjects} from '../model/delegation.ts';
import type {Activity} from '../model/session.ts';
import {normalizeArtifactSummary, type ArtifactSummary} from './documentClientCore.ts';

export type TurnArtifact = ArtifactSummary;

type ArtifactMethod = 'artifacts/publish' | 'artifacts/mark';

const ARTIFACT_METHODS: readonly ArtifactMethod[] = ['artifacts/publish', 'artifacts/mark'];
const ARTIFACT_ID_RE = /^[A-Za-z0-9][A-Za-z0-9_.:-]{1,127}$/;
const MENTIONED_ARTIFACT_ID_RE = /\bart_[0-9a-f]{16,64}\b/gi;
const READ_ONLY_ARTIFACT_CALL_RE = /\b(?:--method\s+['"]?|haipro\s+)artifacts(?:\/|\s+)(?:list|read)\b/;

const asRecord = (value: unknown): Record<string, unknown> =>
  value !== null && typeof value === 'object' && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : {};

const pickNonEmptyString = (value: unknown): string | undefined =>
  typeof value === 'string' && value.trim().length > 0 ? value.trim() : undefined;

function detectArtifactMethod(
  item: Pick<Activity, 'name' | 'titleKey' | 'text'>,
): {method: ArtifactMethod; index: number; fromToolName: boolean} | null {
  const toolLabel = `${item.name || ''} ${item.titleKey || ''}`.toLowerCase();
  for (const method of ARTIFACT_METHODS) {
    const dotted = method.replace('/', '.');
    const underscored = method.replace('/', '_');
    if (toolLabel.includes(method) || toolLabel.includes(dotted) || toolLabel.includes(underscored)) {
      return {method, index: 0, fromToolName: true};
    }
  }

  const text = item.text || '';
  if (!text) return null;
  const firstLine = text.split('\n', 1)[0] ?? '';

  for (const method of ARTIFACT_METHODS) {
    const escaped = method.replace('/', '\\/');
    const methodRe = new RegExp(`(?:--method\\s+['"]?|\\b)${escaped}(?:['"]?(?:\\s|$|[,)}\\]"']))`);
    const match = methodRe.exec(text);
    if (match) {
      // Ignore read-only shell commands that merely inspect source files mentioning `artifacts/publish`.
      const isReadOnlyInspect =
        /\b(?:cat|grep|rg|head|tail|sed|awk|echo|ls|find|git|strings)\b/.test(firstLine) &&
        !/\b(?:content\s+call|python3?|node|bash|sh)\b/.test(text);
      if (isReadOnlyInspect) {
        continue;
      }
      return {method, index: match.index, fromToolName: false};
    }
  }

  const cliMatch = /\b(?:haipro|agentos|taku)\s+artifacts\s+(publish|mark)\b/.exec(text);
  if (cliMatch) {
    return {
      method: `artifacts/${cliMatch[1]}` as ArtifactMethod,
      index: cliMatch.index,
      fromToolName: false,
    };
  }

  // Fallback for Bundle[{result=...}] or python/shell script outputs that published an artifact
  // without exposing `--method artifacts/publish` on the first line (e.g. truncated or heredoc scripts).
  if (!READ_ONLY_ARTIFACT_CALL_RE.test(text) && /"artifact"\s*:\s*\{[^}]*"artifactId"\s*:\s*"art_[0-9a-f]{16,}/i.test(text)) {
    return {method: 'artifacts/publish', index: 0, fromToolName: true};
  }

  return null;
}

function parseCallSpec(text: string, methodIndex: number): Record<string, unknown> {
  const lineEnd = text.indexOf('\n', Math.max(0, methodIndex));
  const lineSlice = lineEnd >= 0 ? text.slice(Math.max(0, methodIndex), lineEnd) : text.slice(Math.max(0, methodIndex));
  const direct = jsonObjects(lineSlice, 2)[0];
  if (direct) return direct;
  const unescaped = lineSlice.replace(/'\\''/g, "'").replace(/\\"/g, '"');
  return jsonObjects(unescaped, 2)[0] ?? {};
}

function unwrapArtifactRecord(
  obj: Record<string, unknown>,
  depth = 0,
): {failed: boolean; data: Record<string, unknown> | null} {
  if (obj.ok === false || obj.error !== undefined) {
    return {failed: true, data: null};
  }
  const id = pickNonEmptyString(obj.artifactId);
  if (id && ARTIFACT_ID_RE.test(id)) {
    return {failed: false, data: obj};
  }
  if (depth > 3) return {failed: false, data: null};
  for (const key of ['result', 'artifact', 'data']) {
    const inner = asRecord(obj[key]);
    if (Object.keys(inner).length > 0) {
      const nested = unwrapArtifactRecord(inner, depth + 1);
      if (nested.failed || nested.data) return nested;
    }
  }
  return {failed: false, data: null};
}

function parseArtifactAnswers(
  text: string,
  methodIndex: number,
  fromToolName: boolean,
): Record<string, unknown>[] {
  const results: Record<string, unknown>[] = [];
  const scan = (source: string) => {
    for (const raw of jsonObjects(source, 16)) {
      const unwrapped = unwrapArtifactRecord(raw);
      if (unwrapped.failed) continue;
      if (unwrapped.data) results.push(unwrapped.data);
    }
  };

  if (fromToolName) {
    scan(text);
    return results;
  }

  const newline = text.indexOf('\n', Math.max(0, methodIndex));
  if (newline >= 0) {
    scan(text.slice(newline + 1));
  }
  if (results.length === 0) {
    scan(text.slice(Math.max(0, methodIndex)));
  }
  return results;
}

/**
 * Extract all unique Artifact deliverables produced during one assistant turn from its activity steps.
 */
export function extractTurnArtifacts(
  activity: readonly Pick<Activity, 'id' | 'type' | 'titleKey' | 'name' | 'text' | 'status'>[] | undefined,
): TurnArtifact[] {
  if (!activity?.length) return [];

  const out: TurnArtifact[] = [];
  const byId = new Map<string, number>();

  for (const item of activity) {
    if (item.status === 'failed' || item.status === 'stopped') continue;
    const detected = detectArtifactMethod(item);
    if (!detected) continue;

    const spec = detected.fromToolName ? {} : parseCallSpec(item.text || '', detected.index);
    const answers = parseArtifactAnswers(item.text || '', detected.index, detected.fromToolName);

    for (const answer of answers) {
      const merged: Record<string, unknown> = {...answer};
      for (const key of ['title', 'summary', 'path', 'mimeType', 'nodeId', 'conversationId', 'projectId'] as const) {
        if (merged[key] === undefined || merged[key] === null || merged[key] === '') {
          if (spec[key] !== undefined && spec[key] !== null && spec[key] !== '') {
            merged[key] = spec[key];
          }
        }
      }
      const artifact = normalizeArtifactSummary(merged);
      if (!artifact) continue;

      const existingIdx = byId.get(artifact.artifactId);
      if (existingIdx !== undefined) {
        // Deduplicate by artifactId, filling any missing optional fields without duplicating the card.
        const prev = out[existingIdx];
        const summary = prev.summary ?? artifact.summary;
        const mimeType = prev.mimeType ?? artifact.mimeType;
        const sizeBytes = prev.sizeBytes ?? artifact.sizeBytes;
        const nodeId = prev.nodeId ?? artifact.nodeId;
        const conversationId = prev.conversationId ?? artifact.conversationId;
        const projectId = prev.projectId ?? artifact.projectId;
        const createdAt = prev.createdAt ?? artifact.createdAt;
        out[existingIdx] = {
          artifactId: prev.artifactId,
          title: prev.title || artifact.title,
          ...(summary !== undefined ? {summary} : {}),
          path: prev.path || artifact.path,
          ...(mimeType !== undefined ? {mimeType} : {}),
          ...(sizeBytes !== undefined ? {sizeBytes} : {}),
          ...(nodeId !== undefined ? {nodeId} : {}),
          ...(conversationId !== undefined ? {conversationId} : {}),
          ...(projectId !== undefined ? {projectId} : {}),
          ...(createdAt !== undefined ? {createdAt} : {}),
        };
      } else {
        byId.set(artifact.artifactId, out.length);
        out.push(artifact);
      }
    }
  }

  return out;
}

/** Extract unique `art_<hex>` artifact IDs referenced in assistant reply prose, in order of appearance. */
export function extractArtifactIdsFromText(text: string | undefined): string[] {
  if (!text) return [];
  const seen = new Set<string>();
  const out: string[] = [];
  MENTIONED_ARTIFACT_ID_RE.lastIndex = 0;
  let m: RegExpExecArray | null;
  while ((m = MENTIONED_ARTIFACT_ID_RE.exec(text)) !== null) {
    const id = m[0];
    if (!seen.has(id)) {
      seen.add(id);
      out.push(id);
    }
  }
  return out;
}

function inferMentionedTitle(text: string, artifactId: string): string | undefined {
  const idx = text.indexOf(artifactId);
  if (idx <= 0) return undefined;
  const prefix = text.slice(Math.max(0, idx - 120), idx);
  const match = /《([^《》\r\n]{1,80})》[^《》\r\n]{0,12}$/.exec(prefix);
  return match?.[1]?.trim() || undefined;
}

function mergeArtifactRecords(primary: TurnArtifact, enrichment: TurnArtifact): TurnArtifact {
  const summary = primary.summary ?? enrichment.summary;
  const mimeType = primary.mimeType ?? enrichment.mimeType;
  const sizeBytes = primary.sizeBytes ?? enrichment.sizeBytes;
  const nodeId = primary.nodeId ?? enrichment.nodeId;
  const conversationId = primary.conversationId ?? enrichment.conversationId;
  const projectId = primary.projectId ?? enrichment.projectId;
  const createdAt = primary.createdAt ?? enrichment.createdAt;
  const title = primary.title && primary.title !== primary.artifactId ? primary.title : enrichment.title || primary.title;
  return {
    artifactId: primary.artifactId,
    title,
    ...(summary !== undefined ? {summary} : {}),
    path: primary.path || enrichment.path,
    ...(mimeType !== undefined ? {mimeType} : {}),
    ...(sizeBytes !== undefined ? {sizeBytes} : {}),
    ...(nodeId !== undefined ? {nodeId} : {}),
    ...(conversationId !== undefined ? {conversationId} : {}),
    ...(projectId !== undefined ? {projectId} : {}),
    ...(createdAt !== undefined ? {createdAt} : {}),
  };
}

export interface MergeTurnArtifactsOptions {
  replyText?: string;
  conversationArtifacts?: readonly ArtifactSummary[];
  conversationId?: string;
  projectId?: string;
  startedAtMs?: number;
  completedAtMs?: number;
}

const EMPTY_ARTIFACTS: readonly ArtifactSummary[] = Object.freeze([]);

/** Build a stable scope key binding cached `conversationArtifacts` to the active bot/conversation. */
export function buildArtifactScopeKey(scope: {projectId?: string; conversationId?: string}): string {
  const projectId = pickNonEmptyString(scope.projectId);
  const conversationId = pickNonEmptyString(scope.conversationId);
  if (!projectId && !conversationId) return '';
  return `${projectId || ''}|${conversationId || ''}`;
}

/** Return cached artifacts only when they belong to the current `scopeKey` (zero cross-conversation bleed). */
export function selectScopedArtifacts(
  state: {key: string; rows: readonly ArtifactSummary[]},
  scopeKey: string,
): readonly ArtifactSummary[] {
  if (!scopeKey || state.key !== scopeKey) return EMPTY_ARTIFACTS;
  return state.rows;
}

/** Build a scoped main-chat `artifacts/list` request, refusing unfiltered `{}` queries when no ID is known. */
export function buildMainArtifactsRequest(
  sessionId?: string,
  resolvedPrimaryId?: string,
): {conversationId: string} | null {
  const conversationId = pickNonEmptyString(sessionId) ?? pickNonEmptyString(resolvedPrimaryId);
  return conversationId ? {conversationId} : null;
}

function matchesTimeWindowScope(
  item: ArtifactSummary,
  expectedConversationId: string | undefined,
  expectedProjectId: string | undefined,
): boolean {
  const itemConversationId = pickNonEmptyString(item.conversationId);
  const itemProjectId = pickNonEmptyString(item.projectId);
  if (expectedProjectId && itemProjectId && itemProjectId !== expectedProjectId) {
    return false;
  }
  if (expectedConversationId && itemConversationId && itemConversationId !== expectedConversationId) {
    return false;
  }
  if (expectedConversationId && !expectedProjectId && itemProjectId && itemConversationId !== expectedConversationId) {
    return false;
  }
  if (expectedProjectId && !expectedConversationId && itemConversationId && itemProjectId !== expectedProjectId) {
    return false;
  }
  return true;
}

/**
 * Combine activity-extracted turn artifacts with:
 * 1. `art_<hex>` IDs explicitly mentioned in the reply prose (enriched from `conversationArtifacts`,
 *    or rendered as a clickable card immediately if `artifacts/list` has not loaded yet);
 * 2. `conversationArtifacts` created within this turn's `[startedAtMs, completedAtMs]` window,
 *    skipping any artifact whose `conversationId` or `projectId` conflicts with the active scope.
 */
export function mergeTurnArtifacts(
  fromActivity: readonly TurnArtifact[],
  options: MergeTurnArtifactsOptions = {},
): TurnArtifact[] {
  const byCatalogId = new Map<string, ArtifactSummary>();
  if (options.conversationArtifacts?.length) {
    for (const item of options.conversationArtifacts) {
      if (item?.artifactId && !byCatalogId.has(item.artifactId)) {
        byCatalogId.set(item.artifactId, item);
      }
    }
  }

  const out: TurnArtifact[] = [];
  const seen = new Set<string>();

  for (const item of fromActivity) {
    if (seen.has(item.artifactId)) continue;
    seen.add(item.artifactId);
    const catalog = byCatalogId.get(item.artifactId);
    out.push(catalog ? mergeArtifactRecords(item, catalog) : item);
  }

  for (const id of extractArtifactIdsFromText(options.replyText)) {
    if (seen.has(id)) continue;
    seen.add(id);
    const catalog = byCatalogId.get(id);
    if (catalog) {
      out.push(catalog);
    } else {
      const inferredTitle = options.replyText ? inferMentionedTitle(options.replyText, id) : undefined;
      out.push({
        artifactId: id,
        title: inferredTitle || id,
        path: '',
      });
    }
  }

  const start = options.startedAtMs;
  const end = options.completedAtMs;
  const expectedConversationId = pickNonEmptyString(options.conversationId);
  const expectedProjectId = pickNonEmptyString(options.projectId);
  if (
    options.conversationArtifacts?.length &&
    typeof start === 'number' &&
    Number.isFinite(start) &&
    start > 0 &&
    typeof end === 'number' &&
    Number.isFinite(end) &&
    end >= start
  ) {
    for (const item of options.conversationArtifacts) {
      if (!item?.artifactId || seen.has(item.artifactId)) continue;
      if (!matchesTimeWindowScope(item, expectedConversationId, expectedProjectId)) continue;
      if (typeof item.createdAt !== 'number' || !Number.isFinite(item.createdAt)) continue;
      if (item.createdAt >= start - 2_000 && item.createdAt <= end + 5_000) {
        seen.add(item.artifactId);
        out.push(item);
      }
    }
  }

  return out;
}
