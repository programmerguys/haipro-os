import assert from 'node:assert/strict';
import {readFileSync, readdirSync} from 'node:fs';
import {dirname, join} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {
  LAYOUT_MAX_BYTES, appKey, createHomeBridge, createMockHomeBridge, encodeLayout, parseApps, parsePackagesChanged, parseResult,
} from './homeBridgeContract.ts';
import {
  CORE_ROLES, GLYPH_PACKAGES, GRID, ICON, IMAGE_ROLE_HOLDERS, LAYOUT_VERSION, MENU, PAGE, SHEET, TAKU_FOLDER, TAKU_FOLDER_SLOT, TAKU_PACKAGES,
  arrange, cellAround, dimPath, emptyLayout, folderKey, folderMinis, glyphRoles, gridMetrics, menuHeight, normalizeLayout, placeMenu, rowsOf,
  sameArrangement, sheetMetrics, ungroup,
} from './liveHomeGrid.ts';
import {LONG_PRESS_MS, copy, motion, tone, type} from './liveHomeTheme.ts';

const here = dirname(fileURLToPath(import.meta.url));
const read = file => readFileSync(join(here, file), 'utf8');
const root = read('LiveHomeRoot.tsx');
const parts = read('LiveHomeParts.tsx');
const bridgeSource = read('HomeBridge.ts');
const index = readFileSync(join(here, '..', '..', 'index.ts'), 'utf8');
/** Everything the live desktop page is made of (the off-device shot under shots/ is not part of the app). */
const PAGE_FILES = ['LiveHomeRoot.tsx', 'LiveHomeParts.tsx', 'liveHomeTheme.ts', 'liveHomeGrid.ts', 'HomeBridge.ts', 'homeBridgeContract.ts'];

/** The stock desktop this page stands in for: Taku Home's own Kotlin, resources and image defaults. */
const stockHome = join(here, '..', '..', 'modules', 'taku-home', 'android', 'src', 'main');
const kotlin = file => readFileSync(join(stockHome, 'java', 'org', 'agentos', 'agent', 'home', file), 'utf8');
const strings = folder => readFileSync(join(stockHome, 'res', folder, 'launcher_strings.xml'), 'utf8');
const stockString = (xml, name) => new RegExp(`<string name="${name}">([^<]*)</string>`).exec(xml)?.[1];

const app = (packageName, label = packageName, activityName = `${packageName}.Main`) => ({packageName, activityName, label, iconUri: null, installTime: 0});
const key = packageName => `${packageName}/${packageName}.Main`;
const labels = slots => slots.map(slot => (slot.kind === 'folder' ? `[${slot.name}: ${slot.apps.map(a => a.label).join(', ')}]` : slot.app.label));

/** A fake TakuHomeBridge module answering JSON strings, recording calls. */
function fakeNative(overrides = {}) {
  const calls = [];
  const listeners = [];
  const native = {
    calls, listeners,
    listApps: async () => JSON.stringify([app('com.b', 'Beta'), {packageName: 'x'}, app('com.a', 'Alpha'), app('com.b', 'Beta')]),
    launchApp: async (pkg, activity) => { calls.push(['launchApp', pkg, activity]); return JSON.stringify({ok: true}); },
    openAppInfo: async pkg => { calls.push(['openAppInfo', pkg]); return JSON.stringify({ok: false, error: 'APP_NOT_FOUND'}); },
    requestUninstall: async () => { throw new Error('boom'); },
    getLayout: async () => null,
    saveLayout: async json => { calls.push(['saveLayout', json]); return JSON.stringify({ok: true}); },
    requestNativeFallback: reason => calls.push(['requestNativeFallback', reason]),
    reportReady: () => calls.push(['reportReady']),
    addListener: (event, listener) => { listeners.push([event, listener]); return {remove() {}}; },
    ...overrides,
  };
  return native;
}

// ---- The HomeBridge contract ------------------------------------------------------------------------

test('the native bridge parses answers defensively: bad records dropped, duplicates collapsed', async () => {
  const bridge = createHomeBridge(fakeNative());
  assert.equal(bridge.native, true);
  const apps = await bridge.listApps();
  assert.deepEqual(apps.map(a => a.label), ['Beta', 'Alpha']);
  assert.deepEqual(apps[0], {packageName: 'com.b', activityName: 'com.b.Main', label: 'Beta', iconUri: null, installTime: 0});
  assert.deepEqual(await createHomeBridge(fakeNative({listApps: async () => 'not json'})).listApps(), []);
  assert.deepEqual(await createHomeBridge(fakeNative({listApps: async () => { throw new Error('x'); }})).listApps(), []);
});

test('actions pass the activity through and turn every failure into {ok:false, error}', async () => {
  const native = fakeNative();
  const bridge = createHomeBridge(native);
  assert.deepEqual(await bridge.launchApp('com.a'), {ok: true});
  assert.deepEqual(native.calls.at(-1), ['launchApp', 'com.a', null]);
  await bridge.launchApp('com.a', 'com.a.Other');
  assert.deepEqual(native.calls.at(-1), ['launchApp', 'com.a', 'com.a.Other']);
  assert.deepEqual(await bridge.openAppInfo('com.a'), {ok: false, error: 'APP_NOT_FOUND'});
  assert.deepEqual(await bridge.requestUninstall('com.a'), {ok: false, error: 'NATIVE_ERROR:boom'});
  assert.deepEqual(parseResult('{"ok":"yes"}'), {ok: false, error: 'BAD_RESPONSE'});
});

