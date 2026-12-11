/**
 * The 3D desktop: app cards riding a ring seen at an angle (geometry: ./liveHomeOrbit). A drag turns
 * the ring with the finger and a flick lets it coast to rest on a card; a tap opens the card under the
 * finger, a long press brings up its menu, and the letter rail jumps to an initial.
 *
 * Every card's position, turn, size and fade are interpolations of one animated value (the deck's
 * travel) on the native driver: once a fling is released no JavaScript runs per frame. Plain React
 * Native transforms only, so the page hot-swaps like any other JavaScript.
 *
 * Nothing that is moving is re-rendered. A React commit writes an animated view's props from the
 * JavaScript copy of its values, which trails the native one by a frame, so a re-render mid-spin would
 * step the view back for a frame. The focused slot therefore lives in a small store that only the
 * card list, the caption and the letter rail read; the cards and the scene keep the same props for
 * the whole spin, and a card's drawing order sits on a plain wrapper round it.
 *
 * Touches: the stage takes the gesture at touch-down and asks native not to intercept it, because Home
 * pages sideways under this view. That request reaches Home a frame or two late; a fast, mostly
 * horizontal flick can still turn Home's page first. Then this view is cancelled mid-gesture and
 * coasts on with the speed it had, as it does on a release.
 */
import React, {useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, useSyncExternalStore} from 'react';
import {Animated, PanResponder, Platform, StyleSheet, Text, View, type GestureResponderEvent, type PanResponderGestureState} from 'react-native';
import * as Haptics from 'expo-haptics';
import {appKey, type HomeApp} from './homeBridgeContract';
import type {AppSection} from './liveHomeIndex';
import {
  DECK_DECELERATION, DECK_LAUNCH_REACH, appAt, deckGeometry, deckHit, deckPose, deckRelease, deckTracks, deckWindow, deckZ, dragTravel, nearestSlot,
  type DeckGeometry,
} from './liveHomeOrbit';
import {AppIcon, CHROME_SCALE, type MenuTarget} from './LiveHomeParts';
import {label, motion, radius, shadow, tone, type, type LiveHomeCopy} from './liveHomeTheme';

/** Finger movement under this is a tap or a long press, not a drag (dp). */
const TOUCH_SLOP = 8;
const LONG_PRESS_MS = 420;
/** The letter rail's width at the stage's right edge, dp. */
const RAIL = 30;
/** The closest the rail's letters may sit, dp. */
const RAIL_ROW_MIN = 9;
/** How far the whole ring leans toward a drag, degrees at full pull. */
const LEAN = 7;
/** Height the caption needs under the focused card, dp. */
const CAPTION_ROOM = 76;
/** The release speed is read over this much of the drag's tail, ms. */
const VELOCITY_WINDOW_MS = 90;

type ViewRef = React.ComponentRef<typeof View>;

const quiet = (action: () => Promise<void>) => { try { action().catch(() => {}); } catch { /* no haptics on this device */ } };
const tick = () => quiet(() => Haptics.selectionAsync());
const thud = () => quiet(() => Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Medium));

const clamp = (value: number, low: number, high: number) => Math.min(high, Math.max(low, value));
const pad = (value: number, width: number) => String(value).padStart(width, '0');

/** The focused slot, outside React state: only the parts that show it subscribe, so a spin re-renders nothing else. */
interface CentreStore {get(): number; set(value: number): void; subscribe(listener: () => void): () => void}

function createCentreStore(): CentreStore {
  let centre = 0;
  const listeners = new Set<() => void>();
  return {
    get: () => centre,
    set(value) {
      if (value === centre) return;
      centre = value;
      for (const listener of [...listeners]) listener();
    },
    subscribe(listener) {
      listeners.add(listener);
      return () => { listeners.delete(listener); };
    },
  };
}

const useCentre = (store: CentreStore): number => useSyncExternalStore(store.subscribe, store.get, store.get);

