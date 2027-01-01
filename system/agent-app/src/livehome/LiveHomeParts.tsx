/**
 * The live desktop's pieces, each drawn the way the stock Taku Home desktop draws its own: the icon
 * plate and its label (AppIcons.kt), the four-column grid (LauncherPages.kt), the long-press menu
 * (LauncherEditing.kt) and an opened folder (LauncherOverlays.kt). Sizes come from ./liveHomeGrid,
 * colours and type from ./liveHomeTheme.
 */
import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {Animated, Image, Platform, Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import * as Haptics from 'expo-haptics';
import Svg, {Circle, Path, Rect as SvgRect} from 'react-native-svg';
import type {HomeApp} from './homeBridgeContract';
import {
  GRID, ICON, MENU, SHEET, cellAround, dimPath, folderMinis, gridMetrics, placeMenu, rowsOf, sheetMetrics, type Rect, type Slot,
} from './liveHomeGrid';
import {LONG_PRESS_MS, motion, shadow, tone, type} from './liveHomeTheme';

type ViewRef = React.ComponentRef<typeof View>;

/** A long-pressed icon: its plate, and the cell (plate and label) its menu hangs from. Window coordinates, dp. */
export interface PressedIcon {plate: Rect; cell: Rect}

/** The stock desktop buzzes once as an icon's menu opens. */
function longPressBuzz(): void {
  if (Platform.OS === 'android') void Haptics.performAndroidHapticsAsync(Haptics.AndroidHaptics.Long_Press).catch(() => {});
}

/**
 * An app's icon on its glass plate. A glyph app (phone, browser, …) is a dark glyph at 48/60 of the
 * plate inside a 1 dp rim; every other icon fills the plate. No icon, or one that does not load,
 * leaves the bare plate, as on the stock desktop.
 */
export const AppIcon = React.memo(function AppIcon({uri, plate, glyph, onSettled}: {
  uri: string | null; plate: number; glyph: boolean;
  /** The image is drawn (or has failed): what the first frame waits for. */
  onSettled?: () => void;
}) {
  const [broken, setBroken] = useState(false);
  const size = glyph ? plate * ICON.glyph : plate;
  return <View style={[styles.plate, {width: plate, height: plate, borderRadius: plate * ICON.corner}, glyph && styles.rim]}>
    {/* fadeDuration 0: Home lifts its cover onto finished icons, not onto a fade-in. */}
    {uri && !broken ? <Image source={{uri}} fadeDuration={0} resizeMode="contain" onError={() => setBroken(true)} onLoadEnd={onSettled}
      style={{width: size, height: size}}/> : null}
  </View>;
});

/** A folder: the rimmed glass plate with up to four of its apps as rounded miniatures. */
export const FolderIcon = React.memo(function FolderIcon({apps, plate}: {apps: readonly HomeApp[]; plate: number}) {
  const minis = useMemo(() => folderMinis(plate), [plate]);
  return <View style={[styles.plate, styles.rim, {width: plate, height: plate, borderRadius: plate * ICON.corner}]}>
    {apps.slice(0, minis.spots.length).map((app, i) => <View key={`${app.packageName}/${app.activityName}`}
      style={[styles.mini, {left: minis.spots[i].x, top: minis.spots[i].y, width: minis.size, height: minis.size, borderRadius: minis.size * ICON.corner}]}>
      {app.iconUri ? <Image source={{uri: app.iconUri}} fadeDuration={0} resizeMode="contain" style={{width: minis.size, height: minis.size}}/> : null}
    </View>)}
  </View>;
});

/**
 * One icon cell: the plate, 4 dp, and a one-line label `width` dp wide. A tap opens it; a long press
 * hands back where it is, for its menu. Nothing moves under the finger, as on the stock desktop.
 */
const IconCell = React.memo(function IconCell({label, width, onPress, onLongPress, children}: {
  label: string; width: number; onPress: () => void; onLongPress: (at: PressedIcon) => void; children: React.ReactNode;
}) {
  const plate = useRef<ViewRef>(null);
  const held = () => plate.current?.measureInWindow((x, y, w, h) => {
    if (w <= 0 || h <= 0) return;
    const rect = {x, y, width: w, height: h};
    longPressBuzz();
    onLongPress({plate: rect, cell: cellAround(rect, width)});
  });
  return <Pressable accessibilityRole="button" accessibilityLabel={label} delayLongPress={LONG_PRESS_MS} onPress={onPress} onLongPress={held}
    style={[styles.cell, {width}]}>
    <View ref={plate} collapsable={false}>{children}</View>
    <Text numberOfLines={1} style={[styles.label, {width}]}>{label}</Text>
  </Pressable>;
});

/** What the grid and an opened folder tell the page. */
export interface IconEvents {
  onLaunch: (app: HomeApp) => void;
  onAppMenu: (app: HomeApp, at: PressedIcon) => void;
}

const AppCell = React.memo(function AppCell({app, glyph, plate, width, onLaunch, onAppMenu, onSettled}: IconEvents & {
  app: HomeApp; glyph: boolean; plate: number; width: number; onSettled?: () => void;
}) {
  return <IconCell label={app.label} width={width} onPress={() => onLaunch(app)} onLongPress={at => onAppMenu(app, at)}>
    <AppIcon uri={app.iconUri} plate={plate} glyph={glyph} onSettled={onSettled}/>
  </IconCell>;
});

/**
 * The desktop page: every slot in rows of four from 1 dp above the page's top inset, scrolling as one
 * page under Home's status-bar blur and AI entry strip. It draws nothing else, above, below or over
 * the icons, but a `header` it is given (a card the owner asked for), which scrolls with them; the
 * wallpaper behind is Home's. A long press between icons asks for the page's own menu.
 */
export function DesktopGrid({slots, glyphs, width, height, top, bottom, header, onLaunch, onAppMenu, onOpenFolder, onFolderMenu, onPageMenu, onDrawn}: IconEvents & {
  slots: readonly Slot[];
  /** Packages drawn as glyphs. */
  glyphs: ReadonlyMap<string, string>;
  /** The page's size, and where its first row starts and its last row can scroll clear to, dp. */
  width: number; height: number; top: number; bottom: number;
  /** Drawn above the first row, one grid gap from it. */
  header?: React.ReactNode;
  onOpenFolder: (id: string) => void;
  onFolderMenu: (id: string, at: PressedIcon) => void;
  /** A long press on empty space, at this point of the page. */
  onPageMenu: (at: {x: number; y: number}) => void;
  /** Every icon has drawn (or failed): the page looks finished. */
  onDrawn: () => void;
}) {
  const metrics = useMemo(() => gridMetrics(width), [width]);
  const rows = useMemo(() => rowsOf(slots, GRID.columns), [slots]);
  // The page looks finished once the icons of the apps it was first given have drawn; later lists change nothing here.
  const [expected] = useState(() => slots.filter(slot => slot.kind === 'app' && slot.app.iconUri).length);
  const progress = useRef({settled: 0, told: false});
  const settle = useCallback(() => {
    const state = progress.current;
    state.settled += 1;
    if (state.settled >= expected && !state.told) { state.told = true; onDrawn(); }
  }, [expected, onDrawn]);
  useEffect(() => {
    const state = progress.current;
    if (expected === 0 && !state.told) { state.told = true; onDrawn(); }
  }, [expected, onDrawn]);

  return <ScrollView testID="live-home-grid" style={styles.fill} showsVerticalScrollIndicator={false} contentContainerStyle={{minHeight: height}}>
    {/* Not one accessibility node: the icons inside stay reachable one by one. */}
    <Pressable accessible={false} delayLongPress={LONG_PRESS_MS} onLongPress={event => onPageMenu({x: event.nativeEvent.pageX, y: event.nativeEvent.pageY})}
      style={[styles.page, {paddingTop: top, paddingBottom: bottom, paddingHorizontal: metrics.side, rowGap: metrics.gap}]}>
      {header}
      {rows.map((row, at) => <View key={at} style={[styles.row, {columnGap: metrics.gap}]}>
        {row.map(slot => slot.kind === 'app'
          ? <AppCell key={slot.key} app={slot.app} glyph={glyphs.has(slot.app.packageName)} plate={metrics.plate} width={metrics.cell}
            onLaunch={onLaunch} onAppMenu={onAppMenu} onSettled={settle}/>
          : <IconCell key={slot.key} label={slot.name} width={metrics.cell} onPress={() => onOpenFolder(slot.id)} onLongPress={pressed => onFolderMenu(slot.id, pressed)}>
            <FolderIcon apps={slot.apps} plate={metrics.plate}/>
          </IconCell>)}
      </View>)}
    </Pressable>
  </ScrollView>;
}

export type MenuGlyphName = 'info' | 'remove' | 'layout';

/** Lucide's `info`, `circle-minus` and `rows-3`, the icons of the stock menu (assets/launcher/menu, ISC). */
const GLYPH_STROKES: Record<MenuGlyphName, string> = {info: 'M12 16v-4M12 8h.01', remove: 'M8 12h8', layout: 'M21 9H3M21 15H3'};

function MenuGlyph({name, color}: {name: MenuGlyphName; color: string}) {
  // The row carries the action's name; the icon is decoration.
  return <View accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
    <Svg width={24} height={24} viewBox="0 0 24 24">
      {name === 'layout'
        ? <SvgRect x={3} y={3} width={18} height={18} rx={2} fill="none" stroke={color} strokeWidth={2} strokeLinejoin="round"/>
        : <Circle cx={12} cy={12} r={10} fill="none" stroke={color} strokeWidth={2}/>}
      <Path d={GLYPH_STROKES[name]} fill="none" stroke={color} strokeWidth={2} strokeLinecap="round" strokeLinejoin="round"/>
    </Svg>
  </View>;
}

export interface MenuAction {key: string; title: string; glyph: MenuGlyphName; destructive?: boolean; run: () => void}

/**
 * The stock long-press menu: a rounded card of 52 dp rows hanging from `anchor`, over a light dimming
 * that fades in and leaves the pressed icon's plate (`lit`) clear. A tap outside closes it.
 */
export function LauncherMenu({anchor, lit, actions, page, bars, closeLabel, onClose}: {
  anchor: Rect; lit?: Rect; actions: readonly MenuAction[];
  page: {width: number; height: number};
  /** The status and navigation bar heights, dp: the menu stays between them. */
  bars: {top: number; bottom: number};
  closeLabel: string; onClose: () => void;
}) {
  const [appear] = useState(() => new Animated.Value(0));
  useEffect(() => {
    Animated.spring(appear, {toValue: 1, ...motion.appear, useNativeDriver: true}).start();
  }, [appear]);
  const place = useMemo(() => placeMenu(anchor, page, bars, actions.length), [anchor, page, bars, actions.length]);
  return <View style={StyleSheet.absoluteFill} pointerEvents="box-none">
    <Animated.View pointerEvents="none" style={[StyleSheet.absoluteFill, {opacity: appear}]}>
      {lit
        ? <Svg width={page.width} height={page.height}><Path d={dimPath(page, lit)} fill={tone.scrimLight} fillRule="evenodd"/></Svg>
        : <View style={[StyleSheet.absoluteFill, styles.dim]}/>}
    </Animated.View>
    <Pressable testID="live-home-menu-scrim" accessibilityRole="button" accessibilityLabel={closeLabel} onPress={onClose} style={StyleSheet.absoluteFill}/>
    <View testID="live-home-menu" accessibilityViewIsModal style={[styles.menu, place]}>
      {/* The card casts the shadow; the rows are clipped to its corners one level in, so the shadow is not. */}
      <View style={styles.menuRows}>
        {actions.map(action => {
          const ink = action.destructive ? tone.destructive : tone.textPrimary;
          return <Pressable key={action.key} testID={`live-home-menu-${action.key}`} accessibilityRole="button" accessibilityLabel={action.title} onPress={action.run}
            style={({pressed}) => [styles.menuRow, pressed && styles.menuRowPressed]}>
            <MenuGlyph name={action.glyph} color={ink}/>
            <Text numberOfLines={1} style={[styles.menuTitle, {color: ink}]}>{action.title}</Text>
          </Pressable>;
        })}
      </View>
    </View>
  </View>;
}

/**
 * An opened folder, as the stock dialog: its name over its apps, four to a row, on a frosted card in
 * the middle of the page. A tap outside closes it; its apps open and long-press like any other.
 */
export function FolderSheet({name, apps, glyphs, pageWidth, title, closeLabel, onLaunch, onAppMenu, onClose}: IconEvents & {
  name: string; apps: readonly HomeApp[]; glyphs: ReadonlyMap<string, string>; pageWidth: number;
  /** What a screen reader calls the sheet. */
  title: string; closeLabel: string; onClose: () => void;
}) {
  const [appear] = useState(() => new Animated.Value(0));
  useEffect(() => {
    Animated.spring(appear, {toValue: 1, ...motion.appear, useNativeDriver: true}).start();
  }, [appear]);
  const metrics = useMemo(() => sheetMetrics(pageWidth), [pageWidth]);
  const rows = useMemo(() => rowsOf(apps, SHEET.columns), [apps]);
  return <View style={StyleSheet.absoluteFill}>
    <Animated.View pointerEvents="none" style={[StyleSheet.absoluteFill, styles.sheetScrim, {opacity: appear}]}/>
    <Pressable testID="live-home-folder-scrim" accessibilityRole="button" accessibilityLabel={closeLabel} onPress={onClose} style={StyleSheet.absoluteFill}/>
    <View style={styles.sheetStage} pointerEvents="box-none">
      <Animated.View testID="live-home-folder" accessibilityViewIsModal accessibilityLabel={title}
        style={[styles.sheet, {opacity: appear, transform: [{scale: appear.interpolate({inputRange: [0, 1], outputRange: [0.9, 1]})}]}]}>
        <Text numberOfLines={1} accessibilityRole="header" style={styles.sheetName}>{name}</Text>
        <View style={styles.sheetRows}>
          {rows.map((row, at) => <View key={at} style={styles.sheetRow}>
            {row.map(app => <AppCell key={`${app.packageName}/${app.activityName}`} app={app} glyph={glyphs.has(app.packageName)}
              plate={metrics.plate} width={metrics.cell} onLaunch={onLaunch} onAppMenu={onAppMenu}/>)}
          </View>)}
        </View>
      </Animated.View>
    </View>
  </View>;
}

const styles = StyleSheet.create({
  fill: {flex: 1},
  plate: {alignItems: 'center', justifyContent: 'center', overflow: 'hidden', backgroundColor: tone.plate},
  rim: {borderWidth: 1, borderColor: tone.rim},
  mini: {position: 'absolute', overflow: 'hidden', backgroundColor: tone.miniPlate},
  cell: {alignItems: 'center'},
  label: {...type.bodySm, height: ICON.labelHeight, marginTop: ICON.labelGap, color: tone.textSecondary, textAlign: 'center'},

  page: {flexGrow: 1},
  row: {flexDirection: 'row'},

  dim: {backgroundColor: tone.scrimLight},
  menu: {position: 'absolute', borderRadius: MENU.radius, backgroundColor: tone.card, boxShadow: shadow.menu},
  menuRows: {paddingVertical: MENU.padding, borderRadius: MENU.radius, overflow: 'hidden'},
  menuRow: {flexDirection: 'row', alignItems: 'center', minHeight: MENU.row, paddingHorizontal: 20, paddingVertical: 12},
  menuRowPressed: {backgroundColor: tone.pressed},
  menuTitle: {...type.bodyLg, flex: 1, marginLeft: 16},

  sheetScrim: {backgroundColor: tone.scrim},
  sheetStage: {position: 'absolute', left: 0, right: 0, top: 0, bottom: 0, justifyContent: 'center', paddingHorizontal: SHEET.margin},
  sheet: {padding: SHEET.padding, rowGap: SHEET.spacing, borderRadius: SHEET.radius, backgroundColor: tone.card},
  sheetName: {...type.headingXl, color: tone.textPrimary, textAlign: 'center'},
  sheetRows: {rowGap: SHEET.spacing},
  sheetRow: {flexDirection: 'row', columnGap: SHEET.gap},
});
