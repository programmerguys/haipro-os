/**
 * The live desktop's model: what the stock Taku Home desktop decides in Kotlin, mirrored here so the
 * React page lists, orders and sizes its icons the same way. Numbers and tables are the stock ones
 * (modules/taku-home …/home/ui/LauncherPages.kt, AppIcons.kt, LauncherEditing.kt, design/Components.kt,
 * apps/LauncherPresentation.kt, apps/HomePages.kt); livehome.test.mjs holds them against that source.
 * Pure, with no imports that run, so node tests load it as is.
 */
import type {HomeApp} from './homeBridgeContract';

// ---- Which apps the stock desktop draws as glyphs, puts first, and groups -------------------------

/** `LauncherPresentation.packageIcons`: packages drawn as a dark glyph on a rimmed glass plate, by glyph. */
export const GLYPH_PACKAGES: Readonly<Record<string, string>> = {
  'com.android.dialer': 'phone', 'com.google.android.dialer': 'phone',
  'com.android.messaging': 'message', 'com.google.android.apps.messaging': 'message',
  'com.android.camera2': 'camera', 'com.android.camera': 'camera', 'com.google.android.GoogleCamera': 'camera',
  'com.android.browser': 'browser', 'com.android.chrome': 'browser', 'org.chromium.webview_shell': 'browser',
  'com.android.calendar': 'calendar', 'com.android.deskclock': 'clock', 'com.android.contacts': 'contacts',
  'com.android.documentsui': 'files', 'com.google.android.documentsui': 'files', 'com.android.gallery3d': 'gallery',
  'com.android.settings': 'settings', 'com.android.quicksearchbox': 'search',
  'com.android.stk': 'sim', 'com.android.calculator2': 'calculator',
};

/** `LauncherPresentation.coreRoles`, in the order the stock desktop puts them first. */
export const CORE_ROLES: readonly string[] = ['phone', 'browser', 'message', 'camera'];

/**
 * The stock desktop also gives a core role's glyph to whichever app holds that role on the phone
 * (`AppCatalog.corePackages`, resolved from intents at run time). The bridge does not report that, so
 * this names the holders a Taku image ships, first match wins per role: its browser (the role overlay's
 * Surf, else LineageOS Jelly) and its camera (Aperture). A phone whose owner picked another default
 * shows that app with its own icon, in name order, until the bridge reports roles.
 */
export const IMAGE_ROLE_HOLDERS: Readonly<Record<string, readonly string[]>> = {
  browser: ['org.taku.surf', 'org.lineageos.jelly'],
  camera: ['org.lineageos.aperture'],
};

/** `LauncherPresentation.takuIcons`: the shipped Taku apps, grouped into one folder when two or more are listed. */
export const TAKU_PACKAGES: readonly string[] = [
  'org.agentos.agent', 'org.agentos.assistant', 'org.agentos.surfacedemo', 'org.agentos.surfaces',
  'org.agentos.memory', 'org.agentos.proactivity', 'com.tencent.wetype',
];
// Live Lab keeps its own slot. The system conversation has no icon.
const HOME_PACKAGE = 'org.agentos.agent';
/** `LauncherPresentation.TAKU_FOLDER_ID` and the folder's stock name. */
export const TAKU_FOLDER = {id: 'builtin-taku', name: 'Taku'} as const;
/** Where `LauncherPresentation.grid` puts the Taku folder: the ninth slot, or the end of a shorter desktop. */
export const TAKU_FOLDER_SLOT = 8;

const keyOf = (app: Pick<HomeApp, 'packageName' | 'activityName'>): string => `${app.packageName}/${app.activityName}`;
const FOLDER_PREFIX = 'folder:';
export const folderKey = (id: string): string => FOLDER_PREFIX + id;

/** The glyph each listed package is drawn with (`LauncherPresentation.iconAsset`); absent means the app's own icon. */
export function glyphRoles(apps: readonly HomeApp[]): Map<string, string> {
  const listed = new Set(apps.map(app => app.packageName));
  const roles = new Map<string, string>();
  for (const name of listed) if (GLYPH_PACKAGES[name]) roles.set(name, GLYPH_PACKAGES[name]);
  for (const [role, holders] of Object.entries(IMAGE_ROLE_HOLDERS)) {
    const holder = holders.find(name => listed.has(name));
    if (holder && !roles.has(holder)) roles.set(holder, role);
  }
  return roles;
}

