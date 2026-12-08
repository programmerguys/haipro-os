/**
 * Cross-session outbound message dispatches extracted from an assistant turn's tool-call activity.
 *
 * When the assistant sends a message to another Bot or conversation on this phone (via `sessions/send`,
 * `sessions/create` with a `prompt`, or compatible `projects/send` / `chat/send` calls), this module
 * extracts structured dispatch records, resolves target Bot/conversation names, and locates the
 * corresponding message block in the target conversation for jump-and-highlight navigation.
 *
 * Free of React and React Native imports so it runs in plain Node tests.
 */
import {jsonObjects} from './delegation.ts';
import type {ProjectIcon, ProjectSummary} from './projects.ts';
import type {Activity, MessageBlock, ThreadSummary} from './session.ts';

export type OutboundDispatchMethod = 'sessions/send' | 'sessions/create' | 'projects/send' | 'chat/send';

export interface OutboundDispatch {
  /** Stable identifier for list keys and deduplication (taskId / targetMessageId / activityId). */
  id: string;
  /** The activity item id in the sending assistant turn. */
  activityId: string;
  /** Tool method that performed the send. */
  method: OutboundDispatchMethod;
  /** Target Bot/Project ID when known or resolved from the projects list. */
  targetProjectId?: string;
  /** Target local conversation/thread ID on this phone. */
  targetConversationId: string;
  /** Display name of the target Bot or conversation. */
  targetName: string;
  /** Project icon key when the target is a Bot/Project, used for soft accent styling. */
  targetIcon?: ProjectIcon;
  /** Full message text sent to the target conversation (sanitized). */
  messageText: string;
  /** Compact single/two-line preview text for the dispatch sheet. */
  previewText: string;
  /** Explicit message id in the target conversation, if returned by the broker/tool. */
  targetMessageId?: string;
  /** Broker taskId queued in the target conversation, if returned. */
  taskId?: string;
  /** Timestamp hint (ms) of when the sending turn ran, used as a fallback matching window. */
  sentAtMs?: number;
}

export interface ExtractOutboundOptions {
  /** Current conversation ID; dispatches targeting this conversation are excluded. */
  currentConversationId?: string;
  /** Current Bot/Project ID; dispatches targeting this project are excluded. */
  currentProjectId?: string;
  /** Projects (Bots) list used to resolve target names, icons and project↔conversation links. */
  projects?: readonly Pick<ProjectSummary, 'id' | 'name' | 'icon' | 'conversationId'>[];
  /** Thread summaries used to resolve conversation titles when not bound to a Project. */
  threads?: readonly Pick<ThreadSummary, 'id' | 'title'>[];
  /** Timestamp hint (ms) for the sending turn (e.g. completedAtMs || startedAtMs). */
  sentAtMs?: number;
}

const OUTBOUND_METHODS: readonly OutboundDispatchMethod[] = [
  'sessions/send',
  'sessions/create',
  'projects/send',
  'chat/send',
];

const ID_RE = /^[A-Za-z0-9][A-Za-z0-9_.:/@-]{0,127}$/;
const MESSAGE_MAX = 4000;
const PREVIEW_MAX = 180;

const asRecord = (value: unknown): Record<string, unknown> =>
  value !== null && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {};

const cleanText = (value: unknown, max = MESSAGE_MAX): string =>
  typeof value === 'string'
    ? value.replace(/[\u0000-\u0008\u000b-\u001f\u007f]+/g, ' ').trim().slice(0, max)
    : '';

const cleanId = (value: unknown): string => {
  const s = cleanText(value, 128);
  return ID_RE.test(s) ? s : '';
};

const makePreview = (text: string): string => {
  const compact = text.replace(/\s+/g, ' ').trim();
  return compact.length > PREVIEW_MAX ? `${compact.slice(0, PREVIEW_MAX - 1)}…` : compact;
};

