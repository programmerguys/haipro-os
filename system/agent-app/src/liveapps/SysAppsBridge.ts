/**
 * The live system tools' contract with their host (`TakuSysApps` native module when an APK ships one;
 * the in-memory mock otherwise). Read-only by construction: there is no write, delete, move or open-
 * by-path method. Files are addressed as (logical root, checked relative path) — see ./filePolicy —
 * and every answer is parsed defensively, so a malformed or hostile native answer becomes an empty
 * list or `{ok: false}`, never an exception in a render and never a sensitive entry on screen.
 *
 * Pure: no React Native import.
 */
import {FILE_ROOTS, checkRelativePath, isFileRoot, isSensitiveName, type FileRoot} from './filePolicy.ts';
import {normalizeRates} from './calcEngine.ts';

export interface FileEntry {name: string; kind: 'dir' | 'file'; size: number; modified: number}
export type ListResult = {ok: true; root: FileRoot; path: string; entries: FileEntry[]} | {ok: false; error: string};
export type SysResult = {ok: true} | {ok: false; error: string};

export type SlotState = 'live' | 'trial' | 'native' | 'off';
export interface LiveSlot {id: string; label: string; state: SlotState; bundle: string | null}

export interface Subscription {remove(): void}

export interface SysAppsBridge {
  readonly native: boolean;
  listDir(root: FileRoot, path: string): Promise<ListResult>;
  /** Live-OS slots (desktop, -1, lock canvas, system tools…) and what each one is running. */
  getSlots(): Promise<LiveSlot[]>;
  /** Ask the host to put `slot` (or every live slot: 'all') back on its native golden shell. */
  requestGoldenFallback(slot: string, reason: string): Promise<SysResult>;
  /** Fresher currency rates if the host has them; null → the calculator's offline reference table. */
  getRates(): Promise<Record<string, number> | null>;
  /** Read-only device facts; null when the host has none (mock, older APK). */
  getSystemInfo(): Promise<SystemInfo | null>;
  /** The next alarm the system knows of (epoch ms), or null. */
  getNextAlarm(): Promise<number | null>;
  /** Opens one of a fixed set of Settings screens (never an arbitrary intent). */
  openSettings(screen: SettingsScreen): Promise<SysResult>;
  reportReady(): void;
}

export interface SystemInfo {
  model: string; manufacturer: string; android: string; sdk: number;
  battery: number | null; charging: boolean; storageFree: number | null; storageTotal: number | null;
}

/** SETTINGS_SCREENS in SysAppsBridgeModule.kt. */
export const SETTINGS_SCREENS = ['main', 'wifi', 'bluetooth', 'display', 'sound', 'battery', 'apps', 'storage', 'date', 'notifications', 'about'] as const;
export type SettingsScreen = typeof SETTINGS_SCREENS[number];

export interface SysAppsNative {
  listDir(root: string, path: string): Promise<string>;
  getSlots(): Promise<string>;
  requestGoldenFallback(slot: string, reason: string): Promise<string>;
  getRates(): Promise<string | null>;
  reportReady(): void;
  /** Absent on APKs older than the system tools host (LiveSysAppActivity). */
  getSystemInfo?(): Promise<string>;
  getNextAlarm?(): Promise<string>;
  openSettings?(screen: string): string;
}

export const LIST_MAX_ENTRIES = 500;
const SLOT_STATES: readonly SlotState[] = ['live', 'trial', 'native', 'off'];

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);
const num = (value: unknown) => typeof value === 'number' && Number.isFinite(value) && value >= 0 ? value : 0;

function parseJson(raw: unknown): unknown {
  if (typeof raw !== 'string') return raw;
  try { return JSON.parse(raw); } catch { return undefined; }
}

/** Entries native returned, minus anything malformed, path-like, dot-only or sensitive. Dirs first. */
export function parseEntries(raw: unknown): FileEntry[] {
  const value = parseJson(raw);
  const list = Array.isArray(value) ? value : isRecord(value) && Array.isArray(value.entries) ? value.entries : [];
  const seen = new Set<string>();
  const entries: FileEntry[] = [];
  for (const item of list) {
    if (!isRecord(item) || typeof item.name !== 'string') continue;
    const name = item.name;
      if (!name || name.length > 255 || /[/\\\u0000-\u001f]/.test(name) || /^\.+$/.test(name) || isSensitiveName(name) || seen.has(name)) continue;
    seen.add(name);
    entries.push({name, kind: item.kind === 'dir' ? 'dir' : 'file', size: num(item.size), modified: num(item.modified)});
    if (entries.length >= LIST_MAX_ENTRIES) break;
  }
  return entries.sort((a, b) => a.kind === b.kind ? a.name.localeCompare(b.name) : a.kind === 'dir' ? -1 : 1);
}

