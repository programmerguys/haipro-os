/**
 * The live desktop's contract with Taku Home (`TakuHomeBridge`, modules/taku-home …/livehome/
 * LiveHomeBridgeModule.kt). Pure: no React Native import, so node tests run it as is, and a page can
 * be developed against the in-memory mock off-device.
 *
 * Native answers are JSON strings; everything is parsed defensively here, so a malformed answer
 * becomes an empty list or `{ok: false}`, never an exception in a render.
 */

export interface HomeApp {
  packageName: string;
  /** Fully qualified launcher activity class. */
  activityName: string;
  label: string;
  /** `file://` URI of a small cached PNG, or null (draw a letter tile). */
  iconUri: string | null;
  /** First install time, epoch ms (0 when unknown). */
  installTime: number;
}

export type HomeResult = {ok: true} | {ok: false; error: string};

export type PackageChange = 'added' | 'removed' | 'changed' | 'available' | 'unavailable';
export interface PackagesChangedEvent {packageName: string; change: PackageChange}

export interface Subscription {remove(): void}

/** The stable surface the live desktop codes against. */
export interface HomeBridge {
  /** True when the native module is present; false means the mock (older APK, web, tests). */
  readonly native: boolean;
  listApps(): Promise<HomeApp[]>;
  launchApp(packageName: string, activityName?: string): Promise<HomeResult>;
  openAppInfo(packageName: string): Promise<HomeResult>;
  requestUninstall(packageName: string): Promise<HomeResult>;
  /** The saved layout document, or null when none was saved. */
  getLayout<T extends object = Record<string, unknown>>(): Promise<T | null>;
  saveLayout(layout: object): Promise<HomeResult>;
  /** Switch Home to the native (golden) desktop now; it stays native until re-armed on the device. */
  requestNativeFallback(reason: string): void;
  /** The first frame is on screen (arms down the native breaker). */
  reportReady(): void;
  onPackagesChanged(listener: (event: PackagesChangedEvent) => void): Subscription;
  /**
   * Opens one of Taku's live system tools: `'clock' | 'calc' | 'files' | 'settings'` or the same as
   * `liveapp://<tool>`. Without the live switch the host opens the stock tool instead.
   */
  openLiveApp(tool: string): Promise<HomeResult>;
  /** Pulls down the live control center (the host ignores it unless the live switch allows it). */
  openControlCenter(): Promise<HomeResult>;
  /**
   * The status bar icons over the live desktop: `'light'` (light icons, for a dark desktop) or `'dark'` (dark icons,
   * the native default). src/liveshell/designTokens.ts `themeFor(bg).statusBar` picks the readable one.
   */
  setStatusBarStyle(style: StatusBarStyle): Promise<HomeResult>;
  /**
   * `true` hides Home's stock bottom edge over the live desktop page: the glass arc of the AI entry strip and the page
   * dots, for a full-screen (immersive) desktop such as a dark wallpaper feed. `false`, the default, keeps them. Home
   * shows them again on every way back to the native desktop, and after a hot cut unless the new code asks again by
   * its first frame: call it on mount, in the same `useEffect` as `setStatusBarStyle`.
   */
  setChromeHidden(hidden: boolean): Promise<HomeResult>;
  /**
   * Opens Taku, the standalone Agent (the conversation Activity, brought back as it was left). There is no -1 page:
   * this is how a live desktop reaches the Agent, and the way back for a full-screen desktop that hid Home's AI entry
   * with `setChromeHidden(true)`. `UNSUPPORTED` on APKs older than the standalone Agent entry.
   */
  openAgent(): Promise<HomeResult>;
}

export type StatusBarStyle = 'light' | 'dark';

