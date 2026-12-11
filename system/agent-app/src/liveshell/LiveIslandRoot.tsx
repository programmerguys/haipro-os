/**
 * The resident live island (Living OS): a flagship obsidian floating capsule just below the status bar that springs
 * open into a structured card on a tap. Registered as `LiveIsland` (index.ts) and hosted by native's island band
 * window (modules/taku-agent liveshell/island/LiveIslandLauncher.kt): 240 dp, starting at the status bar's bottom edge
 * (the status bar window is layered above the band and would cover and swallow taps on anything inside it;
 * overlay/BandPlacement.kt), and pass-through except for what this root claims. Everything here is in band coordinates.
 *
 * - Content: the live data bus topic `island` (islandModel.ts). An Agent moves it with `livedata/set` and never
 *   touches this code for a new flight or a new countdown; it rewrites this file (`liveui/write`) only to change how
 *   the island looks.
 * - Touch: compact claims only the capsule (refined with measured layout dimensions); expanded claims the band. A tap
 *   outside the band (native `outside`), any native release, or [AUTO_COLLAPSE_MS] without a touch folds it and hands
 *   the touches back. A compact capsule released by an outside tap claims itself again at once (createIslandClaim).
 * - Safety: the first frame reports ready (the launcher's 1.5 s watchdog); a render error or an uncaught JS error
 *   reports a fault, and native removes the window and trips the island's breaker.
 */
import React, {Component, useCallback, useEffect, useMemo, useRef, useState, type ReactNode} from 'react';
import {Animated, Easing, Pressable, StyleSheet, Text, View, useWindowDimensions, type LayoutChangeEvent} from 'react-native';
import {useHotBundleFirstFrame} from '../native/hotBundle';
import {accent, island, islandSurface, radius, spacing, text, type} from './designTokens';
import {
  AUTO_COLLAPSE_MS,
  ISLAND_TOPIC,
  createIslandClaim,
  decodeIslandContent,
  nextMode,
  regionsFor,
  type IslandContent,
  type IslandMode,
  type IslandTone,
} from './islandModel';
import {islandWindow} from './liveShellNative';
import {createRegionLease, installOverlayFaultGuard, type ErrorUtilsLike, type OverlayWindow} from './OverlayWindowBridge';
import {useLiveData} from './useLiveData';

type TonePalette = {
  solid: string;
  halo: string;
  tint: string;
  pulse: boolean;
};

const TONE_PALETTE: Record<IslandTone, TonePalette> = {
  neutral: {solid: 'rgba(255,255,255,0.82)', halo: 'rgba(255,255,255,0.18)', tint: 'rgba(255,255,255,0.08)', pulse: false},
  live: {solid: accent.live, halo: 'rgba(52,199,89,0.28)', tint: 'rgba(52,199,89,0.14)', pulse: true},
  warn: {solid: accent.warn, halo: 'rgba(255,159,10,0.28)', tint: 'rgba(255,159,10,0.14)', pulse: true},
  alert: {solid: accent.alert, halo: 'rgba(255,69,58,0.32)', tint: 'rgba(255,69,58,0.16)', pulse: true},
  info: {solid: accent.info, halo: 'rgba(10,132,255,0.28)', tint: 'rgba(10,132,255,0.14)', pulse: true},
};

const SPRING_MOTION = {stiffness: 420, damping: 32, mass: 0.9, useNativeDriver: true} as const;
const PRESS_SPRING = {stiffness: 520, damping: 34, mass: 0.7, useNativeDriver: true} as const;

class IslandErrorBoundary extends Component<{window: OverlayWindow; children: ReactNode}, {failed: boolean}> {
  state = {failed: false};
  static getDerivedStateFromError() { return {failed: true}; }
  componentDidCatch(error: unknown) {
    this.props.window.reportFault(`render:${error instanceof Error ? error.name : typeof error}`);
  }
  render() { return this.state.failed ? null : this.props.children; }
}