export function parseSlots(raw: unknown): LiveSlot[] {
  const value = parseJson(raw);
  if (!Array.isArray(value)) return [];
  return value.filter(isRecord).filter(slot => typeof slot.id === 'string' && slot.id).slice(0, 16).map(slot => ({
    id: String(slot.id).slice(0, 40),
    label: typeof slot.label === 'string' && slot.label ? slot.label.slice(0, 40) : String(slot.id),
    state: SLOT_STATES.includes(slot.state as SlotState) ? slot.state as SlotState : 'off',
    bundle: typeof slot.bundle === 'string' && slot.bundle ? slot.bundle.slice(0, 16) : null,
  }));
}

const short = (value: unknown, max = 40) => typeof value === 'string' ? value.slice(0, max) : '';
const maybeNum = (value: unknown) => typeof value === 'number' && Number.isFinite(value) && value >= 0 ? value : null;

export function parseSystemInfo(raw: unknown): SystemInfo | null {
  const value = parseJson(raw);
  if (!isRecord(value)) return null;
  const battery = maybeNum(value.battery);
  return {
    model: short(value.model), manufacturer: short(value.manufacturer), android: short(value.android, 16), sdk: num(value.sdk),
    battery: battery !== null && battery <= 100 ? battery : null, charging: value.charging === true,
    storageFree: maybeNum(value.storageFree), storageTotal: maybeNum(value.storageTotal),
  };
}

export function parseNextAlarm(raw: unknown): number | null {
  const value = parseJson(raw);
  return isRecord(value) ? maybeNum(value.at) : null;
}

function parseResult(raw: unknown): SysResult {
  const value = parseJson(raw);
  if (isRecord(value) && value.ok === true) return {ok: true};
  return {ok: false, error: isRecord(value) && typeof value.error === 'string' && value.error ? value.error : 'BAD_RESPONSE'};
}

/** Root + path checks shared by the native bridge and the mock: refusals never reach the host. */
function checked(root: unknown, path: unknown): {ok: true; root: FileRoot; path: string} | {ok: false; error: string} {
  if (!isFileRoot(root)) return {ok: false, error: 'ROOT_UNKNOWN'};
  const check = checkRelativePath(path);
  return check.ok ? {ok: true, root, path: check.path} : check;
}

const safeReason = (reason: string) => (typeof reason === 'string' && reason ? reason.slice(0, 64) : 'unspecified');

export function createSysAppsBridge(nativeModule: SysAppsNative | null | undefined, fallback: SysAppsBridge = createMockSysAppsBridge()): SysAppsBridge {
  if (!nativeModule) return fallback;
  const native = nativeModule;
  return {
    native: true,
    async listDir(root, path) {
      const target = checked(root, path);
      if (!target.ok) return target;
      try {
        const raw = parseJson(await native.listDir(target.root, target.path));
        if (isRecord(raw) && raw.ok === false) return {ok: false, error: typeof raw.error === 'string' ? raw.error : 'LIST_FAILED'};
        return {ok: true, root: target.root, path: target.path, entries: parseEntries(raw)};
      } catch { return {ok: false, error: 'NATIVE_ERROR'}; }
    },
    async getSlots() { try { return parseSlots(await native.getSlots()); } catch { return []; } },
    async requestGoldenFallback(slot, reason) {
      if (typeof slot !== 'string' || !/^[a-z0-9_-]{1,40}$/i.test(slot)) return {ok: false, error: 'SLOT_UNKNOWN'};
      try { return parseResult(await native.requestGoldenFallback(slot, safeReason(reason))); } catch { return {ok: false, error: 'NATIVE_ERROR'}; }
    },
    async getRates() {
      try {
        const raw = parseJson(await native.getRates());
        return isRecord(raw) ? normalizeRates(raw) : null;
      } catch { return null; }
    },
    async getSystemInfo() {
      if (typeof native.getSystemInfo !== 'function') return null;
      try { return parseSystemInfo(await native.getSystemInfo()); } catch { return null; }
    },
    async getNextAlarm() {
      if (typeof native.getNextAlarm !== 'function') return null;
      try { return parseNextAlarm(await native.getNextAlarm()); } catch { return null; }
    },
    async openSettings(screen) {
      if (!(SETTINGS_SCREENS as readonly unknown[]).includes(screen)) return {ok: false, error: 'SCREEN_UNKNOWN'};
      if (typeof native.openSettings !== 'function') return {ok: false, error: 'UNSUPPORTED'};
      try { return parseResult(native.openSettings(screen)); } catch { return {ok: false, error: 'NATIVE_ERROR'}; }
    },
    reportReady() { try { native.reportReady(); } catch { /* host watchdog decides */ } },
  };
}