/** What `requireOptionalNativeModule('TakuHomeBridge')` exposes (see LiveHomeBridgeModule.kt). */
export interface HomeBridgeNative {
  listApps(): Promise<string>;
  launchApp(packageName: string, activityName: string | null): Promise<string>;
  openAppInfo(packageName: string): Promise<string>;
  requestUninstall(packageName: string): Promise<string>;
  getLayout(): Promise<string | null>;
  saveLayout(layoutJson: string): Promise<string>;
  requestNativeFallback(reason: string): void;
  reportReady(): void;
  addListener(event: 'onPackagesChanged', listener: (event: unknown) => void): Subscription;
  /** Absent on APKs older than the live system tools host. */
  openLiveApp?(tool: string): string;
  openControlCenter?(): string;
  /** Absent on APKs older than the Living OS primitives. */
  setStatusBarStyle?(style: string): string;
  /** Absent on APKs older than the hot-cut cross-fade (LiveChrome.kt). */
  setChromeHidden?(hidden: boolean): string;
  /** Absent on APKs older than the standalone Agent entry (StandaloneAgent.kt). */
  openAgent?(): string;
}

export const LIVE_APP_TOOLS = ['clock', 'calc', 'files', 'settings'] as const;
export type LiveAppTool = typeof LIVE_APP_TOOLS[number];

/** `'calc'` or `'liveapp://calc'` → `'calc'`; anything else → null (never "the clock by default" here). */
export function parseLiveAppTool(raw: unknown): LiveAppTool | null {
  if (typeof raw !== 'string') return null;
  const match = /^(?:liveapp:(?:\/\/)?)?([a-z]+)\/?$/i.exec(raw.trim());
  const tool = match?.[1]?.toLowerCase();
  return (LIVE_APP_TOOLS as readonly string[]).includes(tool ?? '') ? tool as LiveAppTool : null;
}

export const LAYOUT_MAX_BYTES = 256 * 1024;

const CHANGES: readonly PackageChange[] = ['added', 'removed', 'changed', 'available', 'unavailable'];

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);
const text = (value: unknown): string => typeof value === 'string' ? value : '';

function parseJson(raw: unknown): unknown {
  if (typeof raw !== 'string') return raw;
  try { return JSON.parse(raw); } catch { return undefined; }
}

/** One app record, or null when it lacks a package or activity. */
export function parseApp(value: unknown): HomeApp | null {
  if (!isRecord(value)) return null;
  const packageName = text(value.packageName), activityName = text(value.activityName);
  if (!packageName || !activityName) return null;
  const iconUri = text(value.iconUri);
  const installTime = typeof value.installTime === 'number' && Number.isFinite(value.installTime) ? value.installTime : 0;
  return {packageName, activityName, label: text(value.label) || packageName, iconUri: iconUri || null, installTime};
}

export function parseApps(raw: unknown): HomeApp[] {
  const list = parseJson(raw);
  if (!Array.isArray(list)) return [];
  const seen = new Set<string>();
  const apps: HomeApp[] = [];
  for (const item of list) {
    const app = parseApp(item);
    if (!app || seen.has(appKey(app))) continue;
    seen.add(appKey(app));
    apps.push(app);
  }
  return apps;
}

export function parseResult(raw: unknown): HomeResult {
  const value = parseJson(raw);
  if (isRecord(value) && value.ok === true) return {ok: true};
  return {ok: false, error: isRecord(value) && text(value.error) ? text(value.error) : 'BAD_RESPONSE'};
}

export function parseLayout<T extends object>(raw: unknown): T | null {
  const value = parseJson(raw);
  return isRecord(value) ? value as T : null;
}

export function parsePackagesChanged(raw: unknown): PackagesChangedEvent | null {
  const value = parseJson(raw);
  if (!isRecord(value) || !text(value.packageName)) return null;
  const change = CHANGES.includes(value.change as PackageChange) ? value.change as PackageChange : 'changed';
  return {packageName: text(value.packageName), change};
}

/** A stable id for an app tile and for layout documents: `package/activity`. */
export const appKey = (app: Pick<HomeApp, 'packageName' | 'activityName'>): string => `${app.packageName}/${app.activityName}`;

