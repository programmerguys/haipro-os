/**
 * The lock canvas's safety contract with its host (`TakuLockCanvas` native module, when an APK ships
 * one; until then — and off-device, in tests, on web — the in-memory mock).
 *
 * SAFETY RED LINES (pinned by liveapps.test.mjs):
 *  1. The canvas is information only. Android's own Keyguard (PIN / pattern / password / fingerprint /
 *     face), incoming-call UI (Telecom) and emergency dialer always sit above or beside it and are never
 *     intercepted, replaced, delayed or imitated. This contract therefore has no unlock, credential,
 *     dismiss-keyguard, call or emergency method — the only way "out" is `handBackToUnlock`, which asks
 *     the host to show the system's own bouncer.
 *  2. Nothing private renders before the user authenticates: every status line passes `redactForLock`
 *     (codes, phone numbers, e-mails, amounts and links masked; lengths capped), and the host is
 *     expected to send summaries only.
 *  3. A failure of the canvas falls back to the native lock screen, never to a blank or stuck screen.
 *
 * Pure: no React Native import, so node tests run it as is.
 */

export const LOCK_THEMES = ['swiss', 'eink', 'noir'] as const;
export type LockTheme = typeof LOCK_THEMES[number];
export const DEFAULT_LOCK_THEME: LockTheme = 'swiss';

export type AgentState = 'idle' | 'working' | 'needs-you' | 'offline';
export interface LockTodo {title: string; due: string | null}
export interface LockStatus {agent: AgentState; headline: string; todos: LockTodo[]}

export type LockResult = {ok: true} | {ok: false; error: string};
export interface Subscription {remove(): void}

export interface LockCanvasBridge {
  readonly native: boolean;
  getTheme(): Promise<LockTheme>;
  setTheme(theme: LockTheme): Promise<LockResult>;
  onThemeChanged(listener: (theme: LockTheme) => void): Subscription;
  /** A summary safe to show before authentication (already redacted here). */
  getStatus(): Promise<LockStatus>;
  onStatusChanged(listener: (status: LockStatus) => void): Subscription;
  /** The user swiped up: host shows the system's own unlock (bouncer). The canvas never unlocks. */
  handBackToUnlock(reason: string): void;
  /** Host drops the canvas and shows the stock lock screen until re-armed. */
  requestNativeFallback(reason: string): void;
  /** First frame is on screen. */
  reportReady(): void;
}

/** What `requireOptionalNativeModule('TakuLockCanvas')` is expected to expose (JSON strings in, out). */
export interface LockCanvasNative {
  getTheme(): Promise<string | null>;
  setTheme(theme: string): Promise<string>;
  getStatus(): Promise<string | null>;
  handBackToUnlock(reason: string): void;
  requestNativeFallback(reason: string): void;
  reportReady(): void;
  addListener(event: 'onThemeChanged' | 'onStatusChanged', listener: (event: unknown) => void): Subscription;
}

export const LOCK_HEADLINE_MAX = 48;
export const LOCK_TODO_MAX = 3;
export const LOCK_TODO_TITLE_MAX = 28;

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);
const AGENT_STATES: readonly AgentState[] = ['idle', 'working', 'needs-you', 'offline'];

function parseJson(raw: unknown): unknown {
  if (typeof raw !== 'string') return raw;
  try { return JSON.parse(raw); } catch { return undefined; }
}

export function parseTheme(raw: unknown): LockTheme {
  const value = parseJson(raw);
  const name = isRecord(value) ? value.theme : value;
  return (LOCK_THEMES as readonly unknown[]).includes(name) ? name as LockTheme : DEFAULT_LOCK_THEME;
}

/**
 * Masks what must not be readable on a locked phone. Conservative by design: a false positive costs a
 * masked digit, a false negative leaks a code. Then caps the length.
 */
export function redactForLock(raw: unknown, max = LOCK_HEADLINE_MAX): string {
  if (typeof raw !== 'string') return '';
  let text = raw.replace(/\s+/g, ' ').trim();
  text = text
    .replace(/\b[a-z][a-z0-9+.-]*:\/\/\S+/gi, '•••')               // links (may carry tokens)
    .replace(/[\w.+-]+@[\w-]+(\.[\w-]+)+/g, '•••')                   // e-mail addresses
    .replace(/[¥$€£]\s?\d[\d,.]*/g, '•••')                           // amounts with a currency sign
    .replace(/\d[\d\s-]{2,}\d/g, '•••')                             // any run of 4+ digits: OTPs, phones, cards
    .replace(/\d{4,}/g, '•••');
  return text.length > max ? `${text.slice(0, max - 1)}…` : text;
}

export const EMPTY_STATUS: LockStatus = {agent: 'offline', headline: '', todos: []};

