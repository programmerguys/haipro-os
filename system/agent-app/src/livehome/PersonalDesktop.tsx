import AsyncStorage from '@react-native-async-storage/async-storage';
import React, {createContext, useCallback, useContext, useEffect, useMemo, useState} from 'react';
import {AppState, FlatList, Image, Modal, Pressable, StyleSheet, Text, ToastAndroid, View} from 'react-native';
import {safeArea, surface, text, touch} from '../liveshell/designTokens';
import {appKey, home, type HomeApp} from './HomeBridge';
import {desktopApps, desktopStore, type DesktopProps, type ShortcutProps} from './desktopContract';

type Props = {
  Program: React.ComponentType<DesktopProps> & {ownsCanvas?: boolean};
  scope: string;
  topInset?: number;
  bottomInset?: number;
  wallpaper?: string;
};

type Launcher = {
  catalog: readonly HomeApp[];
  launch: (app: HomeApp) => void;
  wallpaper?: string;
};

const LauncherContext = createContext<Launcher | null>(null);

function Wallpaper({style}: React.ComponentProps<DesktopProps['Wallpaper']>) {
  const uri = useContext(LauncherContext)?.wallpaper;
  if (!uri) return null;
  return <Image accessible={false} accessibilityElementsHidden importantForAccessibility="no-hide-descendants"
    pointerEvents="none" source={{uri}} resizeMode="cover" fadeDuration={0} style={[StyleSheet.absoluteFill, style]} />;
}

function Shortcut({id, label: customLabel, size = 52, tone = 'dark'}: ShortcutProps) {
  const launcher = useContext(LauncherContext);
  const [failedUri, setFailedUri] = useState<string | null>(null);
  const app = launcher?.catalog.find(entry => entry.packageName === id);
  if (!launcher || !app) return null;
  const label = customLabel?.trim() || app.label || id;
  const side = Number.isFinite(size) ? Math.max(40, Math.min(64, Math.round(size))) : 52;
  const uri = app.iconUri;
  return <Pressable accessible accessibilityLabel={label} accessibilityRole="button"
    onPress={() => launcher.launch(app)}
    style={({pressed}) => [styles.shortcut, {width: side + 16}, pressed && styles.pressed]}>
    <View style={[styles.plate, {width: side, height: side, borderRadius: Math.round(side * 0.3)}]}>
      {uri && uri !== failedUri
        ? <Image accessible={false} fadeDuration={0} source={{uri}} resizeMode="contain"
            onError={() => setFailedUri(uri)} style={StyleSheet.absoluteFill} />
        : <Text accessible={false} style={[styles.letter, {fontSize: Math.round(side * 0.46)}]}>{Array.from(label)[0]}</Text>}
    </View>
    <Text numberOfLines={1} style={[styles.caption, tone === 'dark' ? styles.dark : styles.light]}>{label}</Text>
  </Pressable>;
}

/** Changing the onboarding identity unmounts all previous data and local UI state together. */
export default function PersonalDesktop(props: Props) {
  return <Session key={props.scope} {...props} />;
}

