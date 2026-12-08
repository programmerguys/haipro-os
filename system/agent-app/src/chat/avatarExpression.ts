/**
 * What Taku Bot's face shows and what it says in first person while TAKU works (the title-row face,
 * TakuBotAvatar + AvatarBubble). Pure, for tests: the screen hands in the newest reply and whether
 * the turn runs; this module answers with one of twelve expressions and one short line.
 *
 * The line is always Taku speaking for itself ("I'm reading app.ts", 「我在看 app.ts」), never a
 * machine status ("Reading file", "Agent is executing"). The chat's own work-status line under the
 * reply keeps the exact tool name; the bubble only says what kind of work it is.
 */
import type {Activity, ItemStatus, MessageBlock} from '../model/session.ts';
import type {Language} from '../i18n/index.ts';
import {workStep, type WorkStep} from './workStatus.ts';

export const AVATAR_EXPRESSIONS = [
  'idle', 'thinking', 'reading', 'writing', 'running', 'phone', 'computer',
  'searching', 'recalling', 'noticing', 'happy', 'confused',
] as const;
export type AvatarExpression = typeof AVATAR_EXPRESSIONS[number];

/** The bubble's line: a phrase key, plus the file it is about when one can be named safely. */
export type AvatarLine =
  | 'read' | 'write' | 'note' | 'run' | 'phone' | 'computer' | 'delegate' | 'delegateCheck' | 'search'
  | 'recall' | 'notice' | 'think' | 'tidy' | 'check' | 'helper' | 'tool' | 'done' | 'stuck';
export interface AvatarMood {
  expression: AvatarExpression;
  /** No line: the bubble folds away (idle). */
  line?: AvatarLine;
  /** A short file name for read / write, already safe to show. */
  subject?: string;
}

const LINES: Record<Language, Record<AvatarLine, string>> = {
  zh: {
    read: '我在看这个文件', write: '我在改这个文件', note: '我在记下来', run: '我在跑命令', phone: '我在操作手机',
    computer: '我在操作电脑', delegate: '我在让 Mac 干活', delegateCheck: '我在问问 Mac 那边', search: '我在上网查资料',
    recall: '我在翻之前的记录', notice: '我刚注意到条新动静', think: '我想一下…', tidy: '我在理一理思路',
    check: '我在检查一遍', helper: '我在找个帮手', tool: '我在用个小工具', done: '搞定啦', stuck: '这儿卡了下，我再看看',
  },
  en: {
    read: 'I’m reading this file', write: 'I’m editing this file', note: 'I’m noting this down', run: 'I’m running a command',
    phone: 'I’m using the phone', computer: 'I’m working on the computer', delegate: 'I’m getting the Mac on it',
    delegateCheck: 'I’m checking in with the Mac', search: 'I’m looking it up online', recall: 'I’m looking through past chats',
    notice: 'I just noticed something new', think: 'Let me think…', tidy: 'I’m sorting my thoughts', check: 'I’m looking it over',
    helper: 'I’m bringing in a helper', tool: 'I’m using a tool', done: 'All done', stuck: 'Hit a snag, taking another look',
  },
};
/** With a file name: 「我在看 app.ts」 / "I'm reading app.ts". */
const SUBJECT_LINES: Record<Language, Partial<Record<AvatarLine, string>>> = {
  zh: {read: '我在看 {file}', write: '我在改 {file}'},
  en: {read: 'I’m reading {file}', write: 'I’m editing {file}'},
};

/** File names longer than this keep their start and extension around an ellipsis. */
export const SUBJECT_MAX = 18;

const CHINESE = /[\u3400-\u9fff]/;
const blockText = (block: MessageBlock) => block.text || block.parts.map(part => part.text).join('');

/**
 * The language the bubble speaks: the conversation's, before the phone's. People often keep the phone
 * in English and chat in Chinese, so Chinese in the newest message or the newest reply (each the latest
 * one with any text) makes the bubble Chinese; with none, it follows [fallback], the app's language.
 */
export function avatarLanguage(blocks: readonly Pick<MessageBlock, 'role' | 'text' | 'parts'>[], fallback: Language): Language {
  let user = false, assistant = false;
  for (let i = blocks.length - 1; i >= 0 && !(user && assistant); i--) {
    const block = blocks[i];
    if (block.role === 'user' ? user : assistant) continue;
    const text = blockText(block as MessageBlock);
    if (!text.trim()) continue;
    if (CHINESE.test(text)) return 'zh';
    if (block.role === 'user') user = true; else assistant = true;
  }
  return fallback;
}