export function parseStatus(raw: unknown): LockStatus {
  const value = parseJson(raw);
  if (!isRecord(value)) return EMPTY_STATUS;
  const agent = AGENT_STATES.includes(value.agent as AgentState) ? value.agent as AgentState : 'offline';
  const todos = Array.isArray(value.todos) ? value.todos : [];
  return {
    agent,
    headline: redactForLock(value.headline),
    todos: todos.filter(isRecord).map(todo => ({
      title: redactForLock(todo.title, LOCK_TODO_TITLE_MAX),
      due: typeof todo.due === 'string' && /^\d{1,2}:\d{2}$/.test(todo.due) ? todo.due : null,
    })).filter(todo => todo.title).slice(0, LOCK_TODO_MAX),
  };
}

const safeReason = (reason: string) => (typeof reason === 'string' && reason ? reason.slice(0, 64) : 'unspecified');

export function createLockCanvasBridge(nativeModule: LockCanvasNative | null | undefined, fallback: LockCanvasBridge = createMockLockCanvasBridge()): LockCanvasBridge {
  if (!nativeModule) return fallback;
  const native = nativeModule;
  const listen = <T>(event: 'onThemeChanged' | 'onStatusChanged', parse: (raw: unknown) => T, listener: (value: T) => void): Subscription => {
    try { return native.addListener(event, raw => listener(parse(raw))); } catch { return {remove() {}}; }
  };
  return {
    native: true,
    async getTheme() { try { return parseTheme(await native.getTheme()); } catch { return DEFAULT_LOCK_THEME; } },
    async setTheme(theme) {
      if (!(LOCK_THEMES as readonly string[]).includes(theme)) return {ok: false, error: 'THEME_UNKNOWN'};
      try {
        const answer = parseJson(await native.setTheme(theme));
        return isRecord(answer) && answer.ok === true ? {ok: true} : {ok: false, error: isRecord(answer) && typeof answer.error === 'string' ? answer.error : 'BAD_RESPONSE'};
      } catch { return {ok: false, error: 'NATIVE_ERROR'}; }
    },
    onThemeChanged: listener => listen('onThemeChanged', parseTheme, listener),
    async getStatus() { try { return parseStatus(await native.getStatus()); } catch { return EMPTY_STATUS; } },
    onStatusChanged: listener => listen('onStatusChanged', parseStatus, listener),
    handBackToUnlock(reason) { try { native.handBackToUnlock(safeReason(reason)); } catch { /* the system keyguard is still there */ } },
    requestNativeFallback(reason) { try { native.requestNativeFallback(safeReason(reason)); } catch { /* host watchdog decides */ } },
    reportReady() { try { native.reportReady(); } catch { /* host watchdog decides */ } },
  };
}

export interface MockLockCanvasBridge extends LockCanvasBridge {
  readonly calls: string[];
  /** Push a status as the host would (goes through the same parsing/redaction). */
  emitStatus(raw: unknown): void;
}

export const SAMPLE_STATUS = {
  agent: 'working',
  headline: 'Tako is sorting today’s inbox',
  todos: [{title: 'Review weekly plan', due: '18:00'}, {title: 'Reply to design notes', due: null}],
};

/** In-memory host: off-device development, web, tests. Never touches the real lock screen. */
export function createMockLockCanvasBridge(initial: unknown = SAMPLE_STATUS): MockLockCanvasBridge {
  let theme: LockTheme = DEFAULT_LOCK_THEME;
  let status = parseStatus(initial);
  const themeListeners = new Set<(theme: LockTheme) => void>();
  const statusListeners = new Set<(status: LockStatus) => void>();
  const calls: string[] = [];
  const sub = <T>(set: Set<T>, listener: T): Subscription => { set.add(listener); return {remove() { set.delete(listener); }}; };
  return {
    native: false,
    calls,
    async getTheme() { return theme; },
    async setTheme(next) {
      calls.push(`setTheme:${next}`);
      if (!(LOCK_THEMES as readonly string[]).includes(next)) return {ok: false, error: 'THEME_UNKNOWN'};
      theme = next;
      for (const listener of [...themeListeners]) listener(theme);
      return {ok: true};
    },
    onThemeChanged: listener => sub(themeListeners, listener),
    async getStatus() { return status; },
    onStatusChanged: listener => sub(statusListeners, listener),
    handBackToUnlock(reason) { calls.push(`handBackToUnlock:${safeReason(reason)}`); },
    requestNativeFallback(reason) { calls.push(`requestNativeFallback:${safeReason(reason)}`); },
    reportReady() { calls.push('reportReady'); },
    emitStatus(raw) {
      status = parseStatus(raw);
      for (const listener of [...statusListeners]) listener(status);
    },
  };
}