function StatusBeacon({palette, badge = false}: {palette: TonePalette; badge?: boolean}) {
  const [pulse] = useState(() => new Animated.Value(0));

  useEffect(() => {
    if (!palette.pulse) {
      pulse.setValue(0);
      return;
    }
    const loop = Animated.loop(
      Animated.sequence([
        Animated.timing(pulse, {toValue: 1, duration: 1150, easing: Easing.inOut(Easing.sin), useNativeDriver: true}),
        Animated.timing(pulse, {toValue: 0, duration: 1150, easing: Easing.inOut(Easing.sin), useNativeDriver: true}),
      ]),
    );
    loop.start();
    return () => { loop.stop(); };
  }, [palette.pulse, pulse]);

  const haloScale = useMemo(() => pulse.interpolate({inputRange: [0, 1], outputRange: [0.88, 1.38]}), [pulse]);
  const haloOpacity = useMemo(() => pulse.interpolate({inputRange: [0, 1], outputRange: [0.68, 0.16]}), [pulse]);

  const core = (
    <View style={styles.beaconBox}>
      <Animated.View
        style={[
          styles.beaconHalo,
          {backgroundColor: palette.halo, opacity: palette.pulse ? haloOpacity : 0.45, transform: [{scale: palette.pulse ? haloScale : 1}]},
        ]}
      />
      <View style={[styles.beaconCore, {backgroundColor: palette.solid}]} />
    </View>
  );

  if (!badge) return core;
  return (
    <View style={[styles.beaconBadge, {backgroundColor: palette.tint, borderColor: palette.halo}]}>
      {core}
    </View>
  );
}

function CompactCapsule({
  content,
  palette,
  onLayout,
}: {
  content: IslandContent;
  palette: TonePalette;
  onLayout: (event: LayoutChangeEvent) => void;
}) {
  return (
    <View style={styles.capsuleShell} onLayout={onLayout}>
      <View style={styles.capsuleInner}>
        <View style={styles.capsuleSpecular} pointerEvents="none" />
        <View style={styles.capsuleRow}>
          <StatusBeacon palette={palette} />
          <Text numberOfLines={1} ellipsizeMode="tail" style={styles.capsuleTitle}>
            {content.title}
          </Text>
          {content.value !== null && (
            <>
              <View style={styles.capsuleDivider} />
              <Text numberOfLines={1} style={[styles.capsuleValue, {color: palette.solid}]}>
                {content.value}
              </Text>
            </>
          )}
        </View>
        {content.progress !== null && (
          <View style={styles.compactTrack} pointerEvents="none">
            <View style={[styles.compactFill, {width: `${Math.round(content.progress * 100)}%`, backgroundColor: palette.solid}]} />
          </View>
        )}
      </View>
    </View>
  );
}

function ExpandedCard({content, palette}: {content: IslandContent; palette: TonePalette}) {
  return (
    <View style={styles.cardShell}>
      <View style={styles.cardInner}>
        <View style={styles.cardSpecular} pointerEvents="none" />
        <View style={styles.cardHeader}>
          <View style={styles.cardTitleGroup}>
            <StatusBeacon palette={palette} badge />
            <Text numberOfLines={1} ellipsizeMode="tail" style={styles.cardTitle}>
              {content.title}
            </Text>
          </View>
          {content.value !== null && (
            <Text numberOfLines={1} style={[styles.cardHeroValue, {color: palette.solid}]}>
              {content.value}
            </Text>
          )}
        </View>
        {content.progress !== null && (
          <View style={styles.cardTrack}>
            <View style={[styles.cardFill, {width: `${Math.round(content.progress * 100)}%`, backgroundColor: palette.solid}]} />
          </View>
        )}
        {content.rows.length > 0 && (
          <>
            <View style={styles.cardDivider} />
            <View style={styles.cardRows}>
              {content.rows.map(row => (
                <View key={row.label} style={styles.detailRow}>
                  <Text numberOfLines={1} style={styles.detailLabel}>{row.label}</Text>
                  <Text numberOfLines={1} ellipsizeMode="tail" style={styles.detailValue}>{row.value}</Text>
                </View>
              ))}
            </View>
          </>
        )}
        <View style={styles.cardFooter} pointerEvents="none">
          <View style={styles.foldHandle} />
        </View>
      </View>
    </View>
  );
}