test('layouts are one JSON object, size-capped before they reach native', async () => {
  const native = fakeNative();
  const bridge = createHomeBridge(native);
  assert.deepEqual(await bridge.saveLayout({version: 2, order: ['a/b'], folders: {}}), {ok: true});
  assert.equal(native.calls.at(-1)[1], '{"version":2,"order":["a/b"],"folders":{}}');
  assert.deepEqual(await bridge.saveLayout([1, 2]), {ok: false, error: 'LAYOUT_INVALID'});
  assert.deepEqual(encodeLayout({big: 'x'.repeat(LAYOUT_MAX_BYTES)}), {ok: false, error: 'LAYOUT_TOO_LARGE'});
  // Multi-byte text counts as UTF-8 bytes, as native measures it.
  assert.equal(encodeLayout({t: '桌'.repeat(Math.floor(LAYOUT_MAX_BYTES / 3))}).ok, false);
  assert.equal(encodeLayout({t: '桌'.repeat(1000)}).ok, true);
  assert.equal(await bridge.getLayout(), null);
  assert.deepEqual(await createHomeBridge(fakeNative({getLayout: async () => '{"version":2,"order":[]}'})).getLayout(), {version: 2, order: []});
  assert.equal(await createHomeBridge(fakeNative({getLayout: async () => '[1]'})).getLayout(), null);
});

test('packagesChanged events are parsed; fallback and ready reach native and never throw', () => {
  const native = fakeNative();
  const bridge = createHomeBridge(native);
  const seen = [];
  bridge.onPackagesChanged(event => seen.push(event));
  const [[event, listener]] = native.listeners;
  assert.equal(event, 'onPackagesChanged');
  listener({packageName: 'com.new', change: 'added'});
  listener({packageName: '', change: 'added'});
  listener({packageName: 'com.x', change: 'weird'});
  assert.deepEqual(seen, [{packageName: 'com.new', change: 'added'}, {packageName: 'com.x', change: 'changed'}]);
  assert.equal(parsePackagesChanged(null), null);
  bridge.requestNativeFallback('');
  bridge.reportReady();
  assert.deepEqual(native.calls.slice(-2), [['requestNativeFallback', 'unspecified'], ['reportReady']]);
  const throwing = createHomeBridge(fakeNative({requestNativeFallback: () => { throw new Error('gone'); }, reportReady: () => { throw new Error('gone'); }}));
  assert.doesNotThrow(() => { throwing.requestNativeFallback('user'); throwing.reportReady(); });
});

test('without the native module (older APK, web, tests) the mock serves the same contract', async () => {
  const bridge = createHomeBridge(null);
  assert.equal(bridge.native, false);
  assert.ok((await bridge.listApps()).length > 0);
  const mock = createMockHomeBridge([app('com.a', 'Alpha')]);
  assert.deepEqual(await mock.launchApp('com.a'), {ok: true});
  assert.deepEqual(await mock.launchApp('com.zz'), {ok: false, error: 'APP_NOT_FOUND'});
  await mock.saveLayout({version: 2, order: ['com.a/com.a.Main'], folders: {}});
  assert.deepEqual(await mock.getLayout(), {version: 2, order: ['com.a/com.a.Main'], folders: {}});
  const events = [];
  const sub = mock.onPackagesChanged(e => events.push(e));
  mock.emit({packageName: 'com.b', change: 'added'}, [app('com.a'), app('com.b')]);
  sub.remove();
  mock.emit({packageName: 'com.c', change: 'added'});
  assert.equal(events.length, 1);
  assert.equal((await mock.listApps()).length, 2);
  assert.deepEqual(parseApps([app('a')]).map(appKey), ['a/a.Main']);
});

// ---- The same desktop as the stock one: its numbers, held against Taku Home's own source -------------

test('which apps are glyphs, which come first and which form the Taku folder are the stock rules', () => {
  const presentation = kotlin('apps/LauncherPresentation.kt');
  const pairs = block => Object.fromEntries([...block.matchAll(/"([^"]+)" to "([^"]+)"/g)].map(m => [m[1], m[2]]));
  assert.deepEqual({...GLYPH_PACKAGES}, pairs(/private val packageIcons = mapOf\(([\s\S]*?)\n {2}\)/.exec(presentation)[1]), 'LauncherPresentation.packageIcons');
  assert.deepEqual([...TAKU_PACKAGES], Object.keys(pairs(/val takuIcons = mapOf\(([\s\S]*?)\n {2}\)/.exec(presentation)[1])), 'LauncherPresentation.takuIcons');
  const quoted = text => [...text.matchAll(/"([^"]+)"/g)].map(m => m[1]);
  assert.deepEqual([...CORE_ROLES].sort(), quoted(/val coreRoles = setOf\(([^)]*)\)/.exec(presentation)[1]).sort());
  assert.deepEqual([...CORE_ROLES], quoted(/val priority = listOf\(([^)]*)\)/.exec(presentation)[1]), 'the order they are put first in');
  assert.match(presentation, new RegExp(`const val TAKU_FOLDER_ID = "${TAKU_FOLDER.id}"`));
  assert.match(presentation, new RegExp(`folderName: String = "${TAKU_FOLDER.name}"`));
  assert.match(presentation, new RegExp(`slots\\.add\\(minOf\\(${TAKU_FOLDER_SLOT}, slots\\.size\\), Slot\\.Folder\\(`));
  assert.match(presentation, /if \(taku\.size >= 2\) taku\.toSet\(\) else emptySet\(\)/, 'a lone Taku app stays on the desktop');
  // The roles Home resolves at run time: what a Taku image ships as its camera and its browser.
  assert.match(kotlin('menuscan/MenuCaptureProvider.kt'), new RegExp(`const val CAMERA = "${IMAGE_ROLE_HOLDERS.camera[0]}"`));
  const browserRole = readFileSync(join(here, '..', '..', '..', '..', 'image', 'browser', 'overlay', 'res', 'values', 'config.xml'), 'utf8');
  assert.match(browserRole, new RegExp(`<string name="config_defaultBrowser"[^>]*>${IMAGE_ROLE_HOLDERS.browser[0]}</string>`));
  for (const holders of Object.values(IMAGE_ROLE_HOLDERS)) for (const name of holders) assert.ok(!(name in GLYPH_PACKAGES), `${name} is only a run-time holder`);
  assert.deepEqual(Object.keys(IMAGE_ROLE_HOLDERS).filter(role => !CORE_ROLES.includes(role)), [], 'only core roles are resolved at run time');
});