export interface MockSysAppsBridge extends SysAppsBridge {readonly calls: string[]}

type MockTree = Record<string, Record<string, {name: string; kind: 'dir' | 'file'; size?: number}[]>>;

export const SAMPLE_TREE: MockTree = {
  workspace: {
    '': [{name: 'notes', kind: 'dir'}, {name: 'plans', kind: 'dir'}, {name: 'README.md', kind: 'file', size: 1840}, {name: '.env', kind: 'file', size: 64}],
    notes: [{name: 'week-50.md', kind: 'file', size: 3120}, {name: 'ideas.md', kind: 'file', size: 912}],
    plans: [{name: 'live-os.md', kind: 'file', size: 5400}],
  },
  documents: {'': [{name: 'Invoices', kind: 'dir'}, {name: 'reading-list.txt', kind: 'file', size: 420}], Invoices: []},
  downloads: {'': [{name: 'poster.pdf', kind: 'file', size: 820_000}, {name: 'server.pem', kind: 'file', size: 1700}]},
  pictures: {'': [{name: 'Screenshots', kind: 'dir'}], Screenshots: [{name: 'home.png', kind: 'file', size: 240_000}]},
};

export const SAMPLE_SLOTS: LiveSlot[] = [
  {id: 'home', label: 'Desktop', state: 'live', bundle: 'a17abddd'},
  {id: 'minus-one', label: '-1 page', state: 'native', bundle: null},
  {id: 'lock-canvas', label: 'Lock canvas', state: 'trial', bundle: 'a17abddd'},
  {id: 'sys-apps', label: 'System tools', state: 'live', bundle: 'a17abddd'},
];

/** In-memory host. Uses the same root/path checks and entry filtering as the native bridge. */
export function createMockSysAppsBridge(tree: MockTree = SAMPLE_TREE, slots: LiveSlot[] = SAMPLE_SLOTS): MockSysAppsBridge {
  const calls: string[] = [];
  let current = slots.map(slot => ({...slot}));
  return {
    native: false,
    calls,
    async listDir(root, path) {
      calls.push(`listDir:${String(root)}:${String(path)}`);
      const target = checked(root, path);
      if (!target.ok) return target;
      const dir = tree[target.root]?.[target.path];
      if (!dir) return {ok: false, error: 'NOT_FOUND'};
      return {ok: true, root: target.root, path: target.path, entries: parseEntries(dir.map(entry => ({...entry, modified: 0})))};
    },
    async getSlots() { calls.push('getSlots'); return current.map(slot => ({...slot})); },
    async requestGoldenFallback(slot, reason) {
      calls.push(`requestGoldenFallback:${slot}:${safeReason(reason)}`);
      if (slot !== 'all' && !current.some(s => s.id === slot)) return {ok: false, error: 'SLOT_UNKNOWN'};
      current = current.map(s => slot === 'all' || s.id === slot ? {...s, state: 'native', bundle: null} : s);
      return {ok: true};
    },
    async getRates() { return null; },
    async getSystemInfo() { calls.push('getSystemInfo'); return null; },
    async getNextAlarm() { calls.push('getNextAlarm'); return null; },
    async openSettings(screen) {
      calls.push(`openSettings:${String(screen)}`);
      return (SETTINGS_SCREENS as readonly unknown[]).includes(screen) ? {ok: true} : {ok: false, error: 'SCREEN_UNKNOWN'};
    },
    reportReady() { calls.push('reportReady'); },
  };
}

export {FILE_ROOTS};
