/**
 * The live desktop's shared pieces, used by both modes: the app icon, the press spring, the masthead
 * (clock, date, the `2D / 3D / Native` capsule), the search field, the dock, the long-press menu and
 * the toast. Everything animates on the native driver, so a busy JavaScript thread never stalls it.
 */
import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {Animated, AppState, Image, Pressable, StyleSheet, Text, TextInput, View, type Insets, type StyleProp, type ViewStyle} from 'react-native';
import type {Language} from '../i18n';
import type {HomeApp} from './homeBridgeContract';
import {clockText, msToNextMinute} from './liveHomeClock';
import {MENU_ROW, MENU_WIDTH, monogram, placeMenu, type Anchor, type Bounds} from './liveHomeGrid';
import {label, motion, radius, shadow, tone, type, type LiveHomeCopy} from './liveHomeTheme';

export type Mode = '2d' | '3d';

const MENU_ORIGIN = {bottom: 'center bottom', top: 'center top', left: 'left center', right: 'right center'} as const;
/** A long-pressed app: the rect the menu is placed against, and the rect of its icon, which stays lit over the scrim. */
export interface MenuTarget {app: HomeApp; anchor: Anchor; icon?: Anchor}

type ViewRef = React.ComponentRef<typeof View>;

/** A view's rect in window coordinates, once laid out. */
export function measureAnchor(view: ViewRef | null, then: (anchor: Anchor) => void): void {
  view?.measureInWindow((x, y, width, height) => { if (width > 0 && height > 0) then({x, y, width, height}); });
}

/** The app's icon, or a letter tile when it has none or the file does not load. */
export const AppIcon = React.memo(function AppIcon({app, size}: {app: HomeApp; size: number}) {
  const [broken, setBroken] = useState(false);
  const shape = {width: size, height: size, borderRadius: size * radius.tile};
  // fadeDuration 0: the native cover lifts onto finished icons, not onto a 300 ms fade-in.
  if (app.iconUri && !broken) return <Image source={{uri: app.iconUri}} fadeDuration={0} onError={() => setBroken(true)} style={shape}/>;
  return <View style={[styles.letter, shape]}>
    <Text style={[label(app.label, Math.round(size * 0.34), true), styles.letterText]}>{monogram(app.label)}</Text>
  </View>;
});

/** A press that gives: the content dips on touch and springs back, on the native driver. */
export function PressScale({children, style, dip = 0.93, onPress, onLongPress, accessibilityLabel, testID, hitSlop, innerRef}: {
  children: React.ReactNode; style?: StyleProp<ViewStyle>; dip?: number; onPress?: () => void; onLongPress?: () => void;
  accessibilityLabel: string; testID?: string; hitSlop?: number | Insets; innerRef?: React.Ref<ViewRef>;
}) {
  const [scale] = useState(() => new Animated.Value(1));
  const to = (value: number) => Animated.spring(scale, {toValue: value, ...motion.press, useNativeDriver: true}).start();
  return <Pressable ref={innerRef} testID={testID} accessibilityRole="button" accessibilityLabel={accessibilityLabel} hitSlop={hitSlop}
    onPress={onPress} onLongPress={onLongPress} delayLongPress={380} onPressIn={() => to(dip)} onPressOut={() => to(1)} style={style}>
    <Animated.View style={[styles.pressFace, {transform: [{scale}]}]}>{children}</Animated.View>
  </Pressable>;
}

/** The wall clock, re-read when the minute turns and when the app comes back to the front. */
export function useClock(language: Language, hour24: boolean, now: () => Date) {
  const [time, setTime] = useState(now);
  useEffect(() => {
    let timer: ReturnType<typeof setTimeout>;
    const tick = () => {
      const current = now();
      setTime(current);
      timer = setTimeout(tick, msToNextMinute(current));
    };
    tick();
    const subscription = AppState.addEventListener('change', state => { if (state === 'active') { clearTimeout(timer); tick(); } });
    return () => { clearTimeout(timer); subscription.remove(); };
  }, [now]);
  return useMemo(() => clockText(time, language, hour24), [time, language, hour24]);
}

