/**
 * `LiveHomeRoot`: the React main desktop page Taku Home hosts when the live desktop is switched on
 * (`files/live_home_surface`, LiveHomeHost.kt), on the stable `home` contract (./HomeBridge).
 *
 * As shipped it is the stock desktop over again: the same four-column grid of the same plates and
 * labels on Home's wallpaper, the same long-press menus, and nothing of its own added round them.
 * What is live about it is where it runs: this folder is in the hot bundle, so when the user asks an
 * agent to change the desktop, the agent edits this code and a hot cut shows it.
 *
 * Subpages: an agent can add whole boards beside the icon page (./subpages/), reached with one swipe; the icon page
 * itself stays exactly the stock one, and each board fails on its own (LiveSubpagePager's SubpageBoundary).
 *
 * Streaming Live UI: while an agent's reply streams live-UI blocks, each block that closes is hot-cut onto the streaming
 * board (./streamBlocks/), the first page right of the icons; across those cuts the desktop reopens on the board, where
 * seen blocks stay put and new ones spring in. Before the first block lands, a small breathing pill says so.
 *
 * Safety: Home keeps its native desktop on top until `home.reportReady()` (the first frame that shows
 * the apps with their icons drawn); a long press on empty space offers the way back to the native
 * desktop; and a render error goes back by itself instead of taking down the React runtime the -1
 * page, feed cards and panels share.
 */
import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {AppState, Platform, StyleSheet, ToastAndroid, View, type LayoutChangeEvent} from 'react-native';
import {useLocales} from 'expo-localization';
import {languageFor, type Language} from '../i18n';
import {useHotBundleFirstFrame} from '../native/hotBundle';
import {appKey, home, type HomeApp, type HomeBridge} from './HomeBridge';
import {PAGE, arrange, glyphRoles, normalizeLayout, sameArrangement, ungroup, type LiveHomeLayout, type Rect, type Slot} from './liveHomeGrid';
import {DesktopGrid, FolderSheet, LauncherMenu, type MenuAction, type PressedIcon} from './LiveHomeParts';
import {copy} from './liveHomeTheme';
import {themeFor} from '../liveshell/designTokens';
import {liveSubpages} from './subpages/registry';
import {arrangeSubpages, desktopOnly} from './subpages/subpageModel';
import {LiveSubpagePager} from './subpages/LiveSubpagePager';
import type {LiveSubpageProps} from './subpages/subpageModel';
import {streamBlocks} from './streamBlocks/registry';
import {STREAM_PAGE_ID, arrangeStreamBlocks, openingPage, parseStatus, readMemory, withStreamBoard, writeMemory, STREAM_TOPIC} from './streamBlocks/streamModel';
import {StreamingBlocksHost, StreamingPrelude, streamBoardTitle} from './streamBlocks/StreamingBlocksHost';
import {hotCutState} from '../native/hotCutInstall';
import {liveData} from '../liveshell/useLiveData';

/** The stock desktop sits on a light wallpaper (liveHomeTheme.ts): dark status bar icons. */
const DESKTOP_THEME = themeFor('warm');

/** The blocks streamed onto the board (./streamBlocks/registry.ts, written by the broker). Empty as shipped. */
const STREAM = arrangeStreamBlocks(streamBlocks);
if (STREAM.skipped.length > 0) console.warn('LiveHomeRoot: streamed blocks skipped', STREAM.skipped);

function StreamBoard(props: LiveSubpageProps) {
  return <StreamingBlocksHost {...props} blocks={STREAM.blocks}/>;
}

/**
 * The live subpages an agent registered beside the icon page (./subpages/registry.ts), with the streaming board first
 * on the right when it has blocks. Both empty as shipped: then the desktop renders alone, the very tree it always was,
 * and nothing of the pager exists.
 */
const SUBPAGES = arrangeSubpages(withStreamBoard(liveSubpages, STREAM.blocks.length > 0
  ? {id: STREAM_PAGE_ID, title: streamBoardTitle('zh'), placement: 'after', component: StreamBoard} : null));

/** Remembers the page the user settled on, so the next hot cut reopens it (only the board is ever reopened). */
function rememberPage(key: string): void {
  writeMemory(hotCutState, {...readMemory(hotCutState), page: key});
}

