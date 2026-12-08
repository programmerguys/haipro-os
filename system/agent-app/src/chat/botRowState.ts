/**
 * Pure presentation logic for one Bot row in the sidebar (chat/BotRows + chat/BotAvatar).
 *
 * Rules:
 * - Never render file paths (`defaultCwd`) in the Bot row subtitle.
 * - While the Bot is actively working (thinking / streaming / running tools / delegated work),
 *   the subtitle shows concise human-readable live status and the avatar takes the matching animated expression.
 * - When the Bot is idle / done, the subtitle shows the latest message preview from its conversation
 *   (or a quiet empty-state line when there are no messages yet), and the avatar stays quietly idle.
 * - The row's time is the Bot's real last activity ([botActivityAt]), the same moment the list is ordered by.
 */
import type {Language} from '../i18n/index.ts';
import {projectsTextFor, type ProjectsText} from '../i18n/projects.ts';
import type {ProjectSummary} from '../model/projects.ts';
import type {TaskState, TaskStep} from '../model/taskStatus.ts';
import {AVATAR_EXPRESSIONS, namedToolMood, type AvatarExpression, type AvatarMood} from './avatarExpression.ts';
import type {TakuHomeThread} from './homeModel.ts';

/** Unified Bot avatar moods: all 12 Taku expressions plus friendly activity aliases. */
export type BotAvatarMood = AvatarExpression | 'working' | 'browsing' | 'error';

export type BotSubtitleTone = 'active' | 'message' | 'empty';

export interface BotRowPresentation {
  working: boolean;
  mood: AvatarExpression;
  subtitle: string;
  subtitleTone: BotSubtitleTone;
  timestampMs: number;
}

const KNOWN_EXPRESSIONS: ReadonlySet<string> = new Set(AVATAR_EXPRESSIONS);
const RESTING_EXPRESSIONS: ReadonlySet<AvatarExpression> = new Set(['idle', 'happy', 'confused']);
const BROWSER_HINT = /browser|browse|surf|playwright|puppeteer|chrome|safari|webview/i;

/** Maps any BotAvatarMood or broker `activeActivity` token into one of the 12 unified AvatarExpressions. */
export function botAvatarExpression(mood?: BotAvatarMood | string | null): AvatarExpression {
  if (!mood) return 'idle';
  const normalized = mood.trim().toLowerCase();
  if (normalized === 'working') return 'running';
  if (normalized === 'browsing') return 'searching';
  if (normalized === 'error' || normalized === 'failed') return 'confused';
  if (KNOWN_EXPRESSIONS.has(normalized)) return normalized as AvatarExpression;
  return 'idle';
}

function activityLabel(activity: string, t: ProjectsText): string {
  switch (activity.trim().toLowerCase()) {
    case 'thinking': return t.activityThinking;
    case 'reading': return t.activityReading;
    case 'writing': return t.activityWriting;
    case 'browsing': return t.activityBrowsing;
    case 'searching': return t.activitySearching;
    case 'computer': return t.activityComputer;
    case 'phone': return t.activityPhone;
    case 'recalling': return t.activityRecalling;
    case 'running': return t.activityRunning;
    case 'noticing': return t.activityNoticing;
    case 'needsyou': return t.activityNeedsYou;
    case 'working': return t.activityWorking;
    default: return t.activityThinking;
  }
}

function stepMoodAndLabel(step: TaskStep, t: ProjectsText): {mood: AvatarExpression; subtitle: string} {
  const joined = `${step.tool} ${step.server} ${step.namespace}`.trim();
  const title = step.title.trim();
  if (step.type === 'reasoning') return {mood: 'thinking', subtitle: title || t.activityThinking};
  if (step.type === 'agentMessage') return {mood: 'thinking', subtitle: title || t.activityThinking};
  if (step.type === 'webSearch') return {mood: 'searching', subtitle: title || t.activitySearching};
  if (step.type === 'fileChange') return {mood: 'writing', subtitle: title || t.activityWriting};
  if (step.type === 'collabAgentToolCall' || step.type === 'collabToolCall') return {mood: 'computer', subtitle: title || t.activityComputer};
  if (step.type === 'commandExecution') return {mood: 'running', subtitle: title || t.activityRunning};
  if (BROWSER_HINT.test(joined)) return {mood: 'searching', subtitle: title || t.activityBrowsing};
  const inferred = namedToolMood(joined || step.type);
  const key = inferred.expression === 'searching' && BROWSER_HINT.test(joined) ? 'browsing' : inferred.expression;
  return {mood: inferred.expression, subtitle: title || activityLabel(key, t)};
}

function liveMoodLabel(mood: AvatarMood, language: Language, t: ProjectsText): string {
  if (mood.subject) {
    if (mood.line === 'read') return language === 'zh' ? `正在查看 ${mood.subject}…` : `Reading ${mood.subject}…`;
    if (mood.line === 'write') return language === 'zh' ? `正在编辑 ${mood.subject}…` : `Editing ${mood.subject}…`;
  }
  return activityLabel(mood.expression, t);
}