/** Serialises a layout, refusing what native would refuse anyway (not an object, too large). */
export function encodeLayout(layout: unknown): {ok: true; json: string} | {ok: false; error: string} {
  if (!isRecord(layout)) return {ok: false, error: 'LAYOUT_INVALID'};
  let json: string;
  try { json = JSON.stringify(layout); } catch { return {ok: false, error: 'LAYOUT_INVALID'}; }
  // UTF-8 length without TextEncoder (not on every Hermes build): count code units by range.
  let bytes = 0;
  for (let i = 0; i < json.length; i++) {
    const c = json.charCodeAt(i);
    bytes += c < 0x80 ? 1 : c < 0x800 ? 2 : c >= 0xd800 && c < 0xdc00 ? (i++, 4) : 3;
  }
  return bytes > LAYOUT_MAX_BYTES ? {ok: false, error: 'LAYOUT_TOO_LARGE'} : {ok: true, json};
}

async function guarded(call: () => Promise<unknown>): Promise<HomeResult> {
  try { return parseResult(await call()); } catch (error) {
    return {ok: false, error: error instanceof Error && error.message ? `NATIVE_ERROR:${error.message}` : 'NATIVE_ERROR'};
  }
}

/** The bridge over the native module; the mock when the module is absent. */
export function createHomeBridge(nativeModule: HomeBridgeNative | null | undefined, fallback: HomeBridge = createMockHomeBridge()): HomeBridge {
  if (!nativeModule) return fallback;
  const native = nativeModule;
  return {
    native: true,
    async listApps() {
      try { return parseApps(await native.listApps()); } catch { return []; }
    },
    launchApp: (packageName, activityName) => guarded(() => native.launchApp(packageName, activityName ?? null)),
    openAppInfo: packageName => guarded(() => native.openAppInfo(packageName)),
    requestUninstall: packageName => guarded(() => native.requestUninstall(packageName)),
    async getLayout<T extends object>() {
      try { return parseLayout<T>(await native.getLayout()); } catch { return null; }
    },
    async saveLayout(layout) {
      const encoded = encodeLayout(layout);
      if (!encoded.ok) return encoded;
      return guarded(() => native.saveLayout(encoded.json));
    },
    requestNativeFallback(reason) {
      try { native.requestNativeFallback(reason || 'unspecified'); } catch { /* Home falls back on its own watchdog. */ }
    },
    reportReady() {
      try { native.reportReady(); } catch { /* the watchdog decides */ }
    },
    onPackagesChanged(listener) {
      try {
        return native.addListener('onPackagesChanged', raw => {
          const event = parsePackagesChanged(raw);
          if (event) listener(event);
        });
      } catch { return {remove() {}}; }
    },
    async openLiveApp(raw) {
      const tool = parseLiveAppTool(raw);
      if (!tool) return {ok: false, error: 'TOOL_UNKNOWN'};
      if (typeof native.openLiveApp !== 'function') return {ok: false, error: 'UNSUPPORTED'};
      return guarded(async () => native.openLiveApp!(tool));
    },
    async openControlCenter() {
      if (typeof native.openControlCenter !== 'function') return {ok: false, error: 'UNSUPPORTED'};
      return guarded(async () => native.openControlCenter!());
    },
    async setStatusBarStyle(style) {
      if (style !== 'light' && style !== 'dark') return {ok: false, error: 'STYLE_UNKNOWN'};
      if (typeof native.setStatusBarStyle !== 'function') return {ok: false, error: 'UNSUPPORTED'};
      return guarded(async () => native.setStatusBarStyle!(style));
    },
    async setChromeHidden(hidden) {
      if (typeof hidden !== 'boolean') return {ok: false, error: 'BAD_ARGUMENT'};
      if (typeof native.setChromeHidden !== 'function') return {ok: false, error: 'UNSUPPORTED'};
      return guarded(async () => native.setChromeHidden!(hidden));
    },
    async openAgent() {
      if (typeof native.openAgent !== 'function') return {ok: false, error: 'UNSUPPORTED'};
      return guarded(async () => native.openAgent!());
    },
  };
}