export function LiveIsland({window}: {window: OverlayWindow}) {
  const raw = useLiveData(ISLAND_TOPIC, null);
  const content = useMemo(() => decodeIslandContent(raw), [raw]);
  const {width} = useWindowDimensions();
  // Only whether the card is open is state; hidden vs compact follows the content.
  const [expanded, setExpanded] = useState(false);
  const contentKey = content ? `${content.title}\u0000${content.value ?? ''}` : '';
  const [measuredCapsule, setMeasuredCapsule] = useState<{key: string; width: number; height: number} | null>(null);
  const activeMeasurement = measuredCapsule && measuredCapsule.key === contentKey ? measuredCapsule : null;
  const mode: IslandMode = !content ? 'hidden' : expanded ? 'expanded' : 'compact';
  const claim = useMemo(() => createIslandClaim(createRegionLease(window), () => setExpanded(false)), [window]);
  const collapseTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const has = !!content;

  // Native-driven spring transitions between hidden / compact / expanded and press tactile feedback.
  const prevMode = useRef<IslandMode>(mode);
  const [transitionAnim] = useState(() => new Animated.Value(1));
  const [pressScale] = useState(() => new Animated.Value(1));

  // First frame on screen: the launcher's watchdog stands down.
  useEffect(() => {
    const frame = requestAnimationFrame(() => { window.reportReady(); });
    return () => cancelAnimationFrame(frame);
  }, [window]);
  useEffect(() => {
    const undo = installOverlayFaultGuard(window, (globalThis as {ErrorUtils?: ErrorUtilsLike}).ErrorUtils);
    return () => { undo(); claim.dispose(); };
  }, [window, claim]);
  // Native let go (outside tap, lease expiry, fault): expanded folds; compact takes its capsule straight back.
  useEffect(() => window.onTouchReleased(reason => claim.released(reason)), [window, claim]);
  // The claim always follows the mode and exact compact capsule dimensions.
  useEffect(() => {
    claim.follow(mode, regionsFor(mode, content, width, mode === 'compact' ? activeMeasurement : null));
  }, [claim, mode, content, width, activeMeasurement]);
  useEffect(() => {
    if (collapseTimer.current) clearTimeout(collapseTimer.current);
    collapseTimer.current = mode === 'expanded'
      ? setTimeout(() => setExpanded(nextMode('expanded', 'timeout', has) === 'expanded'), AUTO_COLLAPSE_MS)
      : null;
    return () => { if (collapseTimer.current) clearTimeout(collapseTimer.current); };
  }, [mode, has]);

  useEffect(() => {
    const from = prevMode.current;
    prevMode.current = mode;
    if (mode === 'hidden' || from === mode) return;
    transitionAnim.setValue(0);
    const anim = Animated.spring(transitionAnim, {toValue: 1, ...SPRING_MOTION});
    anim.start();
    return () => { anim.stop(); };
  }, [mode, transitionAnim]);

  const tap = useCallback(() => setExpanded(open => nextMode(open ? 'expanded' : 'compact', 'tap', has) === 'expanded'), [has]);
  const fold = useCallback(() => setExpanded(false), []);
  const handlePressIn = useCallback(() => {
    Animated.spring(pressScale, {toValue: 0.97, ...PRESS_SPRING}).start();
  }, [pressScale]);
  const handlePressOut = useCallback(() => {
    Animated.spring(pressScale, {toValue: 1, ...PRESS_SPRING}).start();
  }, [pressScale]);
  const handleCapsuleLayout = useCallback((event: LayoutChangeEvent) => {
    const nextW = Math.round(event.nativeEvent.layout.width);
    const nextH = Math.round(event.nativeEvent.layout.height);
    if (!(nextW > 0) || !(nextH > 0)) return;
    setMeasuredCapsule(prev => (
      prev && prev.key === contentKey && prev.width === nextW && prev.height === nextH
        ? prev
        : {key: contentKey, width: nextW, height: nextH}
    ));
  }, [contentKey]);

  if (!content || mode === 'hidden') return <View style={styles.root} pointerEvents="none" />;
  const palette = TONE_PALETTE[content.tone];

  const isExpanded = mode === 'expanded';
  const morphScaleX = transitionAnim.interpolate({
    inputRange: [0, 1],
    outputRange: [isExpanded ? 0.78 : 1.08, 1],
  });
  const morphScaleY = transitionAnim.interpolate({
    inputRange: [0, 1],
    outputRange: [isExpanded ? 0.74 : 0.92, 1],
  });
  const morphTranslateY = transitionAnim.interpolate({
    inputRange: [0, 1],
    outputRange: [isExpanded ? -6 : 2, 0],
  });
  const morphOpacity = transitionAnim.interpolate({
    inputRange: [0, 1],
    outputRange: [isExpanded ? 0.45 : 0.85, 1],
  });

  return (
    <View style={styles.root} pointerEvents="box-none">
      {isExpanded && <Pressable accessibilityLabel="Fold" style={StyleSheet.absoluteFill} onPress={fold} />}
      <Animated.View
        style={[
          isExpanded ? styles.cardMotionWrap : styles.capsuleMotionWrap,
          {
            opacity: morphOpacity,
            transform: [
              {translateY: morphTranslateY},
              {scaleX: morphScaleX},
              {scaleY: morphScaleY},
              {scale: pressScale},
            ],
          },
        ]}
      >
        <Pressable
          accessibilityRole="button"
          accessibilityState={{expanded: isExpanded}}
          onPress={tap}
          onPressIn={handlePressIn}
          onPressOut={handlePressOut}
          style={isExpanded ? styles.cardPressable : styles.capsulePressable}
        >
          {isExpanded ? (
            <ExpandedCard content={content} palette={palette} />
          ) : (
            <CompactCapsule content={content} palette={palette} onLayout={handleCapsuleLayout} />
          )}
        </Pressable>
      </Animated.View>
    </View>
  );
}