// ---- The layout document and the desktop's order ---------------------------------------------------

export const LAYOUT_VERSION = 2;

export interface LiveHomeFolder {name: string; apps: string[]}

/**
 * The saved layout document (`files/live_home_layout.json`). Native keeps it as one opaque JSON object,
 * so fields a later desktop adds survive here untouched.
 */
export interface LiveHomeLayout {
  version: number;
  /** Slots in desktop order: an app's `package/activity`, or `folder:<id>`. Empty until first laid out. */
  order: string[];
  /** Folders by id: the name and the member apps, in order. */
  folders: Record<string, LiveHomeFolder>;
  [extra: string]: unknown;
}

/** One place on the desktop. */
export type Slot =
  | {kind: 'app'; key: string; app: HomeApp}
  | {kind: 'folder'; key: string; id: string; name: string; apps: HomeApp[]};

export const emptyLayout = (): LiveHomeLayout => ({version: LAYOUT_VERSION, order: [], folders: {}});

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);
const keys = (value: unknown): string[] =>
  Array.isArray(value) ? [...new Set(value.filter((k): k is string => typeof k === 'string' && k.length > 0))] : [];

/**
 * Reads a stored document, tolerating anything. A document of another version starts over: version 1
 * belonged to the earlier two-mode desktop and held name order and that desktop's own controls, none
 * of which the user arranged.
 */
export function normalizeLayout(value: unknown): LiveHomeLayout {
  if (!isRecord(value) || value.version !== LAYOUT_VERSION) return emptyLayout();
  const {order, folders, ...extra} = value;
  const kept: Record<string, LiveHomeFolder> = {};
  if (isRecord(folders)) {
    for (const [id, folder] of Object.entries(folders)) {
      if (!isRecord(folder)) continue;
      kept[id] = {name: typeof folder.name === 'string' && folder.name.trim() ? folder.name.trim() : 'Apps', apps: keys(folder.apps)};
    }
  }
  return {...extra, version: LAYOUT_VERSION, order: keys(order), folders: kept};
}

/**
 * The first layout, as `LauncherPresentation.grid` makes it: the core four first (phone, browser,
 * message, camera), every other app after them in the order Home lists them (by name), and the Taku
 * apps together in one folder at the ninth slot.
 */
function seed(apps: readonly HomeApp[]): Pick<LiveHomeLayout, 'order' | 'folders'> {
  const roles = glyphRoles(apps);
  const rank = (app: HomeApp): number => {
    const at = CORE_ROLES.indexOf(roles.get(app.packageName) ?? '');
    return at < 0 ? CORE_ROLES.length : at;
  };
  const taku = apps.filter(app => app.packageName !== HOME_PACKAGE && TAKU_PACKAGES.includes(app.packageName)).map(keyOf);
  const grouped = new Set(taku.length >= 2 ? taku : []);
  const order = apps.map((app, at) => ({app, at})).sort((a, b) => rank(a.app) - rank(b.app) || a.at - b.at)
    .map(entry => keyOf(entry.app)).filter(key => !grouped.has(key));
  if (grouped.size === 0) return {order, folders: {}};
  order.splice(Math.min(TAKU_FOLDER_SLOT, order.length), 0, folderKey(TAKU_FOLDER.id));
  return {order, folders: {[TAKU_FOLDER.id]: {name: TAKU_FOLDER.name, apps: taku}}};
}

/**
 * The desktop for the apps Home lists now, and the document that goes with it. A layout that was
 * never laid out is seeded; after that it only follows the installed apps, as `HomePages.reconcile`
 * does: an uninstalled app leaves, a folder left with one app becomes that app, an empty folder goes,
 * and new apps join at the end. Nothing the user has seen moves. With no apps (Home still listing, or
 * a failed call) the document is left exactly as it was.
 */