const OrbitCard = React.memo(function OrbitCard({app, slot, order, total, initial, geometry: g, travel, bloom, onActivate}: {
  app: HomeApp; slot: number; order: number; total: number; initial: string; geometry: DeckGeometry;
  travel: Animated.Value; bloom: Animated.AnimatedInterpolation<number>; onActivate: (app: HomeApp) => void;
}) {
  const move = useMemo(() => {
    const tracks = deckTracks(g, slot);
    const numbers = (outputRange: number[]) => travel.interpolate({inputRange: tracks.inputRange, outputRange, extrapolate: 'clamp'});
    const angles = (outputRange: string[]) => travel.interpolate({inputRange: tracks.inputRange, outputRange, extrapolate: 'clamp'});
    return {
      // Positions are offsets from the focus, scaled by the bloom: the ring folds into the focus as the mode leaves.
      x: Animated.multiply(numbers(tracks.translateX), bloom), y: Animated.multiply(numbers(tracks.translateY), bloom),
      scale: numbers(tracks.scale), rotateX: angles(tracks.rotateX), rotateY: angles(tracks.rotateY),
      opacity: numbers(tracks.opacity), glow: numbers(tracks.glow), sheen: numbers(tracks.sheen),
    };
  }, [g, slot, travel, bloom]);
  const place = [{translateX: move.x}, {translateY: move.y}];
  const turn = [{rotateX: move.rotateX}, {rotateY: move.rotateY}, {scale: move.scale}];
  // Android reads a transform back as position + rotation + scale with the camera on the view itself, which is exact
  // with perspective first. The web camera stays where the view was laid out, so there the card is moved first.
  const transform = Platform.OS === 'web' ? [...place, {perspective: g.perspective}, ...turn] : [{perspective: g.perspective}, ...place, ...turn];
  const icon = g.icon;
  return <Animated.View accessible accessibilityRole="button" accessibilityLabel={app.label}
    accessibilityActions={[{name: 'activate'}]} onAccessibilityAction={() => onActivate(app)}
    style={[styles.card, {left: g.focus.x - g.card.width / 2, top: g.focus.y - g.card.height / 2, width: g.card.width, height: g.card.height, opacity: move.opacity, transform}]}>
    {/* The card develops round the icon as it reaches the focus, and lets go of it again as it leaves. */}
    <Animated.View style={[styles.plate, {opacity: move.glow}]}>
      <View style={styles.cardHead}>
        <Text maxFontSizeMultiplier={CHROME_SCALE} style={[type.mono, styles.cardOrder]}>{pad(order, String(total).length)}</Text>
        <Text maxFontSizeMultiplier={CHROME_SCALE} style={[type.mono, styles.cardInitial]}>{initial}</Text>
      </View>
      <Text numberOfLines={1} maxFontSizeMultiplier={CHROME_SCALE} style={[label(app.label, 13, true), styles.cardName]}>{app.label}</Text>
      <View style={styles.sheenClip} pointerEvents="none">
        <Animated.View style={[styles.sheen, {width: g.card.width * 0.7, height: g.card.height * 1.6, top: -g.card.height * 0.3, left: g.card.width * 0.15,
          transform: [{translateX: move.sheen}, {rotate: '18deg'}]}]}/>
      </View>
    </Animated.View>
    <View style={styles.cardIcon} pointerEvents="none">
      <View style={[styles.iconLift, {width: icon, height: icon, borderRadius: icon * radius.tile}]}><AppIcon app={app} size={icon}/></View>
    </View>
  </Animated.View>;
});