/** Initial props of the `LiveHomeRoot` surface (LiveHomeHost.create), in dp. */
export interface LiveHomeProps {
  topInset?: number;
  bottomInset?: number;
}

/** How often, and how long apart, an empty app list is asked for again. */
const EMPTY_RETRIES = 3;
const EMPTY_RETRY_MS = 2000;
/** The longest the first frame waits for the icons to draw before it shows the page as it is, ms. */
const ICON_WAIT_MS = 500;

type ViewRef = React.ComponentRef<typeof View>;

/** The desktop on screen: the apps Home lists, where each one sits, and which are drawn as glyphs. */
interface Desk {apps: HomeApp[]; slots: Slot[]; glyphs: Map<string, string>}

/** An open long-press menu: an app's, a folder's, or the page's own (a long press on empty space). */
type Menu =
  | {kind: 'app'; app: HomeApp; anchor: Rect; lit: Rect}
  | {kind: 'folder'; id: string; anchor: Rect; lit: Rect}
  | {kind: 'page'; anchor: Rect};

const shown = (app: HomeApp): string => `${appKey(app)}\t${app.label}\t${app.iconUri ?? ''}`;
/** What the slots look like: the same string means nothing on screen would change. */
const picture = (slots: readonly Slot[]): string =>
  slots.map(slot => (slot.kind === 'app' ? shown(slot.app) : `${slot.key}\t${slot.name}\t${slot.apps.map(shown).join('\t')}`)).join('\n');

/** A short system toast, like the stock desktop's own notices. */
function notice(message: string): void {
  if (Platform.OS === 'android') ToastAndroid.show(message, ToastAndroid.SHORT);
}

export default function LiveHomeRoot(props: LiveHomeProps) {
  useHotBundleFirstFrame();
  const language = languageFor(useLocales()[0]?.languageTag);
  // Once per mount (= once per hot cut): reopen the streaming board while a reply is building it.
  const [opening] = useState(() => openingPage(SUBPAGES, STREAM.blocks, readMemory(hotCutState), parseStatus(liveData.get(STREAM_TOPIC))));
  const desktop = <LiveHomeDesktop {...props} bridge={home} language={language}/>;
  return <LiveHomeBoundary bridge={home}>
    {desktopOnly(SUBPAGES) ? desktop : <LiveSubpagePager order={SUBPAGES} desktop={desktop} {...props} language={language}
      initialIndex={opening} onPageChange={rememberPage}/>}
    {STREAM.blocks.length === 0 ? <StreamingPrelude topInset={props.topInset ?? 65} language={language}/> : null}
  </LiveHomeBoundary>;
}