export function arrange(catalog: readonly HomeApp[], saved: LiveHomeLayout): {slots: Slot[]; layout: LiveHomeLayout} {
  // During a live upgrade the previous native catalog can still contain the conversation.
  const apps = catalog.filter(app => app.packageName !== HOME_PACKAGE ||
    (app.activityName !== HOME_PACKAGE + '.MainActivity' && app.activityName !== '.MainActivity'));
  if (apps.length === 0) return {slots: [], layout: saved};
  const source = saved.order.length > 0 ? saved : {...saved, ...seed(apps)};
  const byKey = new Map(apps.map(app => [keyOf(app), app]));
  const placed = new Set<string>();
  const take = (key: string): HomeApp | null => {
    const app = byKey.get(key);
    if (!app || placed.has(key)) return null;
    placed.add(key);
    return app;
  };
  const slots: Slot[] = [];
  for (const key of source.order) {
    if (!key.startsWith(FOLDER_PREFIX)) {
      const app = take(key);
      if (app) slots.push({kind: 'app', key, app});
      continue;
    }
    const id = key.slice(FOLDER_PREFIX.length);
    const folder = source.folders[id];
    // Older live layouts automatically grouped Live Lab. Restore it like a newly listed app,
    // without changing any folder the user created.
    const members = (folder?.apps ?? [])
      .filter(key => id !== TAKU_FOLDER.id || byKey.get(key)?.packageName !== HOME_PACKAGE)
      .map(take).filter((app): app is HomeApp => app !== null);
    if (members.length === 1) slots.push({kind: 'app', key: keyOf(members[0]), app: members[0]});
    else if (members.length > 1) slots.push({kind: 'folder', key, id, name: folder.name, apps: members});
  }
  for (const app of apps) {
    const key = keyOf(app);
    if (take(key)) slots.push({kind: 'app', key, app});
  }
  const folders: Record<string, LiveHomeFolder> = {};
  for (const slot of slots) if (slot.kind === 'folder') folders[slot.id] = {name: slot.name, apps: slot.apps.map(keyOf)};
  return {slots, layout: {...source, version: LAYOUT_VERSION, order: slots.map(slot => slot.key), folders}};
}

/** `HomePages.ungroup`: the folder's apps, in order, where the folder was. */
export function ungroup(layout: LiveHomeLayout, id: string): LiveHomeLayout {
  const at = layout.order.indexOf(folderKey(id));
  const folder = layout.folders[id];
  if (at < 0 || !folder) return layout;
  const {[id]: _gone, ...folders} = layout.folders;
  return {...layout, order: [...layout.order.slice(0, at), ...folder.apps, ...layout.order.slice(at + 1)], folders};
}

/** Whether two documents place the same things in the same order (what decides a save). */
export const sameArrangement = (a: LiveHomeLayout, b: LiveHomeLayout): boolean =>
  JSON.stringify([a.order, a.folders]) === JSON.stringify([b.order, b.folders]);

/** `items` in rows of `columns`. */
export function rowsOf<T>(items: readonly T[], columns: number): T[][] {
  const rows: T[][] = [];
  for (let at = 0; at < items.length; at += columns) rows.push(items.slice(at, at + columns));
  return rows;
}

// ---- The grid (LauncherPages.kt) and its icons (AppIcons.kt) ---------------------------------------

/**
 * Icon plate: 60 dp at most, corners 18/60 of its size, a glyph drawn at 48/60 of it; the label sits
 * 4 dp under the plate in a 16 dp line.
 */
export const ICON = {plate: 60, corner: 18 / 60, glyph: 48 / 60, labelGap: 4, labelHeight: 16} as const;
/** Four columns, 16 dp side margins, 16 dp between columns and between rows. */
export const GRID = {columns: 4, side: 16, gap: 16} as const;
/**
 * HomeScreen.kt hands the page `topInset` = status bar (52 dp at least) + 13 and `bottomInset` =
 * 150 + the navigation bar, and starts the stock grid 1 dp above `topInset`.
 */
export const PAGE = {gridLift: 1, statusPad: 13, entryStrip: 150} as const;

export interface GridMetrics {columns: number; side: number; gap: number; cell: number; plate: number; rowHeight: number}

/** The stock grid on a page `width` dp wide: 83 dp cells and 60 dp plates on a 412 dp phone. */
export function gridMetrics(width: number): GridMetrics {
  const usable = Number.isFinite(width) && width > 0 ? width : 412;
  const cell = Math.max(1, (usable - GRID.side * 2 - GRID.gap * (GRID.columns - 1)) / GRID.columns);
  const plate = Math.min(cell, ICON.plate);
  return {columns: GRID.columns, side: GRID.side, gap: GRID.gap, cell, plate, rowHeight: plate + ICON.labelGap + ICON.labelHeight};
}