/** Unwrap a broker/MCP result envelope (`{"ok":true,"result":{...}}`) and report explicit failure. */
function unwrapResult(obj: Record<string, unknown>): {failed: boolean; data: Record<string, unknown>} {
  if (obj.ok === false || obj.error !== undefined) return {failed: true, data: obj};
  const inner = asRecord(obj.result);
  if (Object.keys(inner).length > 0) {
    if (inner.ok === false || inner.error !== undefined) return {failed: true, data: inner};
    return {failed: false, data: inner};
  }
  const data = asRecord(obj.data);
  if (Object.keys(data).length > 0) {
    if (data.ok === false || data.error !== undefined) return {failed: true, data: data};
    return {failed: false, data};
  }
  return {failed: false, data: obj};
}

/** Detect which outbound method an activity invoked, ignoring unrelated reads/commands. */
function detectMethod(item: Pick<Activity, 'name' | 'titleKey' | 'text'>): {method: OutboundDispatchMethod; index: number} | null {
  const text = item.text || '';
  const firstLine = text.split('\n', 1)[0] ?? '';

  // 1. Direct tool name / titleKey match (MCP / dynamic tool calls)
  const toolLabel = `${item.name || ''} ${item.titleKey || ''}`.toLowerCase();
  for (const method of OUTBOUND_METHODS) {
    const dotted = method.replace('/', '.');
    const underscored = method.replace('/', '_');
    if (toolLabel.includes(method) || toolLabel.includes(dotted) || toolLabel.includes(underscored)) {
      return {method, index: 0};
    }
  }

  // 2. Shell invocation on the command line (e.g. `content call ... --method sessions/send --arg '...'`
  //    or `haipro sessions send ...` / `haipro projects send ...`).
  for (const method of OUTBOUND_METHODS) {
    // Require `--method <method>` or quoted/space-delimited method token on the command line,
    // avoiding accidental hits inside arbitrary command output or file contents.
    const escaped = method.replace('/', '\\/');
    const methodRe = new RegExp(`(?:--method\\s+['"]?|\\b)${escaped}(?:['"]?(?:\\s|$))`);
    const match = methodRe.exec(firstLine);
    if (match) {
      // Guard against shell commands that merely inspect/grep/cat files mentioning `sessions/send`.
      if (/\b(?:cat|grep|rg|head|tail|sed|awk|echo|ls|find|git)\b/.test(firstLine) && !/\bcontent\s+call\b/.test(firstLine)) {
        continue;
      }
      return {method, index: match.index};
    }
  }

  // 3. Space-separated CLI form: `haipro projects send ...` / `haipro sessions send ...`
  const cliMatch = /\b(?:haipro|agentos|taku)\s+(sessions|projects|chat)\s+(send|create)\b/.exec(firstLine);
  if (cliMatch) {
    const candidate = `${cliMatch[1]}/${cliMatch[2]}` as OutboundDispatchMethod;
    if ((OUTBOUND_METHODS as readonly string[]).includes(candidate)) {
      return {method: candidate, index: cliMatch.index};
    }
  }

  return null;
}

/** Parse the JSON arguments passed to the tool call on the first line (or before Result:). */
function parseCallSpec(text: string, methodIndex: number): Record<string, unknown> {
  const firstLine = text.split('\n', 1)[0] ?? '';
  const slice = methodIndex >= 0 && methodIndex < firstLine.length ? firstLine.slice(methodIndex) : firstLine;
  const direct = jsonObjects(slice, 2)[0];
  if (direct) return direct;
  const unescaped = slice.replace(/'\\''/g, "'").replace(/\\"/g, '"');
  return jsonObjects(unescaped, 2)[0] ?? {};
}

/** Parse the tool's response JSON (after the command line, or in a Bundle line). */
function parseCallAnswer(text: string, methodIndex: number): {failed: boolean; data: Record<string, unknown>} | null {
  const newline = text.indexOf('\n', Math.max(0, methodIndex));
  const tail = newline >= 0 ? text.slice(newline + 1) : '';
  const objects = tail ? jsonObjects(tail, 8) : [];
  // Prefer the last JSON object carrying ok/result/sent/queued/sessionId/conversationId/taskId/messageId
  for (let i = objects.length - 1; i >= 0; i--) {
    const raw = objects[i];
    if ('ok' in raw || 'result' in raw || 'sent' in raw || 'queued' in raw || 'taskId' in raw || 'messageId' in raw || 'sessionId' in raw || 'conversationId' in raw) {
      return unwrapResult(raw);
    }
  }
  return null;
}

