/**
 * `LiveSysAppsRoot`: one React surface for Taku's own system tools — Clock, Calculator, Files (read-
 * only) and Live settings — with a shared tab bar and the lock canvas's theme tokens, so a hot bundle
 * restyles all of them at once. The host opens it with an initial `route` (./sysAppsRoute). A render
 * error asks the host for its native fallback instead of taking down the shared React runtime.
 */
import React, {useCallback, useEffect, useRef, useState} from 'react';
import {BackHandler, Pressable, StatusBar, StyleSheet, Text, View} from 'react-native';
import {useLocales} from 'expo-localization';
import {languageFor, type Language} from '../i18n';
import {useHotBundleFirstFrame} from '../native/hotBundle';
import SysAppsProgram from '../livemdx/SysApps';
import CalcApp from './CalcApp';
import ClockApp from './ClockApp';
import FilesApp from './FilesApp';
import {LIVE_COPY} from './liveCopy';
import {lockCanvas, sysApps} from './liveAppsNative';
import {DEFAULT_LOCK_THEME, type LockCanvasBridge, type LockTheme} from './LockCanvasBridge';
import {tokensFor} from './liveTokens';
import SettingsApp from './SettingsApp';
import {SYS_APPS, back, initialRoute, navigate, type SysApp} from './sysAppsRoute';
import type {SysAppsBridge} from './SysAppsBridge';

/** Initial props of the `LiveSysAppsRoot` surface, in dp. */
export interface LiveSysAppsProps {
  route?: string;
  topInset?: number;
  bottomInset?: number;
}

export default function LiveSysAppsRoot(props: LiveSysAppsProps) {
  useHotBundleFirstFrame();
  const language = languageFor(useLocales()[0]?.languageTag);
  return <SysAppsBoundary bridge={sysApps}>
    <SysApps {...props} bridge={sysApps} lock={lockCanvas} language={language}/>
  </SysAppsBoundary>;
}

export function SysApps({route, topInset = 24, bottomInset = 16, bridge, lock, language}: LiveSysAppsProps & {bridge: SysAppsBridge; lock: LockCanvasBridge; language: Language}) {
  const text = LIVE_COPY[language];
  const [nav, setNav] = useState(() => initialRoute(route));
  const [theme, setTheme] = useState<LockTheme>(DEFAULT_LOCK_THEME);
  const t = tokensFor(theme);
  const filesBack = useRef<(() => boolean) | null>(null);

  useEffect(() => {
    let live = true;
    lock.getTheme().then(saved => { if (live) setTheme(saved); }).catch(() => undefined);
    const sub = lock.onThemeChanged(setTheme);
    return () => { live = false; sub.remove(); };
  }, [lock]);

  useEffect(() => {
    const frame = requestAnimationFrame(() => bridge.reportReady());
    return () => cancelAnimationFrame(frame);
  }, [bridge]);

  // Back: Files walks up its folders first, then the tool history; an empty history goes to the host.
  const navRef = useRef(nav);
  useEffect(() => { navRef.current = nav; }, [nav]);
  const onBack = useCallback(() => {
    if (navRef.current.app === 'files' && filesBack.current?.()) return true;
    const result = back(navRef.current);
    if (result.handled) setNav(result.state);
    return result.handled;
  }, []);
  useEffect(() => {
    const sub = BackHandler.addEventListener('hardwareBackPress', onBack);
    return () => sub.remove();
  }, [onBack]);

  const go = (app: SysApp) => setNav(n => navigate(n, app));

  const activeTool = <>
    {nav.app === 'clock' ? <ClockApp t={t} text={text}/> : null}
    {nav.app === 'calc' ? <CalcApp t={t} text={text} bridge={bridge}/> : null}
    {nav.app === 'files' ? <FilesApp t={t} text={text} bridge={bridge} backRef={filesBack}/> : null}
    {nav.app === 'settings' ? <SettingsApp t={t} text={text} bridge={bridge} lock={lock} theme={theme}/> : null}
  </>;

  return <View style={[styles.root, {backgroundColor: t.page, paddingTop: topInset}]} testID="live-sys-apps">
    <StatusBar barStyle={t.statusBar}/>
    {SysAppsProgram ? (
      <View style={{flex: 1, paddingBottom: bottomInset}}>
        <SysAppsProgram app={nav.app} apps={SYS_APPS} go={go} onBack={onBack} activeTool={activeTool}
          bridge={bridge} lock={lock} text={text} tokens={t} language={language} theme={theme} />
      </View>
    ) : <>
      <Text style={[styles.title, {color: t.ink}]} accessibilityRole="header">{text[`tab_${nav.app}`]}</Text>
      <View style={styles.body}>
        {activeTool}
      </View>
      <View style={[styles.tabs, {borderColor: t.hairline, paddingBottom: bottomInset}]} accessibilityRole="tablist">
        {SYS_APPS.map(app => {
          const selected = app === nav.app;
          return <Pressable key={app} accessibilityRole="tab" accessibilityState={{selected}} testID={`live-tab-${app}`}
            onPress={() => go(app)} style={styles.tab}>
            <View style={[styles.tabMark, {backgroundColor: selected ? t.accent : 'transparent'}]}/>
            <Text style={[styles.tabText, {color: selected ? t.ink : t.secondary, fontWeight: selected ? '700' : '500'}]}>{text[`tab_${app}`]}</Text>
          </Pressable>;
        })}
      </View>
    </>}
  </View>;
}

class SysAppsBoundary extends React.Component<{bridge: SysAppsBridge; children: React.ReactNode}, {failed: boolean}> {
  state = {failed: false};

  static getDerivedStateFromError() { return {failed: true}; }

  componentDidCatch(error: unknown) {
    console.warn('LiveSysAppsRoot: render failed, asking the host for the native tools', error);
    void this.props.bridge.requestGoldenFallback('sys-apps', 'render-error');
  }

  render() { return this.state.failed ? null : this.props.children; }
}

const styles = StyleSheet.create({
  root: {flex: 1},
  title: {fontSize: 32, fontWeight: '700', letterSpacing: -0.8, paddingHorizontal: 20, marginBottom: 16},
  body: {flex: 1, paddingHorizontal: 20},
  tabs: {flexDirection: 'row', borderTopWidth: StyleSheet.hairlineWidth, paddingTop: 6},
  tab: {flex: 1, alignItems: 'center', paddingVertical: 6},
  tabMark: {width: 18, height: 3, marginBottom: 6},
  tabText: {fontSize: 13},
});
