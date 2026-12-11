/**
 * The 2D desktop: a quiet four-column grid under the masthead. It scrolls in the band between the
 * header and the floating dock and dissolves into both (a progressive blur and fade on Android 13+,
 * a plain clip elsewhere), so the dock and Home's AI entry strip below it always sit on clear
 * wallpaper. A tap opens an app; a long press brings up its menu.
 */
import React, {useMemo, useRef} from 'react';
import {Platform, ScrollView, StyleSheet, Text, View, type ViewStyle} from 'react-native';
import {EdgeBlur} from '../native/EdgeBlur';
import type {HomeApp} from './homeBridgeContract';
import {gridMetrics} from './liveHomeGrid';
import {AppIcon, PressScale, measureAnchor, type MenuTarget} from './LiveHomeParts';
import {label, tone} from './liveHomeTheme';

/** How far the grid's top and bottom edges dissolve, dp. */
const EDGE_FADE = 22;

/** The phone dissolves the edges in EdgeBlur; a browser does the fade with a mask, so the off-device preview shows the same edges. */
const webFade = Platform.OS === 'web'
  ? ({maskImage: `linear-gradient(to bottom, transparent 0px, #000 ${EDGE_FADE}px, #000 calc(100% - ${EDGE_FADE}px), transparent 100%)`} as ViewStyle) : null;

type ViewRef = React.ComponentRef<typeof View>;

const GridTile = React.memo(function GridTile({app, cell, icon, gap, onLaunch, onMenu}: {
  app: HomeApp; cell: number; icon: number; gap: number; onLaunch: (app: HomeApp) => void; onMenu: (target: MenuTarget) => void;
}) {
  const iconRef = useRef<ViewRef>(null);
  return <PressScale accessibilityLabel={app.label} style={{width: cell, marginBottom: gap}}
    onPress={() => onLaunch(app)} onLongPress={() => measureAnchor(iconRef.current, anchor => onMenu({app, anchor, icon: anchor}))}>
    <View ref={iconRef} collapsable={false}><AppIcon app={app} size={icon}/></View>
    <Text numberOfLines={1} style={[label(app.label, 12), styles.name]}>{app.label}</Text>
  </PressScale>;
});

export function GridDesktop({apps, width, height, emptyText, onLaunch, onMenu}: {
  apps: readonly HomeApp[];
  /** This view's own size, dp: the band between the header and the dock. */
  width: number; height: number;
  /** What to say when there is nothing to show (no apps, or nothing matches the search). */
  emptyText: string;
  onLaunch: (app: HomeApp) => void; onMenu: (target: MenuTarget) => void;
}) {
  const metrics = useMemo(() => gridMetrics(width), [width]);
  return <EdgeBlur style={[styles.fill, webFade]} topSharp={EDGE_FADE} topFull={0} bottomSharp={Math.max(0, height - EDGE_FADE)} bottomFull={height} sigma={8} fade>
    <ScrollView testID="live-home-grid" style={styles.fill} showsVerticalScrollIndicator={false} keyboardShouldPersistTaps="handled" keyboardDismissMode="on-drag"
      contentContainerStyle={{paddingTop: EDGE_FADE, paddingBottom: EDGE_FADE, paddingHorizontal: metrics.side}}>
      {apps.length === 0 ? <Text style={[label(emptyText, 14), styles.empty]}>{emptyText}</Text> : null}
      <View style={styles.grid}>
        {apps.map(app => <GridTile key={`${app.packageName}/${app.activityName}`} app={app} cell={metrics.cell} icon={metrics.icon} gap={metrics.gap}
          onLaunch={onLaunch} onMenu={onMenu}/>)}
      </View>
    </ScrollView>
  </EdgeBlur>;
}

const styles = StyleSheet.create({
  fill: {flex: 1},
  grid: {flexDirection: 'row', flexWrap: 'wrap'},
  name: {marginTop: 7, maxWidth: '90%', color: tone.ink80, textAlign: 'center', textShadowColor: tone.halo, textShadowRadius: 5, textShadowOffset: {width: 0, height: 1}},
  empty: {marginTop: 48, textAlign: 'center', color: tone.ink64},
});