/** The cards round the focused slot. Each sits in a plain wrapper that carries its drawing order, so re-ordering never touches an animated view. */
const DeckCards = React.memo(function DeckCards({store, apps, initials, geometry, travel, bloom, onActivate}: {
  store: CentreStore; apps: readonly HomeApp[]; initials: readonly string[]; geometry: DeckGeometry;
  travel: Animated.Value; bloom: Animated.AnimatedInterpolation<number>; onActivate: (app: HomeApp) => void;
}) {
  const centre = useCentre(store);
  const count = apps.length;
  return <>{deckWindow(centre, geometry, count).map(slot => {
    const index = appAt(slot, count);
    return <View key={slot} collapsable={false} pointerEvents="none" style={[StyleSheet.absoluteFill, {zIndex: deckZ(slot, centre)}]}>
      <OrbitCard app={apps[index]} slot={slot} order={index + 1} total={count} initial={initials[index]} geometry={geometry}
        travel={travel} bloom={bloom} onActivate={onActivate}/>
    </View>;
  })}</>;
});

/** The ring itself, drawn as a dashed hairline: a circle laid back to the ellipse the cards ride. */
function OrbitLine({geometry: g}: {geometry: DeckGeometry}) {
  const size = g.radius * 2;
  const centre = {x: g.focus.x + g.normal.x * g.radius * g.tilt, y: g.focus.y + g.normal.y * g.radius * g.tilt};
  const lie = `${(Math.atan2(g.normal.y, g.normal.x) * 180) / Math.PI}deg`;
  return <View pointerEvents="none" style={[styles.orbit, {left: centre.x - g.radius, top: centre.y - g.radius, width: size, height: size, borderRadius: g.radius,
    transform: [{rotate: lie}, {scaleX: g.tilt}]}]}/>;
}

/** The whole ring: leans toward a drag, never re-rendered by one. */
const DeckScene = React.memo(function DeckScene({store, apps, initials, geometry, travel, bloom, leanX, leanY, onActivate}: {
  store: CentreStore; apps: readonly HomeApp[]; initials: readonly string[]; geometry: DeckGeometry;
  travel: Animated.Value; bloom: Animated.AnimatedInterpolation<number>; leanX: Animated.Value; leanY: Animated.Value; onActivate: (app: HomeApp) => void;
}) {
  const lean = useMemo(() => ({transform: [
    {perspective: 1100},
    {rotateY: leanX.interpolate({inputRange: [-1, 1], outputRange: [`${-LEAN}deg`, `${LEAN}deg`]})},
    {rotateX: leanY.interpolate({inputRange: [-1, 1], outputRange: [`${LEAN}deg`, `${-LEAN}deg`]})},
  ]}), [leanX, leanY]);
  return <Animated.View style={[StyleSheet.absoluteFill, lean]} pointerEvents="none">
    <OrbitLine geometry={geometry}/>
    <DeckCards store={store} apps={apps} initials={initials} geometry={geometry} travel={travel} bloom={bloom} onActivate={onActivate}/>
  </Animated.View>;
});

/** The focused app's name, rising in as the focus changes. */
function CaptionName({name}: {name: string}) {
  const [rise] = useState(() => new Animated.Value(0));
  useEffect(() => {
    Animated.spring(rise, {toValue: 1, ...motion.pop, useNativeDriver: true}).start();
  }, [rise]);
  const style = useMemo(() => ({opacity: rise, transform: [{translateY: rise.interpolate({inputRange: [0, 1], outputRange: [6, 0]})}]}), [rise]);
  return <Animated.Text testID="live-home-focus" numberOfLines={2} maxFontSizeMultiplier={CHROME_SCALE}
    style={[type.display, label(name, 30).fontFamily === 'TakuChinese' && styles.captionChinese, style]}>{name}</Animated.Text>;
}

/** The focused app set large, with its place in the index: the page's running head. */
const DeckCaption = React.memo(function DeckCaption({store, apps, initials}: {store: CentreStore; apps: readonly HomeApp[]; initials: readonly string[]}) {
  const index = appAt(useCentre(store), apps.length);
  const app = apps[index];
  if (!app) return null;
  return <View style={styles.caption} pointerEvents="none">
    <View style={styles.captionMeta}>
      <View style={styles.ember}/>
      <Text style={type.mono}>{`${pad(index + 1, String(apps.length).length)} / ${apps.length}`}</Text>
      <Text style={[type.mono, styles.captionInitial]}>{initials[index]}</Text>
    </View>
    <CaptionName key={appKey(app)} name={app.label}/>
  </View>;
});

