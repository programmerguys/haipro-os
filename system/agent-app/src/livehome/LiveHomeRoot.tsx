/**
 * `LiveHomeRoot`: the React main desktop page Taku Home hosts when the live desktop is switched on
 * (`files/live_home_surface`, LiveHomeHost.kt), on the stable `home` contract (./HomeBridge).
 *
 * One page, two desktops that share a masthead (clock, `2D / 3D / Native` capsule, search) and a
 * floating dock: the 2D grid (./LiveHomeGrid2D) and the 3D deck (./LiveHomeOrbit3D). The capsule
 * switches between them in one move and the choice is kept in the layout document, so a restart or a
 * hot cut comes back to the same desktop, the same dock, and the same card on the deck.
 *
 * Safety: Home keeps its native desktop on top until `home.reportReady()` (the first frame that shows
 * the apps), the capsule's Native button hands the page back to the native desktop at once, and a
 * render error does the same instead of taking down the React runtime the -1 page, feed cards and
 * panels share.
 */
import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {Animated, Keyboard, StyleSheet, View, useWindowDimensions, type LayoutChangeEvent} from 'react-native';
import {useCalendars, useLocales} from 'expo-localization';
import {languageFor, type Language} from '../i18n';
import {useHotBundleFirstFrame} from '../native/hotBundle';
import {appKey, home, type HomeApp, type HomeBridge} from './HomeBridge';
import {DOCK_MAX, arrange, dockApps, emptyLayout, normalizeLayout, toggleDock, withOrder, type Anchor, type Bounds, type LiveHomeLayout} from './liveHomeGrid';
import {GridDesktop} from './LiveHomeGrid2D';
import {buildIndex, createSorter, searchApps} from './liveHomeIndex';
import {OrbitDesktop} from './LiveHomeOrbit3D';
import {AppMenu, ControlCapsule, DOCK_HEIGHT, Dock, Masthead, SearchField, useToast, type MenuTarget, type Mode} from './LiveHomeParts';
import {copy, motion} from './liveHomeTheme';

/** Initial props of the `LiveHomeRoot` surface (LiveHomeHost.create), in dp. */
export interface LiveHomeProps {
  topInset?: number;
  bottomInset?: number;
}

/** The dock floats this far above Home's AI entry strip, dp. */
const DOCK_LIFT = 12;
/** The deck keeps this much more air above the dock than the grid does, dp. */
const DECK_GAP = 10;
/** The focused card is written to the layout document this long after the deck last came to rest, ms. */
const FOCUS_SAVE_MS = 900;

/** How often, and how long apart, an empty app list is asked for again. */
const EMPTY_RETRIES = 3;
const EMPTY_RETRY_MS = 2000;

const wallClock = () => new Date();

/** The same apps in the same order, with the same names and icons. */
const sameApps = (a: readonly HomeApp[], b: readonly HomeApp[]): boolean =>
  a.length === b.length && a.every((app, i) => appKey(app) === appKey(b[i]) && app.label === b[i].label && app.iconUri === b[i].iconUri);

export default function LiveHomeRoot(props: LiveHomeProps) {
  useHotBundleFirstFrame();
  const language = languageFor(useLocales()[0]?.languageTag);
  const hour24 = useCalendars()[0]?.uses24hourClock ?? true;
  return <LiveHomeBoundary bridge={home}>
    <LiveHomeDesktop {...props} bridge={home} language={language} hour24={hour24}/>
  </LiveHomeBoundary>;
}