/**
 * A folder's miniatures: up to four on a 2 × 2 grid, drawn for an 83 dp frame (25.5 dp tiles from
 * (14, 13.85), the second row and column at 43.5) and scaled to the plate.
 */
export function folderMinis(plate: number): {size: number; spots: {x: number; y: number}[]} {
  const k = plate / 83;
  const near = 14 * k, far = 43.5 * k, top = 13.85 * k;
  return {size: 25.5 * k, spots: [{x: near, y: top}, {x: far, y: top}, {x: near, y: far}, {x: far, y: far}]};
}

/** A rect in the page's own coordinates, dp. */
export interface Rect {x: number; y: number; width: number; height: number}

/** The icon cell (plate, gap, label; `labelWidth` wide) around a plate: what a long-press menu hangs from. */
export function cellAround(plate: Rect, labelWidth: number): Rect {
  return {x: plate.x + plate.width / 2 - labelWidth / 2, y: plate.y, width: labelWidth, height: plate.height + ICON.labelGap + ICON.labelHeight};
}

// ---- The long-press menu (LauncherEditing.kt: LauncherDropdown, MenuRows) ---------------------------

/** 280 dp wide at most, 16 dp from the page's sides, 10 dp from what it hangs from; 52 dp rows inside 6 dp. */
export const MENU = {width: 280, margin: 16, gap: 10, radius: 26, padding: 6, row: 52, statusGap: 12, navGap: 16} as const;

export const menuHeight = (rows: number): number => MENU.padding * 2 + rows * MENU.row;

/**
 * Where the menu goes: centred on its anchor and kept 16 dp inside the page; under the anchor when it
 * fits above the navigation bar, else over it; never over the status bar. `top` and `bottom` are the
 * status and navigation bar heights.
 */
export function placeMenu(anchor: Rect, page: {width: number; height: number}, bars: {top: number; bottom: number}, rows: number): {left: number; top: number; width: number} {
  const clamp = (value: number, low: number, high: number) => Math.max(low, Math.min(high, value));
  const width = Math.min(MENU.width, page.width - MENU.margin * 2);
  const height = menuHeight(rows);
  const ceiling = bars.top + MENU.statusGap, floor = page.height - bars.bottom - MENU.navGap;
  const left = clamp(anchor.x + anchor.width / 2 - width / 2, MENU.margin, Math.max(MENU.margin, page.width - width - MENU.margin));
  const below = anchor.y + anchor.height + MENU.gap;
  const top = below + height <= floor ? below : anchor.y - MENU.gap - height;
  return {left, top: clamp(top, ceiling, Math.max(ceiling, floor - height)), width};
}

/** The dimming layer behind an icon's menu as an SVG path: the whole page, less the oval over the icon's plate. */
export function dimPath(page: {width: number; height: number}, plate: Rect): string {
  const rx = plate.width / 2, ry = plate.height / 2;
  return `M0 0H${page.width}V${page.height}H0Z M${plate.x} ${plate.y + ry}a${rx} ${ry} 0 1 0 ${plate.width} 0a${rx} ${ry} 0 1 0 ${-plate.width} 0Z`;
}

// ---- An opened folder (LauncherOverlays.kt: FolderSheet in a TakuDialog) ---------------------------

/** A card 24 dp from the page's sides with 20 dp padding; four cells a row, 12 dp apart, rows 16 dp apart. */
export const SHEET = {margin: 24, padding: 20, spacing: 16, radius: 32, gap: 12, columns: 4, plateMax: 64, labelRoom: 12} as const;

/** The plate and cell an opened folder uses: four cells (plate + 12 dp label room) and three gaps fill the card. */
export function sheetMetrics(pageWidth: number): {plate: number; cell: number} {
  const inner = pageWidth - SHEET.margin * 2 - SHEET.padding * 2;
  const plate = Math.max(1, Math.min(SHEET.plateMax, (inner - SHEET.gap * (SHEET.columns - 1)) / SHEET.columns - SHEET.labelRoom));
  return {plate, cell: plate + SHEET.labelRoom};
}