/** What the rail's gesture reads, kept current by an effect. */
interface RailBox {sections: readonly AppSection[]; row: number; top: number; onSeek: (start: number) => void; last: string}

function createRailResponder(box: {current: RailBox}, setHeld: (letter: string | null) => void) {
  const seek = (event: GestureResponderEvent) => {
    const rail = box.current;
    if (rail.sections.length === 0) return;
    const at = rail.sections[clamp(Math.floor((event.nativeEvent.locationY - rail.top) / rail.row), 0, rail.sections.length - 1)];
    if (at.letter === rail.last) return;
    rail.last = at.letter;
    setHeld(at.letter);
    tick();
    rail.onSeek(at.start);
  };
  const end = () => { box.current.last = ''; setHeld(null); };
  return PanResponder.create({
    onStartShouldSetPanResponder: () => true, onMoveShouldSetPanResponder: () => true, onPanResponderTerminationRequest: () => false,
    onPanResponderGrant: seek, onPanResponderMove: seek, onPanResponderRelease: end, onPanResponderTerminate: end,
  });
}

/** Initials down the right edge: a tap or a slide jumps the ring to that letter. Vertical, so Home's pager never contests it. */
const LetterRail = React.memo(function LetterRail({store, apps, initials, sections, height, onSeek, hint}: {
  store: CentreStore; apps: readonly HomeApp[]; initials: readonly string[]; sections: readonly AppSection[];
  height: number; onSeek: (start: number) => void; hint: string;
}) {
  // Only the focused app's initial matters here, so the rail re-renders when the letter changes, not at every card.
  const letter = useCallback(() => initials[appAt(store.get(), apps.length)] ?? '', [store, initials, apps.length]);
  const current = useSyncExternalStore(store.subscribe, letter, letter);
  const [held, setHeld] = useState<string | null>(null);
  const row = Math.min(19, Math.floor((height - 16) / Math.max(1, sections.length)));
  const top = Math.max(0, (height - row * sections.length) / 2);
  const box = useRef<RailBox>({sections, row, top, onSeek, last: ''});
  useLayoutEffect(() => { box.current = {...box.current, sections, row, top, onSeek}; });
  // The responder's callbacks read the box only while a finger is on the rail, never during render.
  // eslint-disable-next-line react-hooks/refs
  const [responder] = useState(() => createRailResponder(box, setHeld));
  // One letter needs no rail, and letters under 9 dp apart cannot be read or hit: the search field finds apps then.
  if (sections.length < 2 || row < RAIL_ROW_MIN) return null;
  const heldAt = held ? sections.findIndex(section => section.letter === held) : -1;
  return <View style={[styles.rail, {height}]} accessibilityLabel={hint}>
    <View pointerEvents="none" style={{marginTop: top}}>
      {sections.map(section => {
        const on = section.letter === current;
        return <View key={section.letter} style={[styles.railRow, {height: row}]}>
          {on ? <View style={styles.railMark}/> : null}
          <Text allowFontScaling={false} style={[styles.railLetter, on && styles.railLetterOn]}>{section.letter}</Text>
        </View>;
      })}
    </View>
    {heldAt >= 0 ? <View pointerEvents="none" style={[styles.railBubble, {top: top + heldAt * row + row / 2 - 26}]}>
      <Text allowFontScaling={false} style={styles.railBubbleText}>{held}</Text>
    </View> : null}
    {/* One flat target over the letters, so the touch position is always measured against the rail itself. */}
    <View style={StyleSheet.absoluteFill} {...responder.panHandlers}/>
  </View>;
});