export default function LiveIslandRoot() {
  useHotBundleFirstFrame();
  return (
    <IslandErrorBoundary window={islandWindow}>
      <LiveIsland window={islandWindow} />
    </IslandErrorBoundary>
  );
}

const styles = StyleSheet.create({
  root: {flex: 1, alignItems: 'center', backgroundColor: 'transparent'},

  // Motion wrappers carry band positioning; Pressable stays tight to the visual surface.
  capsuleMotionWrap: {marginTop: island.top, alignItems: 'center'},
  cardMotionWrap: {marginTop: island.top, alignSelf: 'stretch', marginHorizontal: island.expanded.side},
  capsulePressable: {alignItems: 'center'},
  cardPressable: {alignSelf: 'stretch'},

  // Compact obsidian capsule
  capsuleShell: {
    height: island.compact.height,
    minWidth: island.compact.minWidth,
    maxWidth: island.compact.maxWidth,
    borderRadius: radius.pill,
    backgroundColor: islandSurface.compactBg,
    borderWidth: 1,
    borderColor: islandSurface.rim,
    boxShadow: islandSurface.shadowCompact,
  },
  capsuleInner: {
    flex: 1,
    borderRadius: radius.pill,
    overflow: 'hidden',
    justifyContent: 'center',
    paddingHorizontal: 14,
  },
  capsuleSpecular: {
    position: 'absolute',
    top: 0,
    left: 20,
    right: 20,
    height: 1,
    backgroundColor: islandSurface.specularTop,
  },
  capsuleRow: {
    flexDirection: 'row',
    alignItems: 'center',
  },
  capsuleTitle: {
    ...type.caption,
    fontFamily: 'TakuBodyMedium',
    fontSize: 13,
    lineHeight: 16,
    letterSpacing: -0.13,
    includeFontPadding: false,
    color: text.onDark.primary,
    marginLeft: 8,
    flexShrink: 1,
  },
  capsuleDivider: {
    width: 1,
    height: 12,
    backgroundColor: islandSurface.rim,
    marginHorizontal: 9,
  },
  capsuleValue: {
    ...type.caption,
    fontFamily: 'TakuDisplay',
    fontSize: 13,
    lineHeight: 16,
    letterSpacing: 0.1,
    includeFontPadding: false,
    fontVariant: ['tabular-nums'],
  },
  compactTrack: {
    position: 'absolute',
    left: 18,
    right: 18,
    bottom: 3,
    height: 2,
    borderRadius: 1,
    overflow: 'hidden',
    backgroundColor: islandSurface.track,
  },
  compactFill: {
    height: 2,
    borderRadius: 1,
  },

  // Breathing status beacon
  beaconBox: {
    width: 14,
    height: 14,
    alignItems: 'center',
    justifyContent: 'center',
  },
  beaconHalo: {
    position: 'absolute',
    width: 14,
    height: 14,
    borderRadius: 7,
  },
  beaconCore: {
    width: 7,
    height: 7,
    borderRadius: 3.5,
  },
  beaconBadge: {
    width: 26,
    height: 26,
    borderRadius: 13,
    borderWidth: 1,
    alignItems: 'center',
    justifyContent: 'center',
  },

  // Expanded obsidian card
  cardShell: {
    alignSelf: 'stretch',
    maxHeight: island.expanded.maxHeight,
    borderRadius: radius.card,
    backgroundColor: islandSurface.expandedBg,
    borderWidth: 1,
    borderColor: islandSurface.rim,
    boxShadow: islandSurface.shadowExpanded,
  },
  cardInner: {
    borderRadius: radius.card,
    overflow: 'hidden',
    paddingTop: spacing.md,
    paddingHorizontal: spacing.md,
    paddingBottom: 10,
    gap: 10,
  },
  cardSpecular: {
    position: 'absolute',
    top: 0,
    left: 28,
    right: 28,
    height: 1,
    backgroundColor: islandSurface.specularTop,
  },
  cardHeader: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: 12,
  },
  cardTitleGroup: {
    flex: 1,
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
  },
  cardTitle: {
    ...type.bodyLg,
    fontFamily: 'TakuBodyMedium',
    fontSize: 16,
    lineHeight: 21,
    letterSpacing: -0.16,
    includeFontPadding: false,
    color: text.onDark.primary,
    flexShrink: 1,
  },
  cardHeroValue: {
    ...type.title,
    fontSize: 23,
    lineHeight: 27,
    letterSpacing: -0.4,
    includeFontPadding: false,
    fontVariant: ['tabular-nums'],
  },
  cardTrack: {
    height: 4,
    borderRadius: 2,
    overflow: 'hidden',
    backgroundColor: islandSurface.track,
  },
  cardFill: {
    height: 4,
    borderRadius: 2,
  },
  cardDivider: {
    height: StyleSheet.hairlineWidth,
    backgroundColor: islandSurface.divider,
  },
  cardRows: {
    gap: 7,
  },
  detailRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: 12,
  },
  detailLabel: {
    ...type.caption,
    fontSize: 13,
    lineHeight: 17,
    includeFontPadding: false,
    color: text.onDark.tertiary,
  },
  detailValue: {
    ...type.caption,
    fontFamily: 'TakuBodyMedium',
    fontSize: 13.5,
    lineHeight: 17,
    includeFontPadding: false,
    color: text.onDark.primary,
    fontVariant: ['tabular-nums'],
    textAlign: 'right',
    flexShrink: 1,
  },
  cardFooter: {
    alignItems: 'center',
    paddingTop: 2,
  },
  foldHandle: {
    width: 28,
    height: 3,
    borderRadius: 1.5,
    backgroundColor: islandSurface.handle,
  },
});