export function LiveHomeDesktop({topInset = 65, bottomInset = 150, bridge, language}: LiveHomeProps & {bridge: HomeBridge; language: Language}) {
  const text = copy[language];
  const [size, setSize] = useState<{width: number; height: number} | null>(null);
  const [desk, setDesk] = useState<Desk | null>(null);
  const saved = useRef<LiveHomeLayout | null>(null);
  const [drawn, setDrawn] = useState(false);
  const [menu, setMenu] = useState<Menu | null>(null);
  const [openFolder, setOpenFolder] = useState<string | null>(null);
  const [systemApps, setSystemApps] = useState<ReadonlySet<string>>(() => new Set());
  const rootRef = useRef<ViewRef>(null);

  const load = useCallback(async () => {
    const first = saved.current === null;
    const [apps, stored] = await Promise.all([bridge.listApps(), first ? bridge.getLayout() : Promise.resolve(null)]);
    // A change made while the list was loading (an ungrouped folder) wins over what was read from disk.
    const before = saved.current ?? normalizeLayout(stored);
    const arranged = arrange(apps, before);
    saved.current = arranged.layout;
    // The bridge answers [] when it fails or Home is still listing: the desktop on screen stays as it is.
    if (apps.length === 0) return 0;
    // The same picture again (an update that changed nothing shown) keeps the same slots, so nothing re-lays out.
    setDesk(current => (current && picture(current.slots) === picture(arranged.slots) ? current : {apps, slots: arranged.slots, glyphs: glyphRoles(apps)}));
    if (!sameArrangement(arranged.layout, before)) void bridge.saveLayout(arranged.layout);
    return apps.length;
  }, [bridge]);

  useEffect(() => {
    let alive = true;
    let retry: ReturnType<typeof setTimeout> | null = null;
    // An empty answer is asked again a few times: right after boot Home's catalog can still be listing.
    // Until there are apps Home's native desktop stays on top, and its watchdog decides if they never come.
    const start = (triesLeft: number) => {
      load().then(count => {
        if (alive && count === 0 && triesLeft > 0) retry = setTimeout(() => start(triesLeft - 1), EMPTY_RETRY_MS);
      }).catch(() => {});
    };
    start(EMPTY_RETRIES);
    const subscription = bridge.onPackagesChanged(() => { void load().catch(() => {}); });
    return () => { alive = false; if (retry) clearTimeout(retry); subscription.remove(); };
  }, [bridge, load]);

  // The first frame that shows the apps, icons drawn, tells Home to lift its native cover (and settles
  // the breaker). Not the first render: bare plates would flash where the native desktop was.
  const loaded = desk !== null && size !== null;
  const onDrawn = useCallback(() => setDrawn(true), []);
  useEffect(() => {
    if (!loaded || drawn) return;
    const timer = setTimeout(() => setDrawn(true), ICON_WAIT_MS);
    return () => clearTimeout(timer);
  }, [loaded, drawn]);
  useEffect(() => {
    if (!loaded || !drawn) return;
    const frame = requestAnimationFrame(() => bridge.reportReady());
    return () => cancelAnimationFrame(frame);
  }, [bridge, loaded, drawn]);
  // The status bar icons follow this desktop's background (the stock desktop is light: dark icons). A rewrite with
  // a black desktop passes `themeFor('black').statusBar` here (src/liveshell/designTokens.ts).
  useEffect(() => { void bridge.setStatusBarStyle(DESKTOP_THEME.statusBar); }, [bridge]);

  // Leaving Home closes what is open, as a Home press does on the stock desktop.
  useEffect(() => {
    const subscription = AppState.addEventListener('change', state => {
      if (state !== 'active') { setMenu(null); setOpenFolder(null); }
    });
    return () => subscription.remove();
  }, []);

  const launch = useCallback(async (app: HomeApp) => {
    const result = await bridge.launchApp(app.packageName, app.activityName);
    if (!result.ok) notice(text.openFailed(app.label));
  }, [bridge, text]);

  /** Icons report where they are in the window; menus are placed in this page's own coordinates. */
  const inPage = useCallback((then: (toPage: (rect: Rect) => Rect) => void) => {
    rootRef.current?.measureInWindow((x, y) => then(rect => ({...rect, x: rect.x - x, y: rect.y - y})));
  }, []);
  const openAppMenu = useCallback((app: HomeApp, at: PressedIcon) => {
    inPage(toPage => setMenu({kind: 'app', app, anchor: toPage(at.cell), lit: toPage(at.plate)}));
  }, [inPage]);
  const openFolderMenu = useCallback((id: string, at: PressedIcon) => {
    inPage(toPage => setMenu({kind: 'folder', id, anchor: toPage(at.cell), lit: toPage(at.plate)}));
  }, [inPage]);
  const openPageMenu = useCallback((at: {x: number; y: number}) => setMenu({kind: 'page', anchor: {x: at.x, y: at.y, width: 0, height: 0}}), []);

  const appInfo = useCallback(async (app: HomeApp) => {
    setMenu(null);
    const result = await bridge.openAppInfo(app.packageName);
    if (!result.ok) notice(text.openFailed(text.appInfo));
  }, [bridge, text]);

  const uninstall = useCallback(async (app: HomeApp) => {
    setMenu(null);
    // Home asks the system to confirm. A system app is refused before that, and its menu stops offering it.
    const result = await bridge.requestUninstall(app.packageName);
    if (result.ok) return;
    if (result.error === 'SYSTEM_APP') {
      setSystemApps(current => new Set(current).add(app.packageName));
      notice(text.systemApp(app.label));
    } else notice(text.uninstallFailed(app.label));
  }, [bridge, text]);

  const ungroupFolder = useCallback((id: string) => {
    setMenu(null);
    const current = saved.current;
    if (!current || !desk) return;
    const arranged = arrange(desk.apps, ungroup(current, id));
    saved.current = arranged.layout;
    setDesk({...desk, slots: arranged.slots});
    void bridge.saveLayout(arranged.layout);
  }, [bridge, desk]);

  const onLayout = useCallback((event: LayoutChangeEvent) => {
    const {width, height} = event.nativeEvent.layout;
    setSize(current => (current && current.width === width && current.height === height ? current : {width, height}));
  }, []);

  // A menu does not outlive what it belongs to (uninstalled from the system dialog, or by something else).
  const liveMenu = useMemo(() => {
    if (!menu || !desk) return null;
    if (menu.kind === 'app') return desk.apps.some(app => appKey(app) === appKey(menu.app)) ? menu : null;
    if (menu.kind === 'folder') return desk.slots.some(slot => slot.kind === 'folder' && slot.id === menu.id) ? menu : null;
    return menu;
  }, [menu, desk]);
  const actions = useMemo<MenuAction[]>(() => {
    if (!liveMenu) return [];
    if (liveMenu.kind === 'folder') return [{key: 'ungroup', title: text.ungroup, glyph: 'remove', destructive: true, run: () => ungroupFolder(liveMenu.id)}];
    // The one thing here the stock menu does not have: the way back to it, kept out of sight until asked for.
    if (liveMenu.kind === 'page') return [{key: 'native', title: text.useNative, glyph: 'layout', run: () => { setMenu(null); bridge.requestNativeFallback('user_button'); }}];
    const app = liveMenu.app;
    const info: MenuAction = {key: 'info', title: text.appInfo, glyph: 'info', run: () => { void appInfo(app); }};
    return systemApps.has(app.packageName) ? [info] : [info, {key: 'uninstall', title: text.uninstall, glyph: 'remove', destructive: true, run: () => { void uninstall(app); }}];
  }, [liveMenu, text, systemApps, bridge, appInfo, uninstall, ungroupFolder]);
  const folder = useMemo(() => {
    const slot = openFolder && desk ? desk.slots.find(item => item.kind === 'folder' && item.id === openFolder) : null;
    return slot && slot.kind === 'folder' ? slot : null;
  }, [openFolder, desk]);
  // The status and navigation bar heights, read back from the insets Home hands the page.
  const bars = useMemo(() => ({top: topInset - PAGE.statusPad, bottom: bottomInset - PAGE.entryStrip}), [topInset, bottomInset]);

  return <View ref={rootRef} collapsable={false} style={styles.root} onLayout={onLayout}>
    {desk && size ? <DesktopGrid slots={desk.slots} glyphs={desk.glyphs} width={size.width} height={size.height} top={topInset - PAGE.gridLift} bottom={bottomInset}
      onLaunch={launch} onAppMenu={openAppMenu} onOpenFolder={setOpenFolder} onFolderMenu={openFolderMenu} onPageMenu={openPageMenu} onDrawn={onDrawn}/> : null}
    {desk && size && folder ? <FolderSheet key={folder.id} name={folder.name} apps={folder.apps} glyphs={desk.glyphs} pageWidth={size.width}
      title={text.folder(folder.name)} closeLabel={text.close} onLaunch={launch} onAppMenu={openAppMenu} onClose={() => setOpenFolder(null)}/> : null}
    {liveMenu && size ? <LauncherMenu anchor={liveMenu.anchor} lit={liveMenu.kind === 'page' ? undefined : liveMenu.lit} actions={actions}
      page={size} bars={bars} closeLabel={text.close} onClose={() => setMenu(null)}/> : null}
  </View>;
}

/**
 * A render error must never reach the shared React runtime: it hands Home back to the native desktop
 * (which trips the native breaker) and renders nothing meanwhile.
 */
class LiveHomeBoundary extends React.Component<{bridge: HomeBridge; children: React.ReactNode}, {failed: boolean}> {
  state = {failed: false};

  static getDerivedStateFromError() { return {failed: true}; }

  componentDidCatch(error: unknown) {
    console.warn('LiveHomeRoot: render failed, back to the native desktop', error);
    this.props.bridge.requestNativeFallback('render-error');
  }

  render() { return this.state.failed ? null : this.props.children; }
}

const styles = StyleSheet.create({
  // See-through: Home draws the wallpaper behind the pager.
  root: {flex: 1, backgroundColor: 'transparent'},
});