/** The bubble's text, or '' when the bubble should fold away. */
export function avatarLineText(mood: AvatarMood, language: Language): string {
  if (!mood.line) return '';
  const template = mood.subject ? SUBJECT_LINES[language][mood.line] : undefined;
  return template ? template.replace('{file}', () => mood.subject as string) : LINES[language][mood.line];
}

/**
 * A path's last segment, cut to [max] characters (`AgentChatScreen.tsx` → `AgentChatS….tsx`), or
 * undefined when nothing safe is left: no name, a hidden or key-like file, or anything that is not a
 * plain file name (shell syntax, URLs, control characters).
 */
export function shortFileName(path: string, max = SUBJECT_MAX): string | undefined {
  const trimmed = path.trim().replace(/^['"]|['"]$/g, '').replace(/\/+$/, '');
  if (!trimmed || /[\s<>|;&$`*?{}[\]\\\u0000-\u001f]|:\/\//.test(trimmed)) return undefined;
  const base = trimmed.slice(trimmed.lastIndexOf('/') + 1);
  if (!base || base === '.' || base === '..' || base.startsWith('.') || base.startsWith('-')) return undefined;
  if (/(^|[._-])(env|secret|secrets|token|credentials?|password|passwd|keystore|jks|pem|key|p12)([._-]|$)/i.test(base)) return undefined;
  const chars = [...base];
  if (chars.length <= max) return base;
  const dot = base.lastIndexOf('.');
  const ext = dot > 0 && base.length - dot <= 6 ? base.slice(dot) : '';
  const head = [...base.slice(0, ext ? dot : base.length)].slice(0, Math.max(1, max - 1 - [...ext].length)).join('');
  return `${head}…${ext}`;
}

// ---- Tools → expressions --------------------------------------------------------------------------

const PHONE_KEYS = new Set(['deviceInfo', 'observeScreen', 'openApp', 'tap', 'typeText', 'apps', 'requestApps', 'releaseApps',
  'screenStatus', 'screenshot', 'handOverScreen', 'swipe', 'touch', 'phoneTool']);
const READ_COMMANDS = new Set(['cat', 'head', 'tail', 'less', 'more', 'nl', 'bat', 'sed', 'awk', 'rg', 'grep', 'ls', 'find', 'fd', 'wc', 'jq', 'file', 'stat', 'tree', 'diff']);
const SUBJECT_COMMANDS = new Set(['cat', 'head', 'tail', 'less', 'more', 'nl', 'bat', 'sed', 'jq', 'wc']);
const WRITE_COMMANDS = new Set(['apply_patch', 'applypatch', 'tee', 'touch', 'mkdir', 'mv', 'cp', 'rm', 'chmod', 'truncate', 'patch']);
const WEB_COMMANDS = new Set(['curl', 'wget', 'http', 'https']);
const ASSET_WRITE = /\/(set|add|save|put|update|upsert|create|delete|remove|capture|propose|record|forget)\b/;

/** The command line itself, out of a `bash -lc '…'` wrapper and the activity's later output lines. */
export function commandLine(text: string): string {
  let line = text.split('\n', 1)[0].trim();
  for (let i = 0; i < 2; i++) {
    const wrapped = /^(?:\S*\/)?(?:ba|z)?sh\s+-l?c\s+(['"])([\s\S]*)\1$/.exec(line) ?? /^(?:\S*\/)?(?:ba|z)?sh\s+-l?c\s+(\S[\s\S]*)$/.exec(line);
    if (!wrapped) break;
    line = (wrapped[2] ?? wrapped[1] ?? '').trim();
  }
  return line;
}

/** Plain words of the first command, `cd … &&` steps and leading `VAR=x` settings dropped. */
function words(line: string): string[] {
  const steps = line.split(/\s*(?:&&|\|\||;)\s*/).filter(step => step && !/^cd\s/.test(step));
  const first = (steps[0] ?? '').split('|')[0];
  const parts = first.match(/'[^']*'|"[^"]*"|\S+/g) ?? [];
  while (/^[A-Za-z_][A-Za-z0-9_]*=/.test(parts[0] ?? '')) parts.shift();
  if (parts[0] === 'sudo' || parts[0] === 'env' || parts[0] === 'time') parts.shift();
  return parts;
}

/** A shell command's expression: `content call` methods first, then reads, writes and the web. */
export function commandMood(text: string): AvatarMood {
  const line = commandLine(text);
  const method = /--method\s+['"]?([a-z][a-z0-9_-]*(?:\/[a-z0-9_.-]+)*)/i.exec(line)?.[1].toLowerCase();
  if (/\bcontent\s+(?:call|query|read)\b/.test(line)) {
    if (method?.startsWith('delegate/')) return {expression: 'computer', line: method === 'delegate/start' ? 'delegate' : 'delegateCheck'};
    if (method?.startsWith('projects/')) return {expression: 'reading', line: 'check'};
    if (method?.startsWith('remote/')) return {expression: 'computer', line: 'computer'};
    if (method?.startsWith('sessions/')) return {expression: 'recalling', line: 'recall'};
    if (method?.startsWith('ambient/')) return {expression: 'noticing', line: 'notice'};
    if (method?.startsWith('assets/') || /org\.agentos\.memory/.test(line) || ['recall', 'lists', 'get'].includes(method ?? '')) {
      return method && ASSET_WRITE.test(`/${method}`) ? {expression: 'writing', line: 'note'} : {expression: 'recalling', line: 'recall'};
    }
    return {expression: 'running', line: 'run'};
  }
  const parts = words(line);
  const name = (parts[0] ?? '').replace(/^.*\//, '');
  if (WEB_COMMANDS.has(name)) return {expression: 'searching', line: 'search'};
  if (name === 'sed' && parts.some(p => /^-[a-zA-Z]*i/.test(p))) return {expression: 'writing', line: 'write', ...subject(parts)};
  if (WRITE_COMMANDS.has(name) || /(^|[^>&0-9])>>?\s*[^&\s]/.test(line.replace(/2>&1|\d?>\s*\/dev\/null/g, ''))) {
    const target = /(?:^|[^>&0-9])>>?\s*([^\s&|;]+)/.exec(line)?.[1];
    const file = name === 'tee' || name === 'touch' ? subject(parts) : target ? optional(shortFileName(target)) : {};
    return {expression: 'writing', line: 'write', ...file};
  }
  if (READ_COMMANDS.has(name)) return {expression: 'reading', line: 'read', ...(SUBJECT_COMMANDS.has(name) ? subject(parts) : {})};
  return {expression: 'running', line: 'run'};
}

const optional = (file: string | undefined): {subject?: string} => file ? {subject: file} : {};
/** The command's last argument that looks like a file (`sed -n 1,80p src/app.ts` → app.ts). */
function subject(parts: string[]): {subject?: string} {
  for (let i = parts.length - 1; i > 0; i--) {
    const arg = parts[i].replace(/^['"]|['"]$/g, '');
    if (arg.startsWith('-') || /^\d+(,\d+)?p?$/.test(arg) || !/[./]/.test(arg) || /^[0-9,$]+[pd]$/.test(arg)) continue;
    return optional(shortFileName(arg));
  }
  return {};
}

/** A non-shell tool known only by its name (agy's `view_file`, an MCP `server · tool`). */
export function namedToolMood(name: string): AvatarMood {
  const n = name.toLowerCase().replace(/[\s·.-]+/g, '_');
  if (/memory|recall|remember|history|session|conversation|asset|fact|profile|soul/.test(n)) return {expression: 'recalling', line: 'recall'};
  if (/phone|screen|tap|swipe|open_app|android/.test(n)) return {expression: 'phone', line: 'phone'};
  if (/delegate|remote|mac|runtime|node/.test(n)) return {expression: 'computer', line: 'computer'};
  if (/ambient|event|notif|perceiv|sense/.test(n)) return {expression: 'noticing', line: 'notice'};
  if (/web|search|browse|url|fetch|surf|internet/.test(n)) return {expression: 'searching', line: 'search'};
  if (/write|edit|replace|patch|create_file|save|apply|insert|delete_file|move_file/.test(n)) return {expression: 'writing', line: 'write'};
  if (/read|view|open_file|cat|list_dir|ls|grep|find|glob/.test(n)) return {expression: 'reading', line: 'read'};
  if (/command|exec|shell|terminal|bash|run/.test(n)) return {expression: 'running', line: 'run'};
  return {expression: 'running', line: 'tool'};
}

/** One running tool call's expression and line. */
export function toolMood(activity: Pick<Activity, 'type' | 'titleKey' | 'name' | 'text'>): AvatarMood {
  const {type, titleKey} = activity;
  if (PHONE_KEYS.has(titleKey)) return {expression: 'phone', line: 'phone'};
  if (titleKey === 'runtimeRunPrompt') return {expression: 'computer', line: 'delegate'};
  if (titleKey.startsWith('runtime')) return {expression: 'computer', line: 'computer'};
  if (titleKey === 'memoryCapture' || titleKey === 'memoryProposeProfile') return {expression: 'writing', line: 'note'};
  if (titleKey.startsWith('memory')) return {expression: 'recalling', line: 'recall'};
  if (type === 'webSearch' || titleKey === 'webSearch') return {expression: 'searching', line: 'search'};
  if (type === 'fileChange' || titleKey === 'fileChange') {
    const path = activity.text.split('\n').map(l => l.trim()).find(l => l.includes('/') || /\.[a-z0-9]{1,6}$/i.test(l));
    return {expression: 'writing', line: 'write', ...optional(path ? shortFileName(path) : undefined)};
  }
  if (type === 'commandExecution' || titleKey === 'command') return commandMood(activity.text);
  if (titleKey === 'compaction') return {expression: 'thinking', line: 'tidy'};
  if (titleKey === 'review') return {expression: 'reading', line: 'check'};
  if (titleKey === 'collaboration') return {expression: 'computer', line: 'helper'};
  return namedToolMood(activity.name || type);
}

// ---- The turn → a mood ----------------------------------------------------------------------------

export const IDLE: AvatarMood = {expression: 'idle'};
export const HAPPY: AvatarMood = {expression: 'happy', line: 'done'};
export const CONFUSED: AvatarMood = {expression: 'confused', line: 'stuck'};
const THINKING: AvatarMood = {expression: 'thinking', line: 'think'};
const NOTICING: AvatarMood = {expression: 'noticing', line: 'notice'};

type Reply = Pick<MessageBlock, 'role' | 'active' | 'status' | 'activity' | 'parts' | 'thinking'>;

/**
 * The live mood of a running turn: the tool at work, else a fresh stumble (the newest finished call
 * failed and nothing has followed it), else thinking; a turn an event woke opens noticing.
 * `null` when the turn is not running (the settled outcome comes from [settleMood]).
 */
export function liveMood({running, reply, wokenByEvent = false}: {running: boolean; reply?: Reply | null; wokenByEvent?: boolean}): AvatarMood | null {
  if (!running) return null;
  const step: WorkStep | null = reply ? workStep(reply) : null;
  if (step?.kind === 'tool') return toolMood(step.activity);
  const last = reply?.activity.at(-1);
  if (last && (last.status as ItemStatus) === 'failed') return CONFUSED;
  // Its words are streaming into the chat: the face listens to itself, the bubble stays out of the way.
  if (reply?.parts.some(part => part.active && part.text)) return {expression: 'thinking'};
  if (wokenByEvent && !reply?.activity.length) return NOTICING;
  return THINKING;
}

/** How long the end-of-turn faces stay before the face settles back to idle (ms). */
export const HAPPY_MS = 1800;
export const CONFUSED_MS = 2600;
/** A working expression stays at least this long, so a burst of quick tools doesn't flicker (ms). */
export const MIN_DWELL_MS = 650;

/**
 * Where the face goes when the turn's live mood changes from [previous] to [next] (null = not
 * running): a finished turn smiles for HAPPY_MS, a failed one looks puzzled for CONFUSED_MS, a
 * stopped one goes quiet at once. `holdMs` is how long the result stays before falling back to idle.
 */
export function settleMood(previous: AvatarMood | null, next: AvatarMood | null, outcome?: ItemStatus): {mood: AvatarMood; holdMs?: number} {
  if (next) return {mood: next};
  const wasWorking = !!previous && previous.expression !== 'idle' && previous.expression !== 'happy' && previous.expression !== 'confused';
  if (!wasWorking) return {mood: previous?.expression === 'happy' || previous?.expression === 'confused' ? previous : IDLE};
  if (outcome === 'failed') return {mood: CONFUSED, holdMs: CONFUSED_MS};
  if (outcome === 'stopped') return {mood: IDLE};
  return {mood: HAPPY, holdMs: HAPPY_MS};
}

/** Milliseconds to wait before showing [next], given when the current expression appeared. */
export function dwellDelay(current: AvatarMood, next: AvatarMood, shownAtMs: number, nowMs: number): number {
  // Only one working face replacing another waits; starting, ending and the end-of-turn faces never do.
  const resting = (mood: AvatarMood) => mood.expression === 'idle' || mood.expression === 'happy' || mood.expression === 'confused';
  if (current.expression === next.expression || resting(current) || resting(next)) return 0;
  return Math.max(0, shownAtMs + MIN_DWELL_MS - nowMs);
}

/** Two moods say the same thing (same face and words). */
export function sameMood(a: AvatarMood, b: AvatarMood): boolean {
  return a.expression === b.expression && a.line === b.line && a.subject === b.subject;
}

/**
 * The face for Taku Bot's coarse state (TakuBotState) when TAKU's own conversation is not open, so
 * its live mood is unknown: a turn seen working looks down at the work, an unread reply is noticed
 * (wide eyes up toward the orange chat badge, one quick glance), nothing else waits.
 */
export function expressionForBotState(state: 'idle' | 'working' | 'message'): AvatarExpression {
  return state === 'working' ? 'writing' : state === 'message' ? 'noticing' : 'idle';
}

/**
 * The one face and line Taku Bot shows wherever it appears: the chat's title row on TAKU and the
 * Taku Bot row at the top of the sidebar's Task list. Both read this, so the two can never show
 * different faces at the same moment (before, the sidebar knew only its coarse state and looked
 * down at "writing" while the title row read, searched or smiled).
 *
 * [mood] is TAKU's live mood (useAvatarMood) while its own conversation is open, null elsewhere.
 * It wins whenever it says more than idle (any of the twelve, the end-of-turn smile or stumble), or
 * when the coarse [state] has nothing to add. Otherwise the coarse state chooses
 * (expressionForBotState): a turn the list sees working that this screen's session doesn't run, or a
 * reply waiting on a Task's page. Applying it twice changes nothing.
 */
export function takuFace(state: 'idle' | 'working' | 'message', mood?: AvatarMood | null): AvatarMood {
  if (mood && (mood.expression !== 'idle' || state === 'idle')) return mood;
  return {expression: expressionForBotState(state)};
}

// ---- Over time ------------------------------------------------------------------------------------

export interface MoodClock {
  now: () => number;
  setTimer: (run: () => void, ms: number) => unknown;
  clearTimer: (timer: unknown) => void;
}

/**
 * The face over time: feed it every live mood (null once the turn stops) with the reply's status,
 * and it calls [onMood] with what to show: quick tools held MIN_DWELL_MS each, the end-of-turn face
 * held HAPPY_MS / CONFUSED_MS and then idle. A late status update after the turn ended changes
 * nothing. Timers come from [clock], so tests can run it without React or real time.
 */
export function createMoodDriver(initial: AvatarMood | null, onMood: (mood: AvatarMood) => void, clock: MoodClock) {
  let shown: AvatarMood = initial ?? IDLE, shownAt = clock.now(), previous = initial;
  let dwell: unknown, hold: unknown;
  const clear = (timer: unknown) => { if (timer !== undefined) clock.clearTimer(timer); };
  const show = (mood: AvatarMood, holdMs?: number) => {
    clear(hold); hold = undefined;
    if (!sameMood(shown, mood)) { shown = mood; onMood(mood); }
    shownAt = clock.now();
    if (holdMs) hold = clock.setTimer(() => { hold = undefined; show(IDLE); }, holdMs);
  };
  return {
    get mood() { return shown; },
    update(live: AvatarMood | null, outcome?: ItemStatus) {
      if (!live && !previous) return;
      const settled = settleMood(previous, live, outcome);
      previous = live;
      clear(dwell); dwell = undefined;
      const wait = dwellDelay(shown, settled.mood, shownAt, clock.now());
      if (wait <= 0) show(settled.mood, settled.holdMs);
      else dwell = clock.setTimer(() => { dwell = undefined; show(settled.mood, settled.holdMs); }, wait);
    },
    dispose() { clear(dwell); clear(hold); dwell = hold = undefined; },
  };
}