/** What the deck's gesture and animation callbacks read: the latest props and where the ring is, kept current by effects. */
interface DeckBox {
  apps: readonly HomeApp[]; geometry: DeckGeometry | null; active: boolean;
  onLaunch: (app: HomeApp) => void; onMenu: (target: MenuTarget) => void; onFocus: (app: HomeApp) => void;
  /** The ring's travel right now, and the key of the app it is nearest. */
  position: number; key: string | undefined;
  /** The stage's top-left corner in the window, dp. */
  origin: {x: number; y: number};
}

interface DeckMotion {travel: Animated.Value; leanX: Animated.Value; leanY: Animated.Value}

interface DeckActions {settle: (rest: number) => void; seek: (index: number) => void; measure: () => void}

function createDeckResponder(box: {current: DeckBox}, store: CentreStore, {travel, leanX, leanY}: DeckMotion, actions: DeckActions) {
  const drag = {base: 0, slip: 0, moved: false, held: false, point: {x: 0, y: 0}, timer: null as ReturnType<typeof setTimeout> | null, trail: [] as {at: number; value: number}[]};
  const clearTimer = () => { if (drag.timer) { clearTimeout(drag.timer); drag.timer = null; } };
  const cardAt = (point: {x: number; y: number}) => {
    const {geometry: g, position, apps} = box.current;
    if (!g || apps.length === 0) return null;
    const hit = deckHit(g, position, point, deckWindow(store.get(), g, apps.length));
    return hit ? {...hit, app: apps[appAt(hit.slot, apps.length)], geometry: g} : null;
  };
  const finish = (gesture: PanResponderGestureState, cancelled: boolean) => {
    clearTimer();
    Animated.spring(leanX, {toValue: 0, ...motion.settle, useNativeDriver: true}).start();
    Animated.spring(leanY, {toValue: 0, ...motion.settle, useNativeDriver: true}).start();
    const {geometry: g, position} = box.current;
    if (!g || drag.held) return;
    if (!drag.moved) {
      const hit = cancelled ? null : cardAt(drag.point);
      if (!hit) { actions.settle(Math.round(position / g.slot) * g.slot); return; }
      if (Math.abs(hit.offset) <= DECK_LAUNCH_REACH) box.current.onLaunch(hit.app);
      // A card beside the focus also comes to the front: it is the one the user is coming back to.
      actions.seek(appAt(hit.slot, box.current.apps.length));
      return;
    }
    // The speed over the drag's tail; the responder's own figure is the last two events only and jumps about.
    const last = drag.trail[drag.trail.length - 1];
    const first = last ? drag.trail.find(sample => last.at - sample.at <= VELOCITY_WINDOW_MS) ?? last : undefined;
    const velocity = last && first && last.at - first.at >= 8 ? (last.value - first.value) / (last.at - first.at) : dragTravel(g, gesture.vx, gesture.vy);
    const release = deckRelease(g, position, velocity);
    if (!release.coast) { actions.settle(release.rest); return; }
    Animated.decay(travel, {velocity: release.velocity, deceleration: DECK_DECELERATION, useNativeDriver: true})
      .start(({finished}) => { if (finished) actions.settle(release.rest); });
  };
  const responder = PanResponder.create({
    // Taken at touch-down, before any movement: the earliest a JavaScript view can ask native to stay out of the gesture.
    onStartShouldSetPanResponder: () => true,
    onStartShouldSetPanResponderCapture: () => true,
    onMoveShouldSetPanResponder: () => true,
    onPanResponderTerminationRequest: () => false,
    onShouldBlockNativeResponder: () => true,
    onPanResponderGrant: (event) => {
      const state = box.current;
      drag.moved = false; drag.held = false; drag.slip = 0; drag.trail = [];
      drag.base = state.position;
      drag.point = {x: event.nativeEvent.pageX - state.origin.x, y: event.nativeEvent.pageY - state.origin.y};
      // A coasting ring stops under the finger; native answers with where it really was.
      travel.stopAnimation(value => { drag.base = value; if (!drag.moved) box.current.position = value; });
      leanX.stopAnimation(); leanY.stopAnimation();
      actions.measure();
      clearTimer();
      drag.timer = setTimeout(() => {
        drag.timer = null;
        if (drag.moved) return;
        const hit = cardAt(drag.point);
        if (!hit) return;
        drag.held = true;
        thud();
        const pose = deckPose(hit.geometry, hit.offset);
        const origin = box.current.origin, centre = {x: origin.x + pose.x, y: origin.y + pose.y};
        const rect = (width: number, height: number) => ({x: centre.x - width / 2, y: centre.y - height / 2, width, height});
        const icon = hit.geometry.icon * pose.scale;
        // The focused card is the whole plate; a card away from the focus is its icon alone.
        const plate = pose.glow > 0.5;
        box.current.onMenu({app: hit.app, anchor: plate ? rect(hit.geometry.card.width * pose.scale, hit.geometry.card.height * pose.scale) : rect(icon, icon), icon: rect(icon, icon)});
      }, LONG_PRESS_MS);
    },
    onPanResponderMove: (event, gesture) => {
      const g = box.current.geometry;
      if (!g || drag.held) return;
      const along = dragTravel(g, gesture.dx, gesture.dy);
      if (!drag.moved) {
        if (Math.hypot(gesture.dx, gesture.dy) < TOUCH_SLOP) return;
        drag.moved = true;
        // Start from here, not from the touch-down point: the ring does not jump by the slop.
        drag.slip = along;
        clearTimer();
      }
      const value = drag.base + along - drag.slip;
      travel.setValue(value);
      leanX.setValue(clamp(gesture.dx / 240, -1, 1));
      leanY.setValue(clamp(gesture.dy / 240, -1, 1));
      drag.trail.push({at: event.nativeEvent.timestamp, value});
      if (drag.trail.length > 24) drag.trail.shift();
    },
    onPanResponderRelease: (_event, gesture) => finish(gesture, false),
    onPanResponderTerminate: (_event, gesture) => finish(gesture, true),
  });
  /** Drops a pending long press (the view is going away). */
  return {panHandlers: responder.panHandlers, cancel: clearTimer};
}