test('the grid, the icon plate and the label are the stock sizes', () => {
  const pages = kotlin('ui/LauncherPages.kt'), icons = kotlin('ui/AppIcons.kt'), screen = kotlin('ui/HomeScreen.kt'), tokens = kotlin('design/Tokens.kt');
  // Four columns of (width − 2 × 16 − 3 × 16) / 4, rows 16 dp apart.
  assert.match(pages, /private fun cellFor\(width: Dp\): Dp = \(width - TakuSpacing\.gutter \* 2 - 16\.dp \* 3\) \/ 4/);
  assert.match(pages, /val gap = TakuSpacing\.lg\n {2}val plate = cell\.coerceAtMost\(HOME_ICON_SIZE\)/);
  assert.match(tokens, /val lg: Dp = 16\.dp/);
  assert.match(tokens, /val gutter: Dp = lg/);
  assert.deepEqual(GRID, {columns: 4, side: 16, gap: 16});
  // A 60 dp plate with 18/60 corners, a glyph at 48/60, then 4 dp and a 16 dp label line.
  assert.match(icons, /private const val ICON_CORNER = 18f \/ 60f/);
  assert.match(icons, /val HOME_ICON_SIZE = 60\.dp/);
  assert.match(icons, /val iconSize = if \(glyph\) plate \* \(48f \/ 60f\) else plate/);
  assert.match(icons, /verticalArrangement = Arrangement\.spacedBy\(TakuSpacing\.xs\)/);
  assert.match(tokens, /val xs: Dp = 4\.dp/);
  assert.match(icons, /modifier = Modifier\.width\(labelWidth\)\.height\(16\.dp\)/);
  assert.match(pages, /private val LABEL_BLOCK = 20\.dp/);
  assert.deepEqual(ICON, {plate: 60, corner: 18 / 60, glyph: 48 / 60, labelGap: 4, labelHeight: 16});
  // A Pixel 9 page (1080 px at 2.625) is 411.43 dp wide: 82.86 dp cells, 60 dp plates, 80 dp rows.
  const m = gridMetrics(1080 / 2.625);
  assert.ok(Math.abs(m.cell - 82.857) < 0.001);
  assert.equal(m.plate, 60);
  assert.equal(m.rowHeight, 80);
  assert.ok(Math.abs(m.side * 2 + m.cell * 4 + m.gap * 3 - 1080 / 2.625) < 1e-9, 'four cells and three gaps fill the page between its margins');
  assert.equal(gridMetrics(412).cell, 83);
  // A wide screen keeps four columns and 60 dp plates; a narrow one shrinks the plate with its cell.
  assert.deepEqual([gridMetrics(900).columns, gridMetrics(900).plate, gridMetrics(900).cell], [4, 60, 205]);
  assert.equal(gridMetrics(280).plate, gridMetrics(280).cell);
  assert.equal(gridMetrics(NaN).cell, 83);
  // Home hands the page the insets its own desktop page uses, and starts that page's grid 1 dp higher.
  assert.match(screen, /val topInset = max\(statusInset, 52\.dp\) \+ 13\.dp/);
  assert.match(screen, /val bottomInset = 150\.dp \+ navInset/);
  assert.match(screen, /HomePage\(controller, 0, backdrop, homeScroll, topInset - 1\.dp \+/);
  assert.deepEqual(PAGE, {gridLift: 1, statusPad: 13, entryStrip: 150});
  // A folder's miniatures, drawn for an 83 dp frame.
  assert.match(icons, /val k = plate \/ 83\.dp\n {2}val mini = 25\.5\.dp \* k/);
  assert.match(icons, /val x = if \(i % 2 == 0\) 14\.dp else 43\.5\.dp\n {6}val y = if \(i < 2\) 13\.85\.dp else 43\.5\.dp/);
  assert.deepEqual(folderMinis(83), {size: 25.5, spots: [{x: 14, y: 13.85}, {x: 43.5, y: 13.85}, {x: 14, y: 43.5}, {x: 43.5, y: 43.5}]});
  assert.ok(Math.abs(folderMinis(60).size - 25.5 * 60 / 83) < 1e-9);
  // The cell a menu hangs from: the label's width, the plate and the label's height.
  assert.deepEqual(cellAround({x: 100, y: 200, width: 60, height: 60}, 83), {x: 88.5, y: 200, width: 83, height: 80});
});

test('colours, type and timing are the stock tokens', () => {
  const tokens = kotlin('design/Tokens.kt'), theme = kotlin('design/Theme.kt'), icons = kotlin('ui/AppIcons.kt');
  const alpha = name => Number(new RegExp(`\\b${name} = (?:content|surface)\\(([\\d.]+)f\\)`).exec(tokens)[1]);
  const black = a => `rgba(0,0,0,${a})`, white = a => `rgba(255,255,255,${a})`;
  // Labels are Content/800; plates Surface/600 with a Surface/400 rim on glyph apps and folders.
  assert.match(icons, /style = TakuTheme\.type\.bodySm\.copy\(color = TakuTheme\.colors\.textSecondary, textAlign = TextAlign\.Center\),\n {6}maxLines = 1,\n {6}overflow = TextOverflow\.Ellipsis,/);
  assert.match(icons, /GlassSurface\(backdrop, modifier\.size\(plate\)\.then\(rim\), shape = shape, fill = TakuTheme\.colors\.surfaceGlass\)/);
  assert.match(icons, /Modifier\.border\(1\.dp, TakuTheme\.colors\.strokeFrosted, shape\)/);
  assert.match(tokens, /textPrimary = content900, textSecondary = content800,/);
  assert.match(tokens, /surfaceCard = surface900, surfaceRaised = surface800, surfaceGlass = surface600,/);
  assert.match(tokens, /strokeFrosted = surface400,/);
  assert.match(tokens, /scrim = content400, scrimLight = Color\(0f, 0f, 0f, 0\.12f\),/);
  assert.match(tokens, /surfaceInverse = foreground, surfaceMuted = surfaceSecondary, surfaceIcon = surfaceDefault,/);
  assert.match(tokens, /val destructive = Color\(0xFFCF343E\)/);
  assert.equal(tone.textPrimary, black(alpha('content900')));
  assert.equal(tone.textSecondary, black(alpha('content800')));
  assert.equal(tone.plate, white(alpha('surface600')));
  assert.equal(tone.rim, white(alpha('surface400')));
  // Menus and the folder card are Surface/900 laid over Main/Canvas, as one opaque colour (nothing behind them shows through).
  const canvas = Number.parseInt(/val canvas = Color\(0xFF([0-9A-F]{2})\1\1\)/.exec(tokens)[1], 16);
  const blended = Math.round(alpha('surface900') * 255 + (1 - alpha('surface900')) * canvas).toString(16).toUpperCase();
  assert.equal(tone.card, `#${blended}${blended}${blended}`);
  assert.equal(tone.scrim, black(alpha('content400')));
  assert.equal(tone.scrimLight, black(0.12));
  assert.equal(tone.destructive, '#CF343E');
  assert.equal(tone.miniPlate, '#FFFFFF');
  // Hanken Grotesk and Space Grotesk at the stock sizes, line heights and −1 % tracking.
  const style = name => {
    const [, family, size, line] = new RegExp(`${name} = style\\((\\w+), FontWeight\\.Normal, ([\\d.]+)f, ([\\d.]+)f\\)`).exec(theme);
    return {fontFamily: {body: 'TakuBody', display: 'TakuDisplay'}[family], fontSize: Number(size), lineHeight: Number(size) * Number(line)};
  };
  assert.match(theme, /tracking: Float = -0\.01f/);
  assert.match(theme, /val body = font\(context, "hanken_grotesk_regular", FontWeight\.Normal\)/);
  assert.match(theme, /val display = font\(context, "space_grotesk_regular", FontWeight\.Normal\)/);
  for (const role of ['bodySm', 'bodyLg', 'headingXl']) {
    const stock = style(role);
    assert.equal(type[role].fontFamily, stock.fontFamily, role);
    assert.equal(type[role].fontSize, stock.fontSize, role);
    assert.ok(Math.abs(type[role].lineHeight - stock.lineHeight) < 1e-9, role);
    assert.ok(Math.abs(type[role].letterSpacing + stock.fontSize * 0.01) < 1e-9, role);
  }
  // Things appear on the stock spring (damping ratio 0.8, stiffness 400), after Android's own long-press delay.
  assert.match(tokens, /fun <T> appear\(\): FiniteAnimationSpec<T> = spring\(dampingRatio = 0\.8f, stiffness = Spring\.StiffnessMediumLow\)/);
  assert.equal(motion.appear.stiffness, 400);
  assert.ok(Math.abs(motion.appear.damping / (2 * Math.sqrt(motion.appear.stiffness * motion.appear.mass)) - 0.8) < 1e-9);
  assert.equal(LONG_PRESS_MS, 400);
  // The menu's words are the stock strings.
  for (const [language, folder] of [['en', 'values'], ['zh', 'values-zh']]) {
    const xml = strings(folder);
    assert.equal(copy[language].appInfo, stockString(xml, 'home_app_info'));
    assert.equal(copy[language].uninstall, stockString(xml, 'home_uninstall'));
    assert.equal(copy[language].ungroup, stockString(xml, 'home_ungroup'));
    assert.equal(copy[language].openFailed('Maps'), stockString(xml, 'home_web_app_open_failed').replace('%1$s', 'Maps'));
  }
});

test('the long-press menu and an opened folder are the stock sizes, placed by the stock rule', () => {
  const editing = kotlin('ui/LauncherEditing.kt'), overlays = kotlin('ui/LauncherOverlays.kt'), components = kotlin('design/Components.kt'), tokens = kotlin('design/Tokens.kt');
  assert.match(editing, /val shape = RoundedCornerShape\(26\.dp\)/);
  assert.match(editing, /Column\(Modifier\.padding\(vertical = 6\.dp\)\)/);
  assert.match(editing, /Row\(Modifier\.fillMaxWidth\(\)\.heightIn\(min = 52\.dp\)/);
  assert.match(editing, /\.padding\(horizontal = 20\.dp, vertical = 12\.dp\), verticalAlignment = Alignment\.CenterVertically\)/);
  assert.match(editing, /Spacer\(Modifier\.width\(16\.dp\)\)\n {8}BasicText\(action\.title, Modifier\.weight\(1f\), style = TakuTheme\.type\.bodyLg\.copy\(color = ink\)\)/);
  assert.match(editing, /val top = with\(density\) \{ WindowInsets\.statusBars\.getTop\(this\) \} \+ with\(density\) \{ 12\.dp\.roundToPx\(\) \}/);
  assert.match(editing, /val bottom = with\(density\) \{ WindowInsets\.navigationBars\.getBottom\(this\) \} \+ with\(density\) \{ 16\.dp\.roundToPx\(\) \}/);
  assert.match(editing, /val margin = 16\.dp\.roundToPx\(\); val gap = 10\.dp\.roundToPx\(\)\n {4}val width = minOf\(280\.dp\.roundToPx\(\), constraints\.maxWidth - margin \* 2\)/);
  assert.deepEqual(MENU, {width: 280, margin: 16, gap: 10, radius: 26, padding: 6, row: 52, statusGap: 12, navGap: 16});
  assert.equal(menuHeight(2), 116);
  assert.match(parts, /menuRow: \{flexDirection: 'row', alignItems: 'center', minHeight: MENU\.row, paddingHorizontal: 20, paddingVertical: 12\}/);
  assert.match(parts, /menuTitle: \{\.\.\.type\.bodyLg, flex: 1, marginLeft: 16\}/);

  // A Pixel 9 page: 411.43 × 923.43 dp, a 66 dp status bar, a 24 dp navigation bar.
  const page = {width: 1080 / 2.625, height: 2424 / 2.625}, bars = {top: 66, bottom: 24};
  const cell = (column, top) => ({x: 16 + column * (82.857 + 16), y: top, width: 82.857, height: 80});
  // Under the icon, centred on it.
  const under = placeMenu(cell(1, 174), page, bars, 2);
  assert.deepEqual(under, {left: cell(1, 174).x + 82.857 / 2 - 140, top: 174 + 80 + 10, width: 280});
  // An icon at the left edge: the menu stops 16 dp from the side.
  assert.equal(placeMenu(cell(0, 174), page, bars, 2).left, 16);
  assert.ok(Math.abs(placeMenu(cell(3, 174), page, bars, 2).left - (page.width - 280 - 16)) < 1e-9);
  // No room under it above the navigation bar: over the icon instead.
  const low = cell(2, 780);
  assert.equal(placeMenu(low, page, bars, 2).top, 780 - 10 - 116);
  // The last place it still fits under: its bottom edge 16 dp above the navigation bar.
  const fits = page.height - 24 - 16 - 116 - 10 - 80;
  assert.equal(placeMenu(cell(2, fits), page, bars, 2).top, fits + 90);
  assert.equal(placeMenu(cell(2, fits + 1), page, bars, 2).top, fits + 1 - 126);
  // A long press on empty space hangs the menu from that point; near the top it stays under the status bar.
  assert.deepEqual(placeMenu({x: 200, y: 400, width: 0, height: 0}, page, bars, 1), {left: 60, top: 410, width: 280});
  assert.equal(placeMenu({x: 200, y: 20, width: 0, height: 0}, page, bars, 1).top, 66 + 12);
  // A page narrower than the menu: 16 dp from both sides.
  assert.deepEqual(placeMenu({x: 0, y: 100, width: 60, height: 80}, {width: 300, height: 700}, {top: 24, bottom: 0}, 2), {left: 16, top: 190, width: 268});
  // The dimming leaves the pressed icon's plate clear: the page's outline, then the oval over the plate.
  assert.equal(dimPath({width: 412, height: 924}, {x: 100, y: 200, width: 60, height: 60}), 'M0 0H412V924H0Z M100 230a30 30 0 1 0 60 0a30 30 0 1 0 -60 0Z');
  assert.match(editing, /val clearIcon = remember\(target\.iconBounds\) \{ Path\(\)\.apply \{ addOval\(target\.iconBounds\) \} \}/);
  assert.match(editing, /val tint = TakuTheme\.colors\.scrimLight/);

  // An opened folder: the stock dialog card and its four-to-a-row cells.
  assert.match(components, /\.padding\(horizontal = TakuSpacing\.xl\)\n {8}\.fillMaxWidth\(\)/);
  assert.match(components, /\.clip\(RoundedCornerShape\(TakuRadius\.dialog\)\)/);
  assert.match(components, /verticalArrangement = Arrangement\.spacedBy\(TakuSpacing\.lg\),\n {6}content = content,/);
  assert.match(components, /\.clickable\(remember \{ MutableInteractionSource\(\) \}, indication = null\) \{\}\n {8}\.padding\(20\.dp\),/);
  assert.match(tokens, /val xl: Dp = 24\.dp/);
  assert.match(tokens, /val md: Dp = 12\.dp/);
  assert.match(tokens, /val dialog: Dp = 32\.dp/);
  assert.match(overlays, /val gap = TakuSpacing\.md\n {6}val plate = minOf\(64\.dp, \(maxWidth - gap \* 3\) \/ 4 - 12\.dp\)/);
  assert.match(overlays, /style = TakuTheme\.type\.headingXl\.copy\(color = TakuTheme\.colors\.textPrimary, textAlign = TextAlign\.Center\), maxLines = 1,/);
  assert.deepEqual(SHEET, {margin: 24, padding: 20, spacing: 16, radius: 32, gap: 12, columns: 4, plateMax: 64, labelRoom: 12});
  const sheet = sheetMetrics(page.width);
  assert.ok(Math.abs(sheet.plate - 59.857) < 0.001 && Math.abs(sheet.cell - 71.857) < 0.001);
  assert.ok(Math.abs(sheet.cell * 4 + 12 * 3 - (page.width - 48 - 40)) < 1e-9, 'four cells and three gaps fill the card');
  assert.equal(sheetMetrics(900).plate, 64);
});

// ---- The desktop's order and its layout document -------------------------------------------------------

/** What Home lists on a Taku phone, by name. */
const PHONE = [
  app('com.eg.alipay', 'Alipay'), app('com.autonavi.minimap', 'Amap'), app('org.lineageos.audiofx', 'AudioFX'), app('org.lineageos.jelly', 'Browser'),
  app('com.android.calculator2', 'Calculator'), app('org.lineageos.etar', 'Calendar'), app('org.lineageos.aperture', 'Camera'), app('com.ct.client', 'China Telecom'),
  app('com.android.deskclock', 'Clock'), app('com.android.contacts', 'Contacts'), app('com.android.documentsui', 'Files'), app('org.lineageos.glimpse', 'Gallery'),
  app('com.android.messaging', 'Messaging'), app('com.android.dialer', 'Phone'), app('org.agentos.memory', 'Taku Memory'),
  app('org.agentos.proactivity', 'Taku Proactivity'), app('org.agentos.surfaces', 'Taku Surfaces'),
];

test('a live upgrade removes only the system conversation and keeps Live Lab and custom folders', () => {
  const home = 'org.agentos.agent';
  const agent = app(home, 'Agent', home + '.MainActivity');
  const lab = app(home, 'Live Lab', home + '.bridge.livelab.LiveLabActivity');
  const memory = app('org.agentos.memory', 'M');
  const surfaces = app('org.agentos.surfaces', 'S');
  const apps = [agent, lab, memory, surfaces];
  const clean = arrange(apps, emptyLayout());
  assert.deepEqual(labels(clean.slots), ['Live Lab', '[Taku: M, S]']);
  const previous = arrange([memory, surfaces], emptyLayout()).layout;
  previous.order.unshift(appKey(agent));
  previous.folders[TAKU_FOLDER.id].apps.push(appKey(lab));
  const upgraded = arrange(apps, previous);
  assert.deepEqual(labels(upgraded.slots), ['[Taku: M, S]', 'Live Lab']);
  assert.ok(sameArrangement(upgraded.layout, arrange(apps.slice(1), upgraded.layout).layout));
  const custom = {...emptyLayout(), order: [folderKey('mine')], folders: {mine: {name: 'My apps', apps: [appKey(lab), appKey(agent), appKey(memory)]}}};
  const restored = arrange(apps, custom);
  assert.deepEqual(labels(restored.slots), ['[My apps: Live Lab, M]', 'S']);
  assert.deepEqual(restored.layout.folders.mine.apps, [appKey(lab), appKey(memory)]);
  const other = app('org.example', 'Notes', 'org.example.MainActivity');
  assert.deepEqual(labels(arrange([app(home, 'Agent', '.MainActivity'), lab, other], emptyLayout()).slots), ['Live Lab', 'Notes']);
});

test('a first layout is the stock one: the core four, then by name, the Taku apps in one folder at the ninth slot', () => {
  const {slots, layout} = arrange(PHONE, emptyLayout());
  assert.deepEqual(labels(slots), [
    'Phone', 'Browser', 'Messaging', 'Camera',
    'Alipay', 'Amap', 'AudioFX', 'Calculator',
    '[Taku: Taku Memory, Taku Proactivity, Taku Surfaces]', 'Calendar', 'China Telecom', 'Clock',
    'Contacts', 'Files', 'Gallery',
  ]);
  assert.deepEqual(rowsOf(slots, 4).map(row => row.length), [4, 4, 4, 3]);
  assert.equal(layout.version, LAYOUT_VERSION);
  assert.deepEqual(layout.order.slice(0, 4), ['com.android.dialer', 'org.lineageos.jelly', 'com.android.messaging', 'org.lineageos.aperture'].map(key));
  assert.equal(layout.order[8], folderKey('builtin-taku'));
  assert.deepEqual(layout.folders, {'builtin-taku': {name: 'Taku', apps: ['org.agentos.memory', 'org.agentos.proactivity', 'org.agentos.surfaces'].map(key)}});
  // Which of them are glyphs: the table's packages, and the image's browser and camera.
  const glyphs = glyphRoles(PHONE);
  assert.deepEqual(Object.fromEntries(glyphs), {
    'com.android.calculator2': 'calculator', 'com.android.deskclock': 'clock', 'com.android.contacts': 'contacts', 'com.android.documentsui': 'files',
    'com.android.messaging': 'message', 'com.android.dialer': 'phone', 'org.lineageos.jelly': 'browser', 'org.lineageos.aperture': 'camera',
  });
  // Surf holds the browser role when it is installed; then Jelly is an ordinary app with its own icon.
  const withSurf = glyphRoles([...PHONE, app('org.taku.surf', 'Taku Surf')]);
  assert.equal(withSurf.get('org.taku.surf'), 'browser');
  assert.equal(withSurf.has('org.lineageos.jelly'), false);
  // A short desktop puts the folder at its end; a lone Taku app stays an app; several apps in one role keep name order.
  assert.deepEqual(labels(arrange([app('com.a', 'A'), app('org.agentos.memory', 'M'), app('org.agentos.surfaces', 'S')], emptyLayout()).slots), ['A', '[Taku: M, S]']);
  assert.deepEqual(labels(arrange([app('com.a', 'A'), app('org.agentos.memory', 'M')], emptyLayout()).slots), ['A', 'M']);
  assert.deepEqual(labels(arrange([app('com.android.chrome', 'Chrome'), app('com.z', 'Aa'), app('com.android.browser', 'Browser'), app('com.android.dialer', 'Phone')], emptyLayout()).slots),
    ['Phone', 'Chrome', 'Browser', 'Aa']);
});

test('after that the layout only follows the installed apps, as the stock pages do', () => {
  const first = arrange(PHONE, emptyLayout());
  // Nothing changed: the same slots, the same document.
  const again = arrange(PHONE, first.layout);
  assert.deepEqual(labels(again.slots), labels(first.slots));
  assert.ok(sameArrangement(again.layout, first.layout));
  // New apps join at the end, in the order Home lists them, whatever their name or role.
  const more = arrange([app('com.aaa', 'Aardvark'), ...PHONE, app('com.android.chrome', 'Chrome')], first.layout);
  assert.deepEqual(labels(more.slots).slice(-2), ['Aardvark', 'Chrome']);
  assert.deepEqual(labels(more.slots).slice(0, 15), labels(first.slots));
  assert.ok(!sameArrangement(more.layout, first.layout));
  // An uninstalled app leaves and the rest close up; a folder left with one app becomes that app, in place.
  const fewer = arrange(PHONE.filter(a => !['Amap', 'Taku Memory', 'Taku Surfaces'].includes(a.label)), first.layout);
  assert.deepEqual(labels(fewer.slots).slice(4, 9), ['Alipay', 'AudioFX', 'Calculator', 'Taku Proactivity', 'Calendar']);
  assert.deepEqual(fewer.layout.folders, {});
  assert.equal(fewer.layout.order[7], key('org.agentos.proactivity'));
  // A folder left empty goes; its apps coming back later are new apps.
  const none = arrange(PHONE.filter(a => !a.label.startsWith('Taku')), first.layout);
  assert.ok(!labels(none.slots).some(label => label.includes('Taku')));
  assert.deepEqual(labels(arrange(PHONE, none.layout).slots).slice(-3), ['Taku Memory', 'Taku Proactivity', 'Taku Surfaces']);
  // No apps (Home still listing, or a failed call): nothing to show, and the document is not touched.
  const empty = arrange([], first.layout);
  assert.deepEqual(empty.slots, []);
  assert.equal(empty.layout, first.layout);
  // Ungrouping puts the folder's apps where it was.
  const flat = ungroup(first.layout, 'builtin-taku');
  assert.deepEqual(flat.order.slice(8, 12), [...['org.agentos.memory', 'org.agentos.proactivity', 'org.agentos.surfaces'].map(key), key('org.lineageos.etar')]);
  assert.deepEqual(flat.folders, {});
  assert.deepEqual(labels(arrange(PHONE, flat).slots).slice(8, 11), ['Taku Memory', 'Taku Proactivity', 'Taku Surfaces']);
  assert.equal(ungroup(first.layout, 'nope'), first.layout);
});

test('the layout document is read tolerantly, keeps what a later desktop adds, and a version 1 document starts over', () => {
  assert.deepEqual(normalizeLayout('junk'), {version: 2, order: [], folders: {}});
  assert.deepEqual(normalizeLayout(null), emptyLayout());
  // Version 1 was the 2D / 3D desktop's: name order, a dock, a deck focus. None of it carries over.
  const old = normalizeLayout({version: 1, mode: '3d', order: ['com.eg.alipay/com.eg.alipay.Main'], dock: ['x/y'], focus: 'x/y'});
  assert.deepEqual(old, emptyLayout());
  assert.deepEqual(labels(arrange(PHONE, old).slots).slice(0, 4), ['Phone', 'Browser', 'Messaging', 'Camera']);
  const read = normalizeLayout({
    version: 2, order: ['a/a.Main', 7, 'a/a.Main', '', 'folder:f'], later: {keep: true},
    folders: {f: {name: '  Work ', apps: ['b/b.Main', 'b/b.Main', 3]}, g: 'nope', h: {apps: 'nope'}},
  });
  assert.deepEqual(read.order, ['a/a.Main', 'folder:f'], 'strings only, no repeats');
  assert.deepEqual(read.folders, {f: {name: 'Work', apps: ['b/b.Main']}, h: {name: 'Apps', apps: []}});
  assert.deepEqual(read.later, {keep: true});
  // Arranging keeps the extra field, places an app once (the folder's copy loses to the desktop's), and drops the empty folder.
  const {slots, layout} = arrange([app('a'), app('b'), app('c')], {...read, folders: {...read.folders, f: {name: 'Work', apps: ['a/a.Main', 'b/b.Main', 'c/c.Main']}}});
  assert.deepEqual(labels(slots), ['a', '[Work: b, c]']);
  assert.deepEqual(layout.later, {keep: true});
  assert.deepEqual(Object.keys(layout.folders), ['f']);
});

// ---- The page itself -----------------------------------------------------------------------------------

test('LiveHomeRoot: registered, reports both first frames once the apps and their icons are drawn, and falls back by itself', () => {
  assert.match(index, /AppRegistry\.registerComponent\('LiveHomeRoot', \(\) => LiveHomeRoot\);/);
  assert.match(bridgeSource, /requireOptionalNativeModule<HomeBridgeNative>\('TakuHomeBridge'\)/);
  const body = root.slice(root.indexOf('export default function LiveHomeRoot('));
  assert.match(body, /^export default function LiveHomeRoot\([^)]*\) \{\n {2}useHotBundleFirstFrame\(\);/);
  // Ready means the apps are in, the page is laid out and the icons have drawn (or half a second has passed).
  assert.match(root, /const loaded = desk !== null && size !== null;/);
  assert.match(root, /if \(apps\.length === 0\) return 0;\n[^\n]*\n {4}setDesk\(/, 'an empty answer never replaces the desktop, so Home keeps its cover until there are apps');
  assert.match(root, /if \(!loaded \|\| drawn\) return;\n {4}const timer = setTimeout\(\(\) => setDrawn\(true\), ICON_WAIT_MS\);/);
  assert.match(root, /if \(!loaded \|\| !drawn\) return;\n {4}const frame = requestAnimationFrame\(\(\) => bridge\.reportReady\(\)\);/);
  assert.equal(root.match(/bridge\.reportReady\(/g).length, 1, 'reported from one place');
  assert.match(parts, /onLoadEnd=\{onSettled\}/);
  assert.match(parts, /if \(state\.settled >= expected && !state\.told\) \{ state\.told = true; onDrawn\(\); \}/);
  // A render error hands the page back at once.
  assert.match(root, /static getDerivedStateFromError\(\)/);
  assert.match(root, /this\.props\.bridge\.requestNativeFallback\('render-error'\)/);
  assert.match(root, /const desktop = <LiveHomeDesktop \{\.\.\.props\} bridge=\{home\} language=\{language\}\/>;\n {2}return <LiveHomeBoundary bridge=\{home\}>\n {4}\{desktopOnly\(SUBPAGES\) \? desktop : /);
  // The root stays see-through: Home's wallpaper is behind the pager.
  assert.match(root, /root: \{flex: 1, backgroundColor: 'transparent'\}/);
});

test('every bridge call is wired: list, layout, package changes, launch, app info, uninstall', () => {
  assert.match(root, /await Promise\.all\(\[bridge\.listApps\(\), first \? bridge\.getLayout\(\) : Promise\.resolve\(null\)\]\)/);
  assert.match(root, /if \(!sameArrangement\(arranged\.layout, before\)\) void bridge\.saveLayout\(arranged\.layout\);/);
  assert.match(root, /const subscription = bridge\.onPackagesChanged\(\(\) => \{ void load\(\)\.catch\(\(\) => \{\}\); \}\);/);
  assert.match(root, /await bridge\.launchApp\(app\.packageName, app\.activityName\)/);
  assert.match(root, /if \(!result\.ok\) notice\(text\.openFailed\(app\.label\)\);/);
  assert.match(root, /await bridge\.openAppInfo\(app\.packageName\)/);
  assert.match(root, /await bridge\.requestUninstall\(app\.packageName\)/);
  // A system app is refused by Home: the page says why, and that app's menu stops offering it.
  assert.match(root, /if \(result\.error === 'SYSTEM_APP'\) \{\n {6}setSystemApps\(current => new Set\(current\)\.add\(app\.packageName\)\);\n {6}notice\(text\.systemApp\(app\.label\)\);/);
  assert.match(root, /return systemApps\.has\(app\.packageName\) \? \[info\] : \[info, \{key: 'uninstall'/);
  // Ungrouping a folder is saved.
  assert.match(root, /const arranged = arrange\(desk\.apps, ungroup\(current, id\)\);\n {4}saved\.current = arranged\.layout;\n {4}setDesk\(\{\.\.\.desk, slots: arranged\.slots\}\);\n {4}void bridge\.saveLayout\(arranged\.layout\);/);
});

test('the base build ships no personal layout, and only an owned desktop can replace the main page', () => {
  assert.match(read('desktopProgram.ts'), /personalProgram: HomeProgram \| null = null/);
  assert.match(root, /personalProgram && ownsDesktop\(personalProgram\.revision\)/);
  const selected = root.indexOf('if (personalProgram');
  assert.ok(selected > root.indexOf('if (props.onboardId)') && selected > root.indexOf('if (props.calendar)'));
  assert.ok(selected < root.indexOf('const desktop = <LiveHomeDesktop'));
});

test('the page adds nothing to the stock desktop: no header, clock, search, dock, mode switch or edge fade', () => {
  // subpages/ holds the boards an agent adds beside the icon page (empty registry as shipped: subpages.test.mjs).
  const personalHost = ['PersonalDesktop.tsx', 'desktopContract.ts', 'desktopProgram.ts', 'desktopShortcuts.test.mjs', 'personalDesktop.test.mjs'];
  assert.deepEqual(readdirSync(here).sort(), [
    ...PAGE_FILES, ...personalHost, 'livehome.test.mjs', 'shots', 'subpages', 'subpages.test.mjs',
  ].sort());
  for (const file of PAGE_FILES) {
    const source = read(file);
    assert.doesNotMatch(source, /Orbit|Masthead|ControlCapsule|SearchField|TextInput|EdgeBlur|PanResponder|useClock|clockText/, `${file}: nothing but the desktop`);
    assert.doesNotMatch(source, /\b[23]d\b|'2D'|'3D'/i, `${file}: one desktop, no modes`);
    assert.doesNotMatch(source, /\bdock\b/i, `${file}: the stock desktop has no dock`);
    assert.doesNotMatch(source, /textShadow|LinearGradient|linear-gradient|maskImage/, `${file}: no glow, gradient or fade over the wallpaper`);
  }
  // The grid is the only thing on the page; what floats over it exists only while it is open.
  const view = root.slice(root.indexOf('return <View ref={rootRef}'), root.indexOf('/**\n * A render error'));
  assert.deepEqual([...view.matchAll(/<([A-Z]\w+)/g)].map(m => m[1]), ['View', 'DesktopGrid', 'FolderSheet', 'LauncherMenu']);
  assert.match(view, /\{desk && size && folder \? <FolderSheet /);
  assert.match(view, /\{liveMenu && size \? <LauncherMenu /);
  // The way back to the native desktop is one row of the menu a long press on empty space opens, nowhere else.
  assert.equal(root.match(/requestNativeFallback\('user_button'\)/g).length, 1);
  assert.match(root, /if \(liveMenu\.kind === 'page'\) return \[\{key: 'native', title: text\.useNative, glyph: 'layout', run: \(\) => \{ setMenu\(null\); bridge\.requestNativeFallback\('user_button'\); \}\}\];/);
  assert.match(parts, /onLongPress=\{event => onPageMenu\(\{x: event\.nativeEvent\.pageX, y: event\.nativeEvent\.pageY\}\)\}/);
  assert.doesNotMatch(parts, /requestNativeFallback|useNative\b/);
  // Icons do not move under the finger, and the page scrolls as one page from 1 dp above Home's top inset.
  assert.doesNotMatch(parts, /scale: (?!appear)/, 'no press animation on icons');
  assert.match(root, /top=\{topInset - PAGE\.gridLift\} bottom=\{bottomInset\}/);
  assert.match(parts, /style=\{\[styles\.page, \{paddingTop: top, paddingBottom: bottom, paddingHorizontal: metrics\.side, rowGap: metrics\.gap\}\]\}/);
  assert.match(parts, /<Text numberOfLines=\{1\} style=\{\[styles\.label, \{width\}\]\}>\{label\}<\/Text>/);
  assert.match(parts, /label: \{\.\.\.type\.bodySm, height: ICON\.labelHeight, marginTop: ICON\.labelGap, color: tone\.textSecondary, textAlign: 'center'\}/);
  assert.match(parts, /plate: \{alignItems: 'center', justifyContent: 'center', overflow: 'hidden', backgroundColor: tone\.plate\}/);
  assert.match(parts, /rim: \{borderWidth: 1, borderColor: tone\.rim\}/);
});

test('plain React Native on the native driver: nothing that needs a native rebuild or a new dependency', () => {
  const dependencies = Object.keys(JSON.parse(readFileSync(join(here, '..', '..', 'package.json'), 'utf8')).dependencies);
  for (const file of PAGE_FILES) {
    const source = read(file);
    for (const [, from] of source.matchAll(/from '([^'.][^']*)'/g)) {
      assert.ok(['react', 'react-native', 'expo', 'expo-localization', 'expo-haptics', 'react-native-svg'].includes(from), `${file}: ${from}`);
      assert.ok(dependencies.includes(from), `${file}: ${from} is already in the app`);
    }
    assert.doesNotMatch(source, /useNativeDriver: false/, `${file}: every animation runs on the native driver`);
  }
  const animations = [...parts.matchAll(/Animated\.(spring|timing|decay)\(/g)].length;
  assert.equal(animations, 2);
  assert.equal([...parts.matchAll(/useNativeDriver: true/g)].length, animations, 'each one says so');
  assert.doesNotMatch(root, /Animated\./);
});

test('the live desktop never imports expo-router (it runs as its own surface, like the -1 page), and the app never imports the shot', () => {
  for (const file of PAGE_FILES) assert.doesNotMatch(read(file), /from 'expo-router'/, file);
  for (const file of PAGE_FILES) assert.doesNotMatch(read(file), /shots\//, `${file} does not reach the off-device shot`);
  assert.doesNotMatch(index, /livehome\/shots/);
});
