/**
 * The resident live island (Living OS): a compact capsule just below the status bar that grows into a small card on
 * a tap. Registered as `LiveIsland` (index.ts) and hosted by native's island band window (modules/taku-agent
 * liveshell/island/LiveIslandLauncher.kt): 240 dp, starting at the status bar's bottom edge (the status bar window is
 * layered above the band and would cover and swallow taps on anything inside it; overlay/BandPlacement.kt), and
 * pass-through except for what this root claims. Everything here is in band coordinates.
 *
 * - Content: the live data bus topic `island` (islandModel.ts). An Agent moves it with `livedata/set` and never
 *   touches this code for a new flight or a new countdown; it rewrites this file (`liveui/write`) only to change how
 *   the island looks.
 * - Touch: compact claims only the capsule; expanded claims the band. A tap outside the band (native `outside`), any
 *   native release, or [AUTO_COLLAPSE_MS] without a touch folds it and hands the touches back. A compact capsule
 *   released by an outside tap claims itself again at once (islandModel.ts createIslandClaim).
 * - Safety: the first frame reports ready (the launcher's 1.5 s watchdog); a render error or an uncaught JS error
 *   reports a fault, and native removes the window and trips the island's breaker.
 */
import React, {Component, useCallback, useEffect, useMemo, useRef, useState, type ReactNode} from 'react';
import {Pressable, StyleSheet, Text, View, useWindowDimensions} from 'react-native';
import {useHotBundleFirstFrame} from '../native/hotBundle';
import {accent, island, radius, spacing, surface, text, type} from './designTokens';
import {AUTO_COLLAPSE_MS, ISLAND_TOPIC, createIslandClaim, decodeIslandContent, nextMode, regionsFor, type IslandMode, type IslandTone} from './islandModel';
import {islandWindow} from './liveShellNative';
import {createRegionLease, installOverlayFaultGuard, type ErrorUtilsLike, type OverlayWindow} from './OverlayWindowBridge';
import {useLiveData} from './useLiveData';

const TONE: Record<IslandTone, string> = {
  neutral: text.onDark.secondary, live: accent.live, warn: accent.warn, alert: accent.alert, info: accent.info,
};

class IslandErrorBoundary extends Component<{window: OverlayWindow; children: ReactNode}, {failed: boolean}> {
  state = {failed: false};
  static getDerivedStateFromError() { return {failed: true}; }
  componentDidCatch(error: unknown) {
    this.props.window.reportFault(`render:${error instanceof Error ? error.name : typeof error}`);
  }
  render() { return this.state.failed ? null : this.props.children; }
}

export function LiveIsland({window}: {window: OverlayWindow}) {
  const raw = useLiveData(ISLAND_TOPIC, null);
  const content = useMemo(() => decodeIslandContent(raw), [raw]);
  const {width} = useWindowDimensions();
  // Only whether the card is open is state; hidden vs compact follows the content.
  const [expanded, setExpanded] = useState(false);
  const mode: IslandMode = !content ? 'hidden' : expanded ? 'expanded' : 'compact';
  const claim = useMemo(() => createIslandClaim(createRegionLease(window), () => setExpanded(false)), [window]);
  const collapseTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const has = !!content;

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
  // The claim always follows the mode.
  useEffect(() => { claim.follow(mode, regionsFor(mode, content, width)); }, [claim, mode, content, width]);
  useEffect(() => {
    if (collapseTimer.current) clearTimeout(collapseTimer.current);
    collapseTimer.current = mode === 'expanded' ? setTimeout(() => setExpanded(nextMode('expanded', 'timeout', has) === 'expanded'), AUTO_COLLAPSE_MS) : null;
    return () => { if (collapseTimer.current) clearTimeout(collapseTimer.current); };
  }, [mode, has]);

  const tap = useCallback(() => setExpanded(open => nextMode(open ? 'expanded' : 'compact', 'tap', has) === 'expanded'), [has]);
  const fold = useCallback(() => setExpanded(false), []);

  if (!content || mode === 'hidden') return <View style={styles.root} pointerEvents="none"/>;
  const tone = TONE[content.tone];
  return (
    <View style={styles.root} pointerEvents="box-none">
      {mode === 'expanded' && <Pressable accessibilityLabel="Fold" style={StyleSheet.absoluteFill} onPress={fold}/>}
      <Pressable accessibilityRole="button" accessibilityState={{expanded: mode === 'expanded'}} onPress={tap}
        style={mode === 'expanded' ? styles.card : styles.capsule}>
        <View style={styles.row}>
          <View style={[styles.dot, {backgroundColor: tone}]}/>
          <Text numberOfLines={1} style={[styles.title, mode === 'expanded' && styles.titleExpanded]}>{content.title}</Text>
          {content.value && <Text style={[styles.value, {color: tone}]}>{content.value}</Text>}
        </View>
        {content.progress !== null && <View style={styles.track}><View style={[styles.fill, {width: `${content.progress * 100}%`, backgroundColor: tone}]}/></View>}
        {mode === 'expanded' && content.rows.map(row => (
          <View key={row.label} style={styles.detail}>
            <Text style={styles.label}>{row.label}</Text>
            <Text style={styles.detailValue}>{row.value}</Text>
          </View>
        ))}
      </Pressable>
    </View>
  );
}

export default function LiveIslandRoot() {
  useHotBundleFirstFrame();
  return (
    <IslandErrorBoundary window={islandWindow}>
      <LiveIsland window={islandWindow}/>
    </IslandErrorBoundary>
  );
}

const styles = StyleSheet.create({
  root: {flex: 1, alignItems: 'center', backgroundColor: 'transparent'},
  capsule: {
    marginTop: island.top, minHeight: island.compact.height, minWidth: island.compact.minWidth, maxWidth: island.compact.maxWidth,
    paddingHorizontal: spacing.md, justifyContent: 'center', borderRadius: radius.pill, backgroundColor: surface.black,
  },
  card: {
    marginTop: island.top, alignSelf: 'stretch', marginHorizontal: island.expanded.side, maxHeight: island.expanded.maxHeight,
    padding: spacing.md, gap: spacing.sm, borderRadius: radius.card, backgroundColor: surface.black,
  },
  row: {flexDirection: 'row', alignItems: 'center', gap: spacing.sm},
  dot: {width: 8, height: 8, borderRadius: 4},
  title: {...type.caption, flexShrink: 1, color: text.onDark.primary},
  titleExpanded: {...type.bodyLg, color: text.onDark.primary},
  value: {...type.caption, fontVariant: ['tabular-nums']},
  track: {height: 3, borderRadius: 2, overflow: 'hidden', backgroundColor: 'rgba(255,255,255,0.16)'},
  fill: {height: 3},
  detail: {flexDirection: 'row', justifyContent: 'space-between'},
  label: {...type.body, color: text.onDark.secondary},
  detailValue: {...type.body, color: text.onDark.primary, fontVariant: ['tabular-nums']},
});