/** Puts a value on the native driver now, where it is, so the first drag is applied natively like every later one. */
const makeNative = (value: Animated.Value, at: number) => Animated.timing(value, {toValue: at, duration: 0, useNativeDriver: true}).start();

export function OrbitDesktop({apps, initials, sections, width, height, focusKey, active, mix, text, emptyText, onLaunch, onMenu, onFocus}: {
  /** Apps in index order (by initial, then name), with each one's initial and the sections of the letter rail. */
  apps: readonly HomeApp[]; initials: readonly string[]; sections: readonly AppSection[];
  /** This view's own size, dp. Given by the page, so the ring is drawn in the first frame instead of after a layout pass. */
  width: number; height: number;
  /** The app to rest on when first shown. */
  focusKey?: string;
  /** This is the mode on screen: it takes touches and ticks. */
  active: boolean;
  /** The mode switch, 0 (grid) to 1 (deck): the ring unfolds out of its focus as it arrives. */
  mix: Animated.Value;
  text: LiveHomeCopy; emptyText: string;
  onLaunch: (app: HomeApp) => void; onMenu: (target: MenuTarget) => void;
  /** The ring came to rest on this app. */
  onFocus: (app: HomeApp) => void;
}) {
  const count = apps.length;
  const geometry = useMemo(() => (count > 0 && width > RAIL && height > 0 ? deckGeometry(width - RAIL, height, count) : null), [width, height, count]);
  const [store] = useState(createCentreStore);
  const [travel] = useState(() => new Animated.Value(0));
  const [leanX] = useState(() => new Animated.Value(0));
  const [leanY] = useState(() => new Animated.Value(0));
  const bloom = useMemo(() => mix.interpolate({inputRange: [0, 1], outputRange: [0, 1], extrapolate: 'clamp'}), [mix]);
  const stageRef = useRef<ViewRef>(null);

  const box = useRef<DeckBox>({apps, geometry, active, onLaunch, onMenu, onFocus, position: 0, key: focusKey, origin: {x: 0, y: 0}});
  useLayoutEffect(() => { box.current = {...box.current, apps, geometry, active, onLaunch, onMenu, onFocus}; });

  // Rest on the app that was focused (or the saved one) whenever the list or the stage changes.
  useLayoutEffect(() => {
    if (!geometry) return;
    const state = box.current;
    const found = state.key ? apps.findIndex(app => appKey(app) === state.key) : -1;
    const index = found >= 0 ? found : clamp(appAt(store.get(), count), 0, count - 1);
    state.key = appKey(apps[index]);
    state.position = index * geometry.slot;
    travel.stopAnimation();
    travel.setValue(state.position);
    makeNative(travel, state.position);
    store.set(index);
  }, [apps, geometry, count, travel, store]);

  // Follow the ring from native: where it is, and which slot is nearest (the only thing a spin tells React).
  useEffect(() => {
    if (!geometry) return;
    const id = travel.addListener(({value}) => {
      const state = box.current;
      state.position = value;
      const next = Math.round(value / geometry.slot);
      if (next === store.get()) return;
      state.key = appKey(apps[appAt(next, count)]);
      store.set(next);
      if (state.active) tick();
    });
    return () => travel.removeListener(id);
  }, [travel, store, geometry, apps, count]);

  // Listened to, the lean values keep their JavaScript copies current too.
  useEffect(() => {
    makeNative(leanX, 0); makeNative(leanY, 0);
    const x = leanX.addListener(() => {}), y = leanY.addListener(() => {});
    return () => { leanX.removeListener(x); leanY.removeListener(y); };
  }, [leanX, leanY]);

  const rested = useCallback(() => {
    const state = box.current;
    const app = state.apps[appAt(store.get(), state.apps.length)];
    if (app) state.onFocus(app);
  }, [store]);

  const settle = useCallback((rest: number) => {
    Animated.spring(travel, {toValue: rest, ...motion.settle, useNativeDriver: true}).start(({finished}) => { if (finished) rested(); });
  }, [travel, rested]);

  /** Turn the short way round to the slot showing app `index`. */
  const seek = useCallback((index: number) => {
    const {geometry: g, position, apps: list} = box.current;
    if (!g || list.length === 0) return;
    const slot = nearestSlot(position / g.slot, index, list.length);
    Animated.spring(travel, {toValue: slot * g.slot, ...motion.seek, overshootClamping: true, useNativeDriver: true}).start(({finished}) => { if (finished) rested(); });
  }, [travel, rested]);

  const measure = useCallback(() => {
    stageRef.current?.measureInWindow((x, y) => { box.current.origin = {x, y}; });
  }, []);

  const actions = useRef<DeckActions>({settle, seek, measure});
  useLayoutEffect(() => { actions.current = {settle, seek, measure}; });
  // The responder's callbacks read the boxes only while a gesture runs, never during render.
  // eslint-disable-next-line react-hooks/refs
  const [responder] = useState(() => createDeckResponder(box, store, {travel, leanX, leanY}, {
    settle: rest => actions.current.settle(rest), seek: index => actions.current.seek(index), measure: () => actions.current.measure(),
  }));
  useEffect(() => () => responder.cancel(), [responder]);

  // Leaving this mode brings a ring left between two cards to rest.
  useEffect(() => {
    if (!active && geometry) settle(Math.round(box.current.position / geometry.slot) * geometry.slot);
  }, [active, geometry, settle]);

  return <View ref={stageRef} collapsable={false} style={styles.fill} onLayout={measure} pointerEvents={active ? 'auto' : 'none'}>
    {geometry ? <>
      <DeckScene store={store} apps={apps} initials={initials} geometry={geometry} travel={travel} bloom={bloom} leanX={leanX} leanY={leanY} onActivate={onLaunch}/>
      {/* On a short stage the focused card reaches the caption's place; the card carries the name by itself then. */}
      {geometry.focus.y + geometry.card.height / 2 + CAPTION_ROOM <= geometry.height ? <DeckCaption store={store} apps={apps} initials={initials}/> : null}
      <View testID="live-home-deck" style={styles.touch} {...responder.panHandlers}/>
      <LetterRail store={store} apps={apps} initials={initials} sections={sections} height={geometry.height} onSeek={seek} hint={text.letters}/>
    </> : <Text style={[label(emptyText, 14), styles.empty]}>{emptyText}</Text>}
  </View>;
}