export interface MockHomeBridge extends HomeBridge {
  /** What the mock recorded, for tests and for the gallery. */
  readonly calls: string[];
  /** Simulate an install/removal: updates the list and fires `onPackagesChanged`. */
  emit(event: PackagesChangedEvent, apps?: HomeApp[]): void;
}

export const SAMPLE_APPS: readonly HomeApp[] = [
  {packageName: 'com.android.chrome', activityName: 'com.google.android.apps.chrome.Main', label: 'Chrome', iconUri: null, installTime: 0},
  {packageName: 'com.google.android.apps.messaging', activityName: 'com.google.android.apps.messaging.ui.ConversationListActivity', label: 'Messages', iconUri: null, installTime: 0},
  {packageName: 'com.google.android.GoogleCamera', activityName: 'com.android.camera.CameraLauncher', label: 'Camera', iconUri: null, installTime: 0},
  {packageName: 'com.android.settings', activityName: 'com.android.settings.Settings', label: 'Settings', iconUri: null, installTime: 0},
];

/** In-memory bridge: off-device development, web, and tests. Never launches anything. */
export function createMockHomeBridge(apps: readonly HomeApp[] = SAMPLE_APPS): MockHomeBridge {
  let list = [...apps];
  let layout: string | null = null;
  const listeners = new Set<(event: PackagesChangedEvent) => void>();
  const calls: string[] = [];
  const known = (packageName: string, activityName?: string) =>
    list.some(app => app.packageName === packageName && (!activityName || app.activityName === activityName));
  const result = (ok: boolean, error = 'APP_NOT_FOUND'): HomeResult => ok ? {ok: true} : {ok: false, error};
  return {
    native: false,
    calls,
    async listApps() { calls.push('listApps'); return list.map(app => ({...app})); },
    async launchApp(packageName, activityName) { calls.push(`launchApp:${packageName}`); return result(known(packageName, activityName)); },
    async openAppInfo(packageName) { calls.push(`openAppInfo:${packageName}`); return result(known(packageName)); },
    async requestUninstall(packageName) { calls.push(`requestUninstall:${packageName}`); return result(known(packageName)); },
    async getLayout<T extends object>() { calls.push('getLayout'); return parseLayout<T>(layout); },
    async saveLayout(value) {
      calls.push('saveLayout');
      const encoded = encodeLayout(value);
      if (!encoded.ok) return encoded;
      layout = encoded.json;
      return {ok: true};
    },
    requestNativeFallback(reason) { calls.push(`requestNativeFallback:${reason}`); },
    reportReady() { calls.push('reportReady'); },
    async openLiveApp(raw) {
      const tool = parseLiveAppTool(raw);
      calls.push(`openLiveApp:${tool ?? String(raw)}`);
      return tool ? {ok: true} : {ok: false, error: 'TOOL_UNKNOWN'};
    },
    async openControlCenter() { calls.push('openControlCenter'); return {ok: true}; },
    async setStatusBarStyle(style) {
      if (style !== 'light' && style !== 'dark') return {ok: false, error: 'STYLE_UNKNOWN'};
      calls.push(`setStatusBarStyle:${style}`); return {ok: true};
    },
    async setChromeHidden(hidden) {
      if (typeof hidden !== 'boolean') return {ok: false, error: 'BAD_ARGUMENT'};
      calls.push(`setChromeHidden:${hidden}`); return {ok: true};
    },
    async openAgent() { calls.push('openAgent'); return {ok: true}; },
    onPackagesChanged(listener) {
      listeners.add(listener);
      return {remove() { listeners.delete(listener); }};
    },
    emit(event, next) {
      if (next) list = [...next];
      for (const listener of [...listeners]) listener(event);
    },
  };
}