const SEGMENT = 40;
/** The most the system font scale may enlarge the page's fixed chrome (capsule, date, deck cards): their boxes do not grow. */
export const CHROME_SCALE = 1.2;
/** The time's size: 68 on a 412 dp phone, down to 54 on a 320 dp one. */
const clockSize = (width: number): number => Math.round(Math.max(54, Math.min(68, width * 0.165)));

/** `2D / 3D` with a sliding thumb, and the way back to the native desktop, in one capsule. */
export function ControlCapsule({mode, mix, onMode, onNative, text}: {
  mode: Mode; mix: Animated.Value; onMode: (mode: Mode) => void; onNative: () => void; text: LiveHomeCopy;
}) {
  const deck = mix.interpolate({inputRange: [0, 1], outputRange: [0, 1], extrapolate: 'clamp'});
  const grid = mix.interpolate({inputRange: [0, 1], outputRange: [1, 0], extrapolate: 'clamp'});
  const slide = mix.interpolate({inputRange: [0, 1], outputRange: [0, SEGMENT], extrapolate: 'clamp'});
  return <View style={styles.capsule}>
    <View style={styles.segments}>
      <Animated.View style={[styles.thumb, {transform: [{translateX: slide}]}]}/>
      {(['2d', '3d'] as const).map(item => <Pressable key={item} testID={`live-home-mode-${item}`} accessibilityRole="button"
        accessibilityLabel={item === '2d' ? text.grid : text.deck} accessibilityState={{selected: mode === item}}
        onPress={() => onMode(item)} hitSlop={{top: 10, bottom: 10}} style={styles.segment}>
        <Text allowFontScaling={false} style={styles.segmentLabel}>{item.toUpperCase()}</Text>
        <Animated.Text allowFontScaling={false} style={[styles.segmentLabel, styles.segmentOn, {opacity: item === '2d' ? grid : deck}]}>{item.toUpperCase()}</Animated.Text>
      </Pressable>)}
    </View>
    <View style={styles.capsuleRule}/>
    <Pressable testID="live-home-native" accessibilityRole="button" accessibilityLabel={text.nativeHint} onPress={onNative}
      hitSlop={{top: 10, bottom: 10, right: 8}} style={({pressed}) => [styles.nativeButton, pressed && styles.dim]}>
      <Text maxFontSizeMultiplier={CHROME_SCALE} style={[label(text.native, 12, true), styles.nativeLabel]}>{text.native}</Text>
    </Pressable>
  </View>;
}

/** The editorial head of the page: the time set large, the date as a small-caps line, the controls opposite. */
export function Masthead({language, hour24, now, width, children}: {
  language: Language; hour24: boolean; now: () => Date;
  /** The page's width, dp: on a narrow phone the time is set smaller so it keeps clear of the controls. */
  width: number; children: React.ReactNode;
}) {
  const clock = useClock(language, hour24, now);
  const size = clockSize(width);
  const digits = useMemo(() => [type.clock, {fontSize: size, lineHeight: size + 2, letterSpacing: -size * 0.035}], [size]);
  return <View style={styles.masthead}>
    <View accessible accessibilityRole="text" accessibilityLabel={`${clock.hours}:${clock.minutes} ${clock.period}, ${clock.date}`}>
      <View style={styles.timeRow}>
        {/* Display type: already as large as the masthead takes, so the system font scale leaves it alone. */}
        <Text allowFontScaling={false} style={digits}>{clock.hours}</Text>
        <Text allowFontScaling={false} style={[digits, styles.colon]}>:</Text>
        <Text allowFontScaling={false} style={digits}>{clock.minutes}</Text>
        {clock.period ? <Text maxFontSizeMultiplier={CHROME_SCALE} style={[type.period, styles.period]}>{clock.period}</Text> : null}
      </View>
      <Text testID="live-home-date" maxFontSizeMultiplier={CHROME_SCALE} style={[type.meta, language === 'zh' && styles.dateChinese]}>{clock.date}</Text>
    </View>
    {children}
  </View>;
}