const styles = StyleSheet.create({
  fill: {flex: 1},
  touch: {position: 'absolute', left: 0, top: 0, bottom: 0, right: RAIL},
  empty: {marginTop: 48, textAlign: 'center', color: tone.ink64},

  // Under every card, whatever their drawing order.
  orbit: {position: 'absolute', zIndex: -9_000_000, borderWidth: 1.5, borderStyle: 'dashed', borderColor: tone.ink24},

  card: {position: 'absolute'},
  plate: {...StyleSheet.absoluteFill, borderRadius: radius.card, backgroundColor: tone.inkGlass, boxShadow: shadow.focus, paddingHorizontal: 14, paddingTop: 13, paddingBottom: 15, justifyContent: 'space-between'},
  cardHead: {flexDirection: 'row', justifyContent: 'space-between'},
  cardOrder: {color: tone.onInk48},
  cardInitial: {color: tone.onInk24},
  cardIcon: {...StyleSheet.absoluteFill, alignItems: 'center', justifyContent: 'center'},
  iconLift: {boxShadow: shadow.tile},
  cardName: {textAlign: 'center', color: tone.onInk},
  sheenClip: {...StyleSheet.absoluteFill, borderRadius: radius.card, overflow: 'hidden'},
  sheen: {position: 'absolute', backgroundImage: 'linear-gradient(90deg, rgba(255,255,255,0) 0%, rgba(255,255,255,0.16) 50%, rgba(255,255,255,0) 100%)'},

  caption: {position: 'absolute', left: 20, bottom: 2, right: RAIL + 196},
  captionMeta: {flexDirection: 'row', alignItems: 'center', marginBottom: 5},
  captionInitial: {marginLeft: 8, color: tone.ink24},
  captionChinese: {fontFamily: 'TakuChineseMedium', letterSpacing: 0, fontSize: 27, lineHeight: 34},
  ember: {width: 5, height: 5, borderRadius: 3, marginRight: 7, backgroundColor: tone.ember},

  rail: {position: 'absolute', right: 0, top: 0, width: RAIL},
  railRow: {flexDirection: 'row', alignItems: 'center', justifyContent: 'center'},
  railLetter: {fontFamily: 'TakuCode', fontSize: 9.5, lineHeight: 12, color: tone.ink48, includeFontPadding: false, textShadowColor: tone.halo, textShadowRadius: 4},
  railLetterOn: {color: tone.ink, fontSize: 11},
  railMark: {position: 'absolute', left: 3, width: 4, height: 4, borderRadius: 2, backgroundColor: tone.ember},
  railBubble: {position: 'absolute', right: RAIL + 8, width: 52, height: 52, borderRadius: 26, alignItems: 'center', justifyContent: 'center', backgroundColor: tone.ink, boxShadow: shadow.dock},
  railBubbleText: {fontFamily: 'TakuDisplay', fontSize: 24, lineHeight: 28, color: tone.paper, includeFontPadding: false},
});