export function LiveHomeDesktop({topInset = 65, bottomInset = 150, bridge, language, hour24 = true, now = wallClock}: LiveHomeProps & {
  bridge: HomeBridge; language: Language; hour24?: boolean;
  /** The clock's source; a fixed one in the gallery and in screenshots. */
  now?: () => Date;
}) {
  const text = copy[language];
  const windowSize = useWindowDimensions();
  const [size, setSize] = useState<{width: number; height: number} | null>(null);
  const width = size?.width ?? windowSize.width, height = size?.height ?? windowSize.height;
  const sorter = useMemo(() => createSorter(), []);

  const [apps, setApps] = useState<HomeApp[] | null>(null);
  const [layout, setLayout] = useState<LiveHomeLayout>(emptyLayout);
  const saved = useRef<LiveHomeLayout | null>(null);
  const [mode, setMode] = useState<Mode>('2d');
  /** While the switch animates, the desktop being left stays mounted under the one arriving. */
  const [leaving, setLeaving] = useState<Mode | null>(null);
  const [mix] = useState(() => new Animated.Value(0));
  const [query, setQuery] = useState('');
  const [menu, setMenu] = useState<MenuTarget | null>(null);
  const [systemApps, setSystemApps] = useState<ReadonlySet<string>>(() => new Set());
  const [headHeight, setHeadHeight] = useState(0);
  const origin = useRef({x: 0, y: 0});
  const rootRef = useRef<React.ComponentRef<typeof View>>(null);
  const [toast, showToast] = useToast(bottomInset + DOCK_LIFT + DOCK_HEIGHT + 14);

  // Listened to, the switch keeps its JavaScript copy current, so a re-render mid-switch commits where it really is.
  useEffect(() => {
    const id = mix.addListener(() => {});
    return () => mix.removeListener(id);
  }, [mix]);

  /** Keeps a layout change on screen and in `files/live_home_layout.json`. */
  const save = useCallback((next: LiveHomeLayout) => {
    saved.current = next;
    setLayout(next);
    void bridge.saveLayout(next);
  }, [bridge]);

  const load = useCallback(async () => {
    const first = saved.current === null;
    const [list, stored] = await Promise.all([bridge.listApps(), first ? bridge.getLayout() : Promise.resolve(saved.current)]);
    // A change made while the list was loading wins over what was read from disk.
    const current = normalizeLayout(saved.current ?? stored);
    const arranged = arrange(list, current);
    const next = withOrder(current, arranged);
    saved.current = next;
    setLayout(next);
    // The same apps again (an update that changed nothing shown) keep the same list, so nothing re-lays out or re-centres.
    setApps(current => (current && sameApps(current, arranged) ? current : arranged));
    if (first) {
      // The desktop the user left: shown from the first frame, not switched to after it. The zero-length
      // animation puts the switch on the native driver now, where everything that follows it already is.
      const at = next.mode === '3d' ? 1 : 0;
      mix.setValue(at);
      Animated.timing(mix, {toValue: at, duration: 0, useNativeDriver: true}).start();
      setMode(next.mode);
    }
    if (next.order.join('\n') !== current.order.join('\n')) void bridge.saveLayout(next);
    return arranged.length;
  }, [bridge, mix]);

  // The first frame that shows the apps tells Home to lift its native cover (and settles the breaker).
  // Not the first render: an empty desktop would flash a bare wallpaper where the native one was. The
  // desktop is drawn once the apps are in and the header has been measured, so that is what "loaded" means.
  const loaded = apps !== null && headHeight > 0;
  useEffect(() => {
    if (!loaded) return;
    const frame = requestAnimationFrame(() => bridge.reportReady());
    return () => cancelAnimationFrame(frame);
  }, [bridge, loaded]);

  useEffect(() => {
    let alive = true;
    let retry: ReturnType<typeof setTimeout> | null = null;
    // The bridge answers [] / null on failure, so this settles; a throw still shows the (empty) desktop.
    // An empty answer is asked again a few times: right after boot Home's catalog can still be listing.
    const start = (triesLeft: number) => {
      load().then(count => {
        if (alive && count === 0 && triesLeft > 0) retry = setTimeout(() => start(triesLeft - 1), EMPTY_RETRY_MS);
      }).catch(() => setApps(current => current ?? []));
    };
    start(EMPTY_RETRIES);
    const subscription = bridge.onPackagesChanged(() => { void load().catch(() => {}); });
    return () => { alive = false; if (retry) clearTimeout(retry); subscription.remove(); };
  }, [bridge, load]);

  const switchMode = useCallback((next: Mode) => {
    if (next === mode) return;
    Keyboard.dismiss();
    setMenu(null);
    setLeaving(mode);
    setMode(next);
    if (saved.current) save({...saved.current, mode: next});
    Animated.spring(mix, {toValue: next === '3d' ? 1 : 0, ...motion.mode, overshootClamping: true, useNativeDriver: true})
      .start(({finished}) => { if (finished) setLeaving(null); });
  }, [mode, mix, save]);

  const launch = useCallback(async (app: HomeApp) => {
    Keyboard.dismiss();
    const result = await bridge.launchApp(app.packageName, app.activityName);
    if (result.ok) setQuery('');
    else showToast(text.failed(app.label));
  }, [bridge, showToast, text]);

  /** Menus are placed in this page's coordinates; anchors arrive in the window's. */
  const openMenu = useCallback((target: MenuTarget) => {
    Keyboard.dismiss();
    const {x, y} = origin.current;
    const local = (rect: Anchor): Anchor => ({...rect, x: rect.x - x, y: rect.y - y});
    setMenu({app: target.app, anchor: local(target.anchor), icon: target.icon && local(target.icon)});
  }, []);

  const menuInfo = useCallback(async () => {
    const app = menu?.app;
    setMenu(null);
    if (!app) return;
    const result = await bridge.openAppInfo(app.packageName);
    if (!result.ok) showToast(text.infoFailed(app.label));
  }, [bridge, menu, showToast, text]);

  const menuDock = useCallback(() => {
    const app = menu?.app;
    setMenu(null);
    if (app && apps && saved.current) save(toggleDock(saved.current, apps, app));
  }, [apps, menu, save]);

  const menuUninstall = useCallback(async () => {
    const app = menu?.app;
    setMenu(null);
    if (!app) return;
    // Native asks the system to confirm; a system app is refused before that, and the menu remembers it.
    const result = await bridge.requestUninstall(app.packageName);
    if (result.ok) return;
    if (result.error === 'SYSTEM_APP') {
      setSystemApps(current => new Set(current).add(app.packageName));
      showToast(text.systemApp(app.label));
    } else showToast(text.uninstallFailed(app.label));
  }, [bridge, menu, showToast, text]);

  // The deck's resting card goes into the layout document a moment after it settles, not on every card passed.
  const focusTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  useEffect(() => () => { if (focusTimer.current) clearTimeout(focusTimer.current); }, []);
  const rememberFocus = useCallback((app: HomeApp) => {
    if (focusTimer.current) clearTimeout(focusTimer.current);
    focusTimer.current = setTimeout(() => {
      const current = saved.current;
      if (current && current.focus !== appKey(app)) save({...current, focus: appKey(app)});
    }, FOCUS_SAVE_MS);
  }, [save]);

  const onLayout = useCallback((event: LayoutChangeEvent) => {
    const {width: w, height: h} = event.nativeEvent.layout;
    setSize(current => (current && current.width === w && current.height === h ? current : {width: w, height: h}));
    rootRef.current?.measureInWindow((x, y) => { origin.current = {x, y}; });
  }, []);

  const all = useMemo(() => apps ?? [], [apps]);
  // A menu does not outlive its app (uninstalled from the system dialog, or by something else).
  const menuApp = menu && all.some(app => appKey(app) === appKey(menu.app)) ? menu : null;
  const shown = useMemo(() => searchApps(all, query, sorter), [all, query, sorter]);
  const index = useMemo(() => buildIndex(shown, sorter), [shown, sorter]);
  const dock = useMemo(() => dockApps(all, layout), [all, layout]);
  const emptyText = query.trim() ? text.noMatch(query.trim()) : text.empty;
  const contentTop = topInset + headHeight;
  // Menus keep clear of the masthead above and Home's AI entry strip below.
  const bounds = useMemo<Bounds>(() => ({width, height, top: contentTop, bottom: height - bottomInset}), [width, height, contentTop, bottomInset]);
  const dockBottom = bottomInset + DOCK_LIFT;
  // Both desktops live in the band between the header and the dock (or Home's AI entry strip, with an empty dock).
  const contentBottom = dock.length > 0 ? dockBottom + DOCK_HEIGHT + 4 : bottomInset;
  const show2d = mode === '2d' || leaving === '2d', show3d = mode === '3d' || leaving === '3d';

  // The switch in one value: the grid tips back and fades as the ring unfolds out of its focus, and the reverse.
  const gridStyle = useMemo(() => ({
    opacity: mix.interpolate({inputRange: [0, 0.6], outputRange: [1, 0], extrapolate: 'clamp'}),
    // Perspective, then the turn, then the size: the order Android reads back exactly (see OrbitCard).
    transform: [{perspective: 900}, {rotateX: mix.interpolate({inputRange: [0, 1], outputRange: ['0deg', '12deg'], extrapolate: 'clamp'})},
      {scale: mix.interpolate({inputRange: [0, 1], outputRange: [1, 0.9], extrapolate: 'clamp'})}],
  }), [mix]);
  const deckStyle = useMemo(() => ({opacity: mix.interpolate({inputRange: [0.2, 0.85], outputRange: [0, 1], extrapolate: 'clamp'})}), [mix]);

  return <View ref={rootRef} collapsable={false} style={styles.root} onLayout={onLayout}>
    {loaded ? <>
      {show2d ? <Animated.View style={[styles.layer, {top: contentTop, bottom: contentBottom}, gridStyle]} pointerEvents={mode === '2d' ? 'auto' : 'none'}>
        <GridDesktop apps={shown} width={width} height={height - contentTop - contentBottom} emptyText={emptyText} onLaunch={launch} onMenu={openMenu}/>
      </Animated.View> : null}
      {show3d ? <Animated.View style={[styles.layer, {top: contentTop, bottom: contentBottom + DECK_GAP}, deckStyle]} pointerEvents={mode === '3d' ? 'auto' : 'none'}>
        <OrbitDesktop apps={index.apps} initials={index.initials} sections={index.sections} width={width} height={height - contentTop - contentBottom - DECK_GAP}
          focusKey={layout.focus} active={mode === '3d'} mix={mix}
          text={text} emptyText={emptyText} onLaunch={launch} onMenu={openMenu} onFocus={rememberFocus}/>
      </Animated.View> : null}
    </> : null}
    <View style={[styles.head, {paddingTop: topInset}]} pointerEvents="box-none" onLayout={event => setHeadHeight(event.nativeEvent.layout.height - topInset)}>
      <Masthead language={language} hour24={hour24} now={now} width={width}>
        <ControlCapsule mode={mode} mix={mix} onMode={switchMode} onNative={() => bridge.requestNativeFallback('user_button')} text={text}/>
      </Masthead>
      <View style={styles.search}>
        <SearchField value={query} onChange={setQuery} placeholder={text.search(all.length)} clearLabel={text.clear}/>
      </View>
    </View>
    <View style={[styles.dock, {bottom: dockBottom}]} pointerEvents="box-none">
      <Dock apps={dock} onLaunch={launch} onMenu={openMenu} text={text}/>
    </View>
    {toast}
    {menuApp ? <AppMenu key={appKey(menuApp.app)} target={menuApp} bounds={bounds} text={text}
      state={{inDock: dock.some(app => appKey(app) === appKey(menuApp.app)), dockFull: dock.length >= DOCK_MAX, system: systemApps.has(menuApp.app.packageName)}}
      onInfo={() => { void menuInfo(); }} onDock={menuDock} onUninstall={() => { void menuUninstall(); }} onClose={() => setMenu(null)}/> : null}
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
  layer: {position: 'absolute', left: 0, right: 0, bottom: 0},
  head: {position: 'absolute', left: 0, right: 0, top: 0, paddingHorizontal: 20, paddingBottom: 6},
  search: {marginTop: 14},
  dock: {position: 'absolute', left: 0, right: 0, alignItems: 'center'},
});