export function SearchField({value, onChange, placeholder, clearLabel}: {value: string; onChange: (value: string) => void; placeholder: string; clearLabel: string}) {
  return <View style={styles.search}>
    <View style={styles.lens}><View style={styles.lensRing}/><View style={styles.lensHandle}/></View>
    <TextInput testID="live-home-search" value={value} onChangeText={onChange} placeholder={placeholder} placeholderTextColor={tone.ink48}
      accessibilityLabel={placeholder} autoCapitalize="none" autoCorrect={false} returnKeyType="search" selectionColor={tone.ink}
      underlineColorAndroid="transparent" style={[label(value || placeholder, 14), styles.searchInput]}/>
    {value ? <Pressable accessibilityRole="button" accessibilityLabel={clearLabel} onPress={() => onChange('')} hitSlop={12}
      style={({pressed}) => [styles.clear, pressed && styles.dim]}>
      <Text style={styles.clearGlyph}>×</Text>
    </Pressable> : null}
  </View>;
}

const DOCK_ICON = 50;
export const DOCK_HEIGHT = 70;
const DOCK_GAP = 16;
const DOCK_PAD = 12;
/** The dock hugs its icons: this is its width for `count` of them. */
const dockWidth = (count: number): number => count * DOCK_ICON + Math.max(0, count - 1) * DOCK_GAP + DOCK_PAD * 2;

function DockTile({app, onLaunch, onMenu}: {app: HomeApp; onLaunch: (app: HomeApp) => void; onMenu: (target: MenuTarget) => void}) {
  const ref = useRef<ViewRef>(null);
  return <PressScale innerRef={ref} accessibilityLabel={app.label} dip={0.9} hitSlop={{top: 10, bottom: 10, left: DOCK_GAP / 2, right: DOCK_GAP / 2}}
    onPress={() => onLaunch(app)} onLongPress={() => measureAnchor(ref.current, anchor => onMenu({app, anchor, icon: anchor}))}>
    <AppIcon app={app} size={DOCK_ICON}/>
  </PressScale>;
}

/** The floating glass dock: the everyday apps, one thumb away in either mode. */
export function Dock({apps, onLaunch, onMenu, text}: {
  apps: readonly HomeApp[]; onLaunch: (app: HomeApp) => void; onMenu: (target: MenuTarget) => void; text: LiveHomeCopy;
}) {
  if (apps.length === 0) return null;
  return <View testID="live-home-dock" accessibilityLabel={text.dock} style={[styles.dock, {width: dockWidth(apps.length)}]}>
    {apps.map(app => <DockTile key={`${app.packageName}/${app.activityName}`} app={app} onLaunch={onLaunch} onMenu={onMenu}/>)}
  </View>;
}

export interface MenuState {inDock: boolean; dockFull: boolean; system: boolean}

/**
 * The long-press menu: a small glass card beside the app it belongs to, over a tap-to-dismiss scrim.
 * App info, the dock pin, and uninstall, which a system app answers with the reason instead.
 */
