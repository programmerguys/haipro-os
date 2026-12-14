import AsyncStorage from '@react-native-async-storage/async-storage';
import React, {useCallback, useEffect, useMemo, useState} from 'react';
import {AppState, FlatList, Image, Modal, Pressable, StyleSheet, Text, ToastAndroid, View} from 'react-native';
import {safeArea, surface, text, touch} from '../liveshell/designTokens';
import {appKey, home, type HomeApp} from './HomeBridge';
import {desktopApps, desktopStore, type DesktopProps} from './desktopContract';

type Props = {
  Program: React.ComponentType<DesktopProps>;
  scope: string;
  topInset?: number;
  bottomInset?: number;
};

/** Changing the onboarding identity unmounts all previous data and local UI state together. */
export default function PersonalDesktop(props: Props) {
  return <Session key={props.scope} {...props} />;
}

function Session({Program, scope, topInset = safeArea.top, bottomInset = safeArea.bottom}: Props) {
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

  if (!ready || !data) return null;
  return (
    <View style={styles.root}>
      <Program apps={apps} openApp={openApp} openAllApps={openAllApps} data={data}
        saveData={saveData} topInset={topInset} bottomInset={bottomInset + touch} />
      <Pressable accessibilityRole="button" onPress={openAllApps} style={[styles.trigger, {bottom: bottomInset}]}>
        <Text style={styles.label}>全部应用</Text>
      </Pressable>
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