/**
 * Extract all cross-session outbound dispatches from an assistant turn's activity list.
 */
export function extractOutboundDispatches(
  activity: readonly Pick<Activity, 'id' | 'type' | 'titleKey' | 'name' | 'text' | 'status'>[],
  options: ExtractOutboundOptions = {},
): OutboundDispatch[] {
  if (!activity?.length) return [];

  const projectsById = new Map<string, Pick<ProjectSummary, 'id' | 'name' | 'icon' | 'conversationId'>>();
  const projectsByConv = new Map<string, Pick<ProjectSummary, 'id' | 'name' | 'icon' | 'conversationId'>>();
  for (const project of options.projects ?? []) {
    if (project.id) projectsById.set(project.id, project);
    if (project.conversationId) projectsByConv.set(project.conversationId, project);
  }
  const threadsById = new Map<string, Pick<ThreadSummary, 'id' | 'title'>>();
  for (const thread of options.threads ?? []) {
    if (thread.id) threadsById.set(thread.id, thread);
  }

  const out: OutboundDispatch[] = [];
  const seen = new Set<string>();

  for (const item of activity) {
    if (item.status === 'failed' || item.status === 'stopped') continue;
    const detected = detectMethod(item);
    if (!detected) continue;

    const {method, index} = detected;
    const spec = parseCallSpec(item.text, index);
    const parsedAnswer = parseCallAnswer(item.text, index);
    if (!parsedAnswer || parsedAnswer.failed) continue;
    const answer = parsedAnswer.data;

    // Exclude remote-only Mac sessions (not jumpable inside the phone conversation list).
    const scope = cleanText(answer.scope ?? spec.scope, 16).toLowerCase();
    if (scope === 'remote') continue;

    // Require positive confirmation that a message was actually sent/queued.
    if (answer.sent === false || answer.queued === false || answer.sendError !== undefined) continue;
    const confirmed = answer.sent === true || answer.queued === true
      || Boolean(cleanId(answer.taskId)) || Boolean(cleanId(answer.messageId));
    if (!confirmed) continue;

    // Extract sent message text.
    const messageText = method === 'sessions/create'
      ? cleanText(spec.prompt ?? answer.prompt ?? spec.text ?? answer.text)
      : cleanText(spec.text ?? spec.message ?? spec.prompt ?? answer.text ?? answer.message);
    if (!messageText) continue;

    // Resolve target project & conversation IDs.
    let targetProjectId = cleanId(answer.projectId ?? spec.projectId) || undefined;
    let targetConversationId = cleanId(
      answer.conversationId ?? answer.sessionId ?? spec.conversationId ?? spec.sessionId,
    );

    const project = (targetConversationId ? projectsByConv.get(targetConversationId) : undefined)
      ?? (targetProjectId ? projectsById.get(targetProjectId) : undefined);

    if (project) {
      targetProjectId = project.id;
      if (!targetConversationId && project.conversationId) {
        targetConversationId = project.conversationId;
      }
    }

    if (!targetConversationId) continue;

    // Exclude sends targeting the current conversation or current project.
    if (options.currentConversationId && targetConversationId === options.currentConversationId) continue;
    if (options.currentProjectId && targetProjectId && targetProjectId === options.currentProjectId) continue;

    const thread = threadsById.get(targetConversationId);
    const targetName = project?.name
      || cleanText(answer.projectName ?? answer.title ?? spec.title, 80)
      || thread?.title?.trim()
      || targetConversationId.slice(0, 12);

    const taskId = cleanId(answer.taskId) || undefined;
    const targetMessageId = cleanId(answer.messageId ?? answer.targetMessageId ?? answer.itemId) || undefined;
    const dedupeKey = targetMessageId || taskId || `${item.id}:${targetConversationId}:${messageText.slice(0, 48)}`;
    if (seen.has(dedupeKey)) continue;
    seen.add(dedupeKey);

    out.push({
      id: taskId || targetMessageId || item.id,
      activityId: item.id,
      method,
      ...(targetProjectId ? {targetProjectId} : {}),
      targetConversationId,
      targetName,
      ...(project?.icon ? {targetIcon: project.icon} : {}),
      messageText,
      previewText: makePreview(messageText),
      ...(targetMessageId ? {targetMessageId} : {}),
      ...(taskId ? {taskId} : {}),
      ...(options.sentAtMs && options.sentAtMs > 0 ? {sentAtMs: options.sentAtMs} : {}),
    });
  }

  return out;
}