export function AppMenu({target, bounds, state, text, onInfo, onDock, onUninstall, onClose}: {
  target: MenuTarget; bounds: Bounds; state: MenuState; text: LiveHomeCopy;
  onInfo: () => void; onDock: () => void; onUninstall: () => void; onClose: () => void;
}) {
  const [pop] = useState(() => new Animated.Value(0));
  useEffect(() => {
    Animated.spring(pop, {toValue: 1, ...motion.pop, useNativeDriver: true}).start();
  }, [pop]);
  const place = useMemo(() => placeMenu(target.anchor, bounds), [target.anchor, bounds]);
  const dockLabel = state.inDock ? text.dockRemove : state.dockFull ? text.dockFull : text.dockAdd;
  const rows: {key: string; title: string; glyph: string; onPress: () => void; disabled?: boolean; danger?: boolean}[] = [
    {key: 'info', title: text.info, glyph: '↗', onPress: onInfo},
    {key: 'dock', title: dockLabel, glyph: state.inDock ? '−' : '+', onPress: onDock, disabled: !state.inDock && state.dockFull},
    {key: 'uninstall', title: text.uninstall, glyph: '×', onPress: onUninstall, danger: !state.system, disabled: state.system},
  ];
  const lit = target.icon;
  return <View style={StyleSheet.absoluteFill} pointerEvents="box-none">
    <Animated.View style={[StyleSheet.absoluteFill, styles.scrim, {opacity: pop}]}>
      <Pressable testID="live-home-menu-scrim" accessibilityRole="button" accessibilityLabel={text.close} onPress={onClose} style={StyleSheet.absoluteFill}/>
    </Animated.View>
    {/* The app itself stays lit above the scrim, lifted a little: the menu is about this one. */}
    {lit ? <Animated.View pointerEvents="none" style={[styles.lit, {left: lit.x, top: lit.y, borderRadius: lit.width * radius.tile,
      transform: [{scale: pop.interpolate({inputRange: [0, 1], outputRange: [1, 1.08]})}]}]}>
      <AppIcon app={target.app} size={lit.width}/>
    </Animated.View> : null}
    <Animated.View testID="live-home-menu" accessibilityViewIsModal accessibilityLabel={text.menu(target.app.label)}
      style={[styles.menu, {left: place.left, top: place.top, opacity: pop, transformOrigin: MENU_ORIGIN[place.from],
        transform: [{scale: pop.interpolate({inputRange: [0, 1], outputRange: [0.9, 1]})}]}]}>
      <View style={styles.menuHead}>
        <AppIcon app={target.app} size={32}/>
        <View style={styles.menuTitle}>
          <Text numberOfLines={1} style={label(target.app.label, 14, true)}>{target.app.label}</Text>
          <Text numberOfLines={1} style={[type.mono, styles.menuPackage]}>{target.app.packageName}</Text>
        </View>
      </View>
      {rows.map(row => <Pressable key={row.key} testID={`live-home-menu-${row.key}`} accessibilityRole="button" accessibilityLabel={row.title}
        accessibilityState={{disabled: !!row.disabled}} disabled={row.disabled && row.key === 'dock'} onPress={row.onPress}
        style={({pressed}) => [styles.menuRow, pressed && styles.menuRowPressed]}>
        <Text numberOfLines={1} style={[label(row.title, 14), styles.menuRowLabel, row.danger && styles.danger, row.disabled && styles.disabled]}>{row.title}</Text>
        <Text style={[styles.menuGlyph, row.danger && styles.danger, row.disabled && styles.disabled]}>{row.glyph}</Text>
      </Pressable>)}
    </Animated.View>
  </View>;
}

/** One short line near the bottom that leaves by itself: a launch that failed, why an uninstall was refused. */
export function useToast(bottom: number): [React.ReactNode, (message: string) => void] {
  const [message, setMessage] = useState<string | null>(null);
  const [fade] = useState(() => new Animated.Value(0));
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);
  useEffect(() => () => { if (timer.current) clearTimeout(timer.current); }, []);
  const show = useCallback((next: string) => {
    if (timer.current) clearTimeout(timer.current);
    setMessage(next);
    Animated.spring(fade, {toValue: 1, ...motion.pop, useNativeDriver: true}).start();
    timer.current = setTimeout(() => {
      Animated.timing(fade, {toValue: 0, duration: 220, useNativeDriver: true}).start(({finished}) => { if (finished) setMessage(null); });
    }, 2600);
  }, [fade]);
  const node = message ? <Animated.View testID="live-home-toast" accessibilityLiveRegion="polite" pointerEvents="none"
    style={[styles.toast, {bottom, opacity: fade, transform: [{translateY: fade.interpolate({inputRange: [0, 1], outputRange: [8, 0]})}]}]}>
    <Text numberOfLines={2} style={[label(message, 13, true), styles.toastText]}>{message}</Text>
  </Animated.View> : null;
  return [node, show];
}

