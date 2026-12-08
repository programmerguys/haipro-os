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
  const firstLine = text.split('\n', 1)[0] ?? '';

  for (const method of ARTIFACT_METHODS) {
    const escaped = method.replace('/', '\\/');
    const methodRe = new RegExp(`(?:--method\\s+['"]?|\\b)${escaped}(?:['"]?(?:\\s|$))`);
    const match = methodRe.exec(firstLine);
    if (match) {
      // Ignore read-only shell commands that merely inspect files mentioning `artifacts/publish`.
      if (/\b(?:cat|grep|rg|head|tail|sed|awk|echo|ls|find|git)\b/.test(firstLine) && !/\bcontent\s+call\b/.test(firstLine)) {
        continue;
      }
      return {method, index: match.index, fromToolName: false};
    }
  }

  const cliMatch = /\b(?:haipro|agentos|taku)\s+artifacts\s+(publish|mark)\b/.exec(firstLine);
  if (cliMatch) {
    return {
      method: `artifacts/${cliMatch[1]}` as ArtifactMethod,
      index: cliMatch.index,
      fromToolName: false,
    };
  }

  return null;
}

function parseCallSpec(text: string, methodIndex: number): Record<string, unknown> {
  const firstLine = text.split('\n', 1)[0] ?? '';
  const slice = methodIndex >= 0 && methodIndex < firstLine.length ? firstLine.slice(methodIndex) : firstLine;
  const direct = jsonObjects(slice, 2)[0];
  if (direct) return direct;
  const unescaped = slice.replace(/'\\''/g, "'").replace(/\\"/g, '"');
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