function isSystemPromptLeak(candidate: string, systemPrompt?: string): boolean {
  const text = candidate.trim();
  if (!text) return true;
  if (/^<haipro_(?:project|personal)_context>/i.test(text)) return true;
  const prompt = (systemPrompt ?? '').trim();
  if (!prompt) return false;
  const firstLine = prompt.split('\n').map(line => line.trim()).find(Boolean) ?? '';
  const flatPrompt = prompt.replace(/\s+/g, ' ');
  const flatText = text.replace(/\s+/g, ' ');
  return flatText === flatPrompt || (firstLine.length >= 8 && (flatText === firstLine || flatPrompt.startsWith(flatText)));
}

function cleanMessage(candidate: string | undefined, systemPrompt?: string): string {
  const trimmed = (candidate ?? '').trim();
  return trimmed && !isSystemPromptLeak(trimmed, systemPrompt) ? trimmed : '';
}

function threadLatestMessage(thread?: TakuHomeThread, systemPrompt?: string): string {
  if (!thread) return '';
  return cleanMessage(thread.lastReplyText, systemPrompt)
    || cleanMessage(thread.lastUserText, systemPrompt)
    || cleanMessage(thread.preview, systemPrompt);
}

/** A conversation's own clock, which may be in seconds, in Unix ms (0 when unknown). */
const threadMs = (thread?: TakuHomeThread): number => {
  const raw = thread?.activityAt || thread?.updatedAt || 0;
  return raw > 0 && raw < 100_000_000_000 ? raw * 1000 : Math.max(0, raw);
};

/**
 * When a Bot was last active (Unix ms): the system's lastActivityAtMs (its conversation, delegated runs, edits) or the
 * phone's live view of its conversation, whichever is newer. The list's order and the row's time both read this, so
 * the newest-looking row is always the one on top of its group.
 */
export const botActivityAt = (project: Pick<ProjectSummary, 'lastActivityAtMs'>, thread?: TakuHomeThread): number =>
  Math.max(project.lastActivityAtMs || 0, threadMs(thread));

/**
 * Computes the Bot row's live vs. idle state, animated avatar expression, and subtitle text.
 * Guarantees that `project.defaultCwd` is never used as the subtitle.
 */
export function botRowPresentation({project, thread, taskState, liveMood, language}: {
  project: ProjectSummary;
  thread?: TakuHomeThread;
  taskState?: TaskState;
  liveMood?: AvatarMood | null;
  language: Language;
}): BotRowPresentation {
  const t = projectsTextFor(language);
  const liveWorking = !!liveMood && !RESTING_EXPRESSIONS.has(liveMood.expression);
  const stateWorking = taskState?.status === 'inProgress' || taskState?.status === 'needsYou';
  const brokerActivity = (project.activeActivity ?? '').trim().toLowerCase();
  const brokerWorking = project.runningTaskCount > 0 || (!!brokerActivity && brokerActivity !== 'idle' && brokerActivity !== 'error');
  const working = liveWorking || stateWorking || brokerWorking || !!thread?.working;

  if (working) {
    if (taskState?.status === 'needsYou') {
      return {working: true, mood: 'noticing', subtitle: t.activityNeedsYou, subtitleTone: 'active', timestampMs: 0};
    }
    if (liveWorking && liveMood) {
      return {working: true, mood: liveMood.expression, subtitle: liveMoodLabel(liveMood, language, t), subtitleTone: 'active', timestampMs: 0};
    }
    if (taskState?.step) {
      const resolved = stepMoodAndLabel(taskState.step, t);
      return {working: true, mood: resolved.mood, subtitle: resolved.subtitle, subtitleTone: 'active', timestampMs: 0};
    }
    if (brokerActivity && brokerActivity !== 'idle' && brokerActivity !== 'error') {
      return {
        working: true,
        mood: botAvatarExpression(brokerActivity),
        subtitle: (project.activeStatusText ?? '').trim() || activityLabel(brokerActivity, t),
        subtitleTone: 'active',
        timestampMs: 0,
      };
    }
    return {
      working: true,
      mood: 'thinking',
      subtitle: (project.activeStatusText ?? '').trim() || t.activityThinking,
      subtitleTone: 'active',
      timestampMs: 0,
    };
  }

  const mood: AvatarExpression = brokerActivity === 'error' || taskState?.status === 'failed'
    ? 'confused'
    : 'idle';

  const brokerMsg = cleanMessage(project.lastMessagePreview, project.systemPrompt);
  const threadMsg = threadLatestMessage(thread, project.systemPrompt);
  const summaryMsg = cleanMessage(project.latestSummary, project.systemPrompt);
  const brokerAt = project.lastMessageAt ?? 0;
  const threadAt = threadMs(thread);
  const latestMessage = (threadMsg && (!brokerMsg || (threadAt > brokerAt && brokerAt > 0)))
    ? threadMsg
    : (brokerMsg || threadMsg || summaryMsg);

  const timestampMs = Math.max(brokerAt, botActivityAt(project, thread));
  if (latestMessage) {
    return {working: false, mood, subtitle: latestMessage, subtitleTone: 'message', timestampMs};
  }
  return {working: false, mood, subtitle: t.noMessages, subtitleTone: 'empty', timestampMs};
}