const styles = StyleSheet.create({
  letter: {alignItems: 'center', justifyContent: 'center', backgroundColor: tone.glassCard, boxShadow: shadow.pill},
  letterText: {color: tone.ink80},
  pressFace: {alignItems: 'center'},
  dim: {opacity: 0.55},

  masthead: {flexDirection: 'row', alignItems: 'flex-start', justifyContent: 'space-between'},
  timeRow: {flexDirection: 'row', alignItems: 'flex-end', marginLeft: -3},
  colon: {opacity: 0.3, marginHorizontal: -1},
  period: {marginLeft: 8, marginBottom: 12},
  dateChinese: {fontFamily: 'TakuChineseMedium', letterSpacing: 1, fontSize: 12, lineHeight: 15},

  capsule: {flexDirection: 'row', alignItems: 'center', height: 36, padding: 3, marginTop: 8, borderRadius: radius.pill, backgroundColor: tone.glassDock, boxShadow: shadow.pill},
  segments: {flexDirection: 'row', height: 30},
  thumb: {position: 'absolute', left: 0, top: 0, width: SEGMENT, height: 30, borderRadius: 15, backgroundColor: tone.ink, boxShadow: shadow.thumb},
  segment: {width: SEGMENT, height: 30, alignItems: 'center', justifyContent: 'center'},
  segmentLabel: {fontFamily: 'TakuBodyMedium', fontSize: 11, lineHeight: 14, letterSpacing: 0.6, color: tone.ink64, includeFontPadding: false},
  segmentOn: {position: 'absolute', color: tone.paper},
  capsuleRule: {width: StyleSheet.hairlineWidth, height: 14, marginLeft: 8, backgroundColor: tone.ink24},
  nativeButton: {height: 30, paddingLeft: 9, paddingRight: 11, justifyContent: 'center'},
  nativeLabel: {color: tone.ink64},

  search: {flexDirection: 'row', alignItems: 'center', height: 40, paddingLeft: 14, paddingRight: 6, borderRadius: radius.pill, backgroundColor: tone.glassQuiet, boxShadow: shadow.pill},
  lens: {width: 14, height: 14, marginRight: 9},
  lensRing: {width: 10.5, height: 10.5, borderRadius: 6, borderWidth: 1.5, borderColor: tone.ink48},
  lensHandle: {position: 'absolute', left: 8.6, top: 9.6, width: 5, height: 1.5, borderRadius: 1, backgroundColor: tone.ink48, transform: [{rotate: '45deg'}]},
  searchInput: {flex: 1, height: 40, paddingVertical: 0, paddingHorizontal: 0, lineHeight: undefined},
  clear: {width: 28, height: 28, borderRadius: 14, alignItems: 'center', justifyContent: 'center', backgroundColor: tone.ink08},
  clearGlyph: {fontFamily: 'TakuCode', fontSize: 14, lineHeight: 16, color: tone.ink64, includeFontPadding: false},

  dock: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', height: DOCK_HEIGHT, paddingHorizontal: DOCK_PAD, borderRadius: radius.dock, backgroundColor: tone.glassDock, boxShadow: shadow.dock},

  scrim: {backgroundColor: tone.scrim},
  lit: {position: 'absolute', boxShadow: shadow.tile},
  menu: {position: 'absolute', width: MENU_WIDTH, paddingVertical: 6, borderRadius: radius.menu, backgroundColor: tone.glassSolid, boxShadow: shadow.menu},
  menuHead: {flexDirection: 'row', alignItems: 'center', height: MENU_ROW + 8, paddingHorizontal: 14, marginBottom: 4, borderBottomWidth: StyleSheet.hairlineWidth, borderBottomColor: tone.ink12},
  menuTitle: {flex: 1, marginLeft: 10},
  menuPackage: {marginTop: 1},
  menuRow: {flexDirection: 'row', alignItems: 'center', height: MENU_ROW, paddingHorizontal: 14, marginHorizontal: 6, borderRadius: 12},
  menuRowPressed: {backgroundColor: tone.ink08},
  menuRowLabel: {flex: 1},
  menuGlyph: {fontFamily: 'TakuCode', fontSize: 14, lineHeight: 18, color: tone.ink48, includeFontPadding: false},
  danger: {color: tone.danger},
  disabled: {color: tone.ink24},

  toast: {position: 'absolute', alignSelf: 'center', maxWidth: '84%', paddingHorizontal: 16, paddingVertical: 10, borderRadius: 20, backgroundColor: 'rgba(27,27,27,0.92)', boxShadow: shadow.dock},
  toastText: {color: tone.paper, textAlign: 'center'},
});