function Session({Program, scope, topInset = safeArea.top, bottomInset = safeArea.bottom, wallpaper}: Props) {
  const store = useMemo(() => desktopStore(AsyncStorage, scope), [scope]);
  const [data, setData] = useState<DesktopProps['data'] | null>(null);
  const [catalog, setCatalog] = useState<HomeApp[]>([]);
  const [drawer, setDrawer] = useState(false);
  const apps = useMemo(() => desktopApps(catalog), [catalog]);

  useEffect(() => {
    let active = true;
    store.read().then(value => {
      if (active) setData(value);
    }, () => {
      if (active) home.requestNativeFallback('desktop-storage-unavailable');
    });
    return () => { active = false; };
  }, [store]);

  useEffect(() => {
    if (!home.native) return;
    let active = true;
    let request = 0;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const refresh = async (attempt = 0) => {
      const id = ++request;
      clearTimeout(timer);
      const list = await home.listApps();
      if (!active || id !== request) return;
      if (list.length) setCatalog(list);
      else if (attempt < 3) timer = setTimeout(() => void refresh(attempt + 1), 1000);
      else home.requestNativeFallback('desktop-catalog-unavailable');
    };
    void refresh();
    const packages = home.onPackagesChanged(() => void refresh());
    const foreground = AppState.addEventListener('change', state => {
      if (state === 'active') void refresh();
    });
    return () => {
      active = false;
      clearTimeout(timer);
      packages.remove();
      foreground.remove();
    };
  }, []);

  const ready = data !== null && catalog.length > 0;
  useEffect(() => {
    if (!ready) return;
    const frame = requestAnimationFrame(() => home.reportReady());
    return () => cancelAnimationFrame(frame);
  }, [ready]);

  const saveData = useCallback<DesktopProps['saveData']>(async next => {
    const stored = await store.write(next);
    if (stored) setData(stored);
    return stored !== null;
  }, [store]);
  const openAllApps = useCallback(() => setDrawer(true), []);
  const launch = useCallback(async (app?: HomeApp) => {
    if (app && (await home.launchApp(app.packageName, app.activityName)).ok) {
      setDrawer(false);
    } else {
      ToastAndroid.show('无法打开这个应用，请换一个。', ToastAndroid.SHORT);
      setDrawer(true);
    }
  }, []);
  const openApp = useCallback((name: string) => {
    void launch(catalog.find(item => item.packageName === name));
  }, [catalog, launch]);
  const launcher = useMemo<Launcher>(() => ({
    catalog,
    launch,
    wallpaper: wallpaper || 'asset:/feed/home/wallpaper.jpg',
  }), [catalog, launch, wallpaper]);

  if (!ready || !data) return null;
  // Whole-document programs own every pixel inside system insets. The app
  // drawer is a callable service; the document chooses its visible trigger.
  const ownsCanvas = Program.ownsCanvas === true;
  return (
    <View style={styles.root}>
      <LauncherContext.Provider value={launcher}>
        <Program Shortcut={Shortcut} Wallpaper={Wallpaper} apps={apps} openApp={openApp} openAllApps={openAllApps}
          data={data} saveData={saveData} topInset={topInset} bottomInset={ownsCanvas ? bottomInset : bottomInset + touch} />
      </LauncherContext.Provider>
      {!ownsCanvas && <Pressable accessibilityRole="button" onPress={openAllApps} style={[styles.trigger, {bottom: bottomInset}]}>
        <Text style={styles.label}>全部应用</Text>
      </Pressable>}
      <Modal visible={drawer} onRequestClose={() => setDrawer(false)} animationType="fade">
        <View style={styles.sheet}>
          <View style={styles.header}>
            <Text accessibilityRole="header" style={styles.heading}>全部应用</Text>
            <Pressable accessibilityRole="button" style={styles.action} onPress={() => setDrawer(false)}>
              <Text style={styles.name}>关闭</Text>
            </Pressable>
          </View>
          <FlatList data={catalog} keyExtractor={appKey} renderItem={({item}) => (
            <Pressable accessibilityRole="button" onPress={() => void launch(item)} style={styles.row}>
              {item.iconUri ? <Image source={{uri: item.iconUri}} style={styles.icon} /> : null}
              <Text style={styles.name}>{item.label}</Text>
            </Pressable>
          )} />
          <Pressable accessibilityRole="button" style={styles.action}
            onPress={() => { setDrawer(false); home.requestNativeFallback('desktop-user-choice'); }}>
            <Text style={styles.secondary}>切回系统桌面</Text>
          </Pressable>
        </View>
      </Modal>
    </View>
  );
}

const styles = StyleSheet.create({
  root: {flex: 1},
  shortcut: {alignItems: 'center', paddingVertical: 3, gap: 6, minHeight: touch},
  pressed: {opacity: 0.76, transform: [{scale: 0.96}]},
  plate: {overflow: 'hidden', alignItems: 'center', justifyContent: 'center', backgroundColor: 'rgba(248,250,253,0.92)'},
  letter: {color: text.onLight.primary, includeFontPadding: false, fontWeight: '600'},
  caption: {fontSize: 13, lineHeight: 18, includeFontPadding: false, fontWeight: '500'},
  dark: {color: text.onLight.primary},
  light: {color: text.onDark.primary, textShadowColor: 'rgba(0,0,0,0.35)', textShadowOffset: {width: 0, height: 1}, textShadowRadius: 3},
  trigger: {position: 'absolute', alignSelf: 'center', height: touch, justifyContent: 'center', zIndex: 1},
  label: {fontSize: 13, lineHeight: 20, backgroundColor: '#262725', color: '#fff', paddingHorizontal: 16, paddingVertical: 6, borderRadius: 24},
  sheet: {flex: 1, paddingTop: 40, paddingBottom: 48, paddingHorizontal: 20, backgroundColor: surface.warm},
  header: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', marginBottom: 8},
  heading: {fontSize: 23, lineHeight: 32, fontWeight: '600', color: text.onLight.primary},
  action: {minHeight: touch, minWidth: touch, alignItems: 'center', justifyContent: 'center'},
  name: {fontSize: 16, lineHeight: 24, color: text.onLight.primary, flexShrink: 1},
  row: {minHeight: 60, paddingVertical: 8, gap: 14, flexDirection: 'row', alignItems: 'center'},
  icon: {width: 38, height: 38},
  secondary: {fontSize: 14, lineHeight: 22, color: text.onLight.secondary},
});
