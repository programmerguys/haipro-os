/**
 * `LiveHomeRoot`: the React main desktop page Taku Home hosts when the live desktop is switched on
 * (`files/live_home_surface`, LiveHomeHost.kt). This is the Wave 1 skeleton: a plain 2D app grid over
 * Home's own wallpaper, on the stable `home` contract (./HomeBridge). Wave 2 rebuilds the look on the
 * same contract and layout document.
 *
 * Safety: Home keeps its native desktop on top until `home.reportReady()` (first frame), the top-right
 * button hands the page back to the native desktop at once, and a render error does the same instead of
 * taking down the React runtime the -1 page, feed cards and panels share.
 */
import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {Image, Pressable, ScrollView, StyleSheet, Text, useWindowDimensions, View} from 'react-native';
import {useLocales} from 'expo-localization';
import {languageFor, type Language} from '../i18n';
import {useHotBundleFirstFrame} from '../native/hotBundle';
import {home, type HomeApp, type HomeBridge} from './HomeBridge';
import {arrange, gridMetrics, monogram, normalizeLayout, withOrder, type LiveHomeLayout} from './liveHomeGrid';

/** Initial props of the `LiveHomeRoot` surface (LiveHomeHost.create), in dp. */
export interface LiveHomeProps {
  topInset?: number;
  bottomInset?: number;
}

const copy = {
  en: {native: 'Native desktop', nativeHint: 'Switch Home back to the native desktop', empty: 'No apps yet', failed: 'Launch failed'},
  zh: {native: '切回原生', nativeHint: '把桌面切回原生桌面', empty: '还没有应用', failed: '打开失败'},
} as const;

export default function LiveHomeRoot(props: LiveHomeProps) {
  useHotBundleFirstFrame();
  const language = languageFor(useLocales()[0]?.languageTag);
  return <LiveHomeBoundary bridge={home}>
    <LiveHomeDesktop {...props} bridge={home} language={language}/>
  </LiveHomeBoundary>;
}

export function LiveHomeDesktop({topInset = 65, bottomInset = 150, bridge, language}: LiveHomeProps & {bridge: HomeBridge; language: Language}) {
  const text = copy[language];
  const {width} = useWindowDimensions();
  const metrics = useMemo(() => gridMetrics(width), [width]);
  const [apps, setApps] = useState<HomeApp[] | null>(null);
  const [failed, setFailed] = useState<string | null>(null);
  const layout = useRef<LiveHomeLayout | null>(null);

  const load = useCallback(async () => {
    const [list, saved] = await Promise.all([bridge.listApps(), layout.current ? Promise.resolve(layout.current) : bridge.getLayout()]);
    const current = normalizeLayout(saved);
    const arranged = arrange(list, current);
    const next = withOrder(current, arranged);
    layout.current = next;
    setApps(arranged);
    if (next.order.join('\n') !== current.order.join('\n')) void bridge.saveLayout(next);
  }, [bridge]);

  // The first frame that shows the apps tells Home to lift its native cover (and settles the breaker).
  // Not the first render: an empty grid would flash a bare wallpaper where the desktop was.
  const loaded = apps !== null;
  useEffect(() => {
    if (!loaded) return;
    const frame = requestAnimationFrame(() => bridge.reportReady());
    return () => cancelAnimationFrame(frame);
  }, [bridge, loaded]);

  useEffect(() => {
    // The bridge answers [] / null on failure, so this settles; a throw still shows the (empty) grid.
    load().catch(() => setApps(current => current ?? []));
    const subscription = bridge.onPackagesChanged(() => { void load(); });
    return () => subscription.remove();
  }, [bridge, load]);

  const launch = useCallback(async (app: HomeApp) => {
    const result = await bridge.launchApp(app.packageName, app.activityName);
    setFailed(result.ok ? null : `${app.label}: ${text.failed}`);
  }, [bridge, text.failed]);

  return <View style={styles.root}>
    <Pressable accessibilityRole="button" accessibilityLabel={text.nativeHint} testID="live-home-native"
      onPress={() => bridge.requestNativeFallback('user')} hitSlop={8}
      style={({pressed}) => [styles.native, {top: Math.max(8, topInset - 40)}, pressed && styles.pressed]}>
      <Text style={styles.nativeLabel}>{text.native}</Text>
    </Pressable>
    <ScrollView contentContainerStyle={{paddingTop: topInset, paddingBottom: bottomInset, paddingHorizontal: metrics.side}}>
      {apps && apps.length === 0 ? <Text style={styles.empty}>{text.empty}</Text> : null}
      <View style={styles.grid}>
        {(apps ?? []).map(app => <Pressable key={`${app.packageName}/${app.activityName}`} accessibilityRole="button" accessibilityLabel={app.label}
          onPress={() => { void launch(app); }} onLongPress={() => { void bridge.openAppInfo(app.packageName); }}
          style={({pressed}) => [{width: metrics.cell, marginBottom: metrics.gap}, styles.tile, pressed && styles.pressed]}>
          {app.iconUri
            ? <Image source={{uri: app.iconUri}} style={{width: metrics.icon, height: metrics.icon, borderRadius: metrics.icon * 0.28}}/>
            : <View style={[styles.letter, {width: metrics.icon, height: metrics.icon, borderRadius: metrics.icon * 0.28}]}>
              <Text style={styles.letterText}>{monogram(app.label)}</Text>
            </View>}
          <Text numberOfLines={1} style={styles.label}>{app.label}</Text>
        </Pressable>)}
      </View>
      {failed ? <Text style={styles.failed}>{failed}</Text> : null}
    </ScrollView>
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
  grid: {flexDirection: 'row', flexWrap: 'wrap'},
  tile: {alignItems: 'center'},
  label: {marginTop: 6, maxWidth: '92%', fontSize: 12, color: '#1B1B1B'},
  letter: {alignItems: 'center', justifyContent: 'center', backgroundColor: 'rgba(255,255,255,0.72)'},
  letterText: {fontSize: 18, fontWeight: '600', color: '#1B1B1B'},
  native: {position: 'absolute', right: 16, zIndex: 2, paddingHorizontal: 12, paddingVertical: 6, borderRadius: 14, backgroundColor: 'rgba(27,27,27,0.72)'},
  nativeLabel: {fontSize: 12, fontWeight: '600', color: '#FFFFFF'},
  empty: {textAlign: 'center', color: '#1B1B1B', opacity: 0.6, marginTop: 40},
  failed: {textAlign: 'center', color: '#FF5A1F', marginTop: 8},
  pressed: {opacity: 0.6},
});