const normalizeForMatch = (value: string): string => value.replace(/\s+/g, ' ').trim();

export interface MatchedTargetMessage {
  index: number;
  blockId: string;
  strategy: 'messageId' | 'taskId' | 'exactText' | 'prefixText';
}

/**
 * Find the dispatched message inside the target conversation's message blocks.
 * Priority:
 *  1. Exact `targetMessageId` match (block id, turnId, or part id)
 *  2. Exact `taskId` match (block id or turnId)
 *  3. User message exact normalized text match (tie-broken by proximity to `sentAtMs`, else most recent)
 *  4. User message prefix/containment match (for long or wrapped prompts)
 */
export function findTargetMessage(
  blocks: readonly Pick<MessageBlock, 'id' | 'turnId' | 'role' | 'text' | 'parts' | 'startedAtMs'>[],
  dispatch: Pick<OutboundDispatch, 'targetMessageId' | 'taskId' | 'messageText' | 'sentAtMs'>,
): MatchedTargetMessage | null {
  if (!blocks.length) return null;

  if (dispatch.targetMessageId) {
    const id = dispatch.targetMessageId;
    const index = blocks.findIndex(
      b => b.id === id || b.turnId === id || b.parts.some(p => p.id === id),
    );
    if (index >= 0) return {index, blockId: blocks[index].id, strategy: 'messageId'};
  }

  if (dispatch.taskId) {
    const taskId = dispatch.taskId;
    const index = blocks.findIndex(b => b.id === taskId || b.turnId === taskId);
    if (index >= 0) return {index, blockId: blocks[index].id, strategy: 'taskId'};
  }

  const needle = normalizeForMatch(dispatch.messageText);
  if (!needle) return null;

  const pickBest = (candidates: number[]): number => {
    if (candidates.length === 1) return candidates[0];
    const sentAt = dispatch.sentAtMs;
    if (sentAt && sentAt > 0) {
      let best = -1;
      let bestScore = Infinity;
      for (const idx of candidates) {
        const at = blocks[idx].startedAtMs;
        if (!at || at <= 0) continue;
        const delta = at - sentAt;
        // Prefer messages created right around or shortly after sentAtMs (within 10 min window).
        if (delta >= -30_000 && delta <= 10 * 60_000) {
          const score = Math.abs(delta);
          if (score < bestScore) {
            bestScore = score;
            best = idx;
          }
        }
      }
      if (best >= 0) return best;
    }
    return candidates[candidates.length - 1];
  };

  const exactCandidates: number[] = [];
  for (let i = 0; i < blocks.length; i++) {
    const b = blocks[i];
    if (b.role !== 'user') continue;
    if (normalizeForMatch(b.text) === needle) exactCandidates.push(i);
  }
  if (exactCandidates.length > 0) {
    const index = pickBest(exactCandidates);
    return {index, blockId: blocks[index].id, strategy: 'exactText'};
  }

  const prefix = needle.slice(0, 64);
  if (prefix.length >= 6) {
    const prefixCandidates: number[] = [];
    for (let i = 0; i < blocks.length; i++) {
      const b = blocks[i];
      if (b.role !== 'user') continue;
      const hay = normalizeForMatch(b.text);
      if (!hay) continue;
      if (hay.startsWith(prefix) || needle.startsWith(hay.slice(0, 64)) && hay.length >= 6 || hay.includes(needle)) {
        prefixCandidates.push(i);
      }
    }
    if (prefixCandidates.length > 0) {
      const index = pickBest(prefixCandidates);
      return {index, blockId: blocks[index].id, strategy: 'prefixText'};
    }
  }

  return null;
}
