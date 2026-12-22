/**
 * The live shell's control center and notification shade (Wave 2B skeleton; the visual design comes later).
 * Registered as `LiveControlCenter` (index.ts) and hosted by native's full-screen overlay window
 * (modules/taku-agent liveshell/overlay/OverlayWindowHost.kt), which passes every touch through to the app beneath
 * except inside what this root claims: while open, the whole window (a tap beside the panel closes it, like the
 * system shade), kept alive by a renewing lease. The panel starts below the status bar, whose own window takes every
 * touch on its strip. Any render error or uncaught JS error releases the claim before anything else happens.
 */
import React, {Component, useCallback, useEffect, useMemo, useState, type ReactNode} from 'react';
import {Pressable, ScrollView, StatusBar, StyleSheet, Text, View, useWindowDimensions} from 'react-native';
import {useLocales} from 'expo-localization';
import {languageFor} from '../i18n';
import {colors, layout} from '../theme';
import {useHotBundleFirstFrame} from '../native/hotBundle';
import ControlsProgram from '../livemdx/Controls';
import {notif, overlay, sys} from './liveShellNative';
import type {NotificationBridge} from './NotificationBridge';
import {createRegionLease, installOverlayFaultGuard, type ErrorUtilsLike, type OverlayWindow} from './OverlayWindowBridge';
import type {QuickKey, SystemControl, ToggleResult, VolumeStream} from './SystemControlBridge';
import {controlCenterRegions, controlCopy, followUp, panelTop, percent, quickTiles, step, visibleNotifications} from './controlCenterModel';

export type LiveShellBridges = {sys: SystemControl; notif: NotificationBridge; overlay: OverlayWindow};

/** A render error releases the overlay's touch claim and draws nothing (the window is pass-through again). */
class OverlayErrorBoundary extends Component<{overlay: OverlayWindow; children: ReactNode}, {failed: boolean}> {
  state = {failed: false};
  static getDerivedStateFromError() { return {failed: true}; }
  componentDidCatch(error: unknown) {
    this.props.overlay.reportFault(`render:${error instanceof Error ? error.name : typeof error}`);
  }
  render() { return this.state.failed ? null : this.props.children; }
}

export function LiveControlCenter({bridges}: {bridges: LiveShellBridges}) {
  const copy = controlCopy(languageFor(useLocales()[0]?.languageTag));
  const [state, setState] = useState(() => bridges.sys.getQuickState());
  const [shade, setShade] = useState(() => bridges.notif.listActive());
  const lease = useMemo(() => createRegionLease(bridges.overlay), [bridges.overlay]);

  useEffect(() => bridges.sys.onQuickStateChanged(setState), [bridges.sys]);
  // First frame on screen: the native host's 1.5 s watchdog (LiveControlCenterLauncher.kt) stands down.
  useEffect(() => {
    const frame = requestAnimationFrame(() => { bridges.overlay.reportReady(); });
    return () => cancelAnimationFrame(frame);
  }, [bridges.overlay]);
  useEffect(() => bridges.notif.onChanged(() => setShade(bridges.notif.listActive())), [bridges.notif]);
  useEffect(() => {
    const errorUtils = (globalThis as {ErrorUtils?: ErrorUtilsLike}).ErrorUtils;
    const undo = installOverlayFaultGuard(bridges.overlay, errorUtils);
    return () => { undo(); lease.dispose(); };
  }, [bridges.overlay, lease]);

  const {width, height} = useWindowDimensions();
  useEffect(() => { lease.claim(controlCenterRegions(width, height)); }, [lease, width, height]);
  const close = useCallback(() => { void bridges.overlay.hide(); }, [bridges.overlay]);
  const top = panelTop(StatusBar.currentHeight);

  const leaveFor = useCallback((result: ToggleResult) => {
    const next = followUp(result);
    if (next.kind === 'settings' && bridges.sys.openSettings(next.action)) void bridges.overlay.hide();
  }, [bridges]);
  const setLevel = useCallback((target: 'brightness' | VolumeStream, value: number | null) => {
    if (value === null) return;
    const result = target === 'brightness' ? bridges.sys.setBrightness(value) : bridges.sys.setVolume(target, value);
    leaveFor(result);
    setState(bridges.sys.getQuickState());
    return result;
  }, [bridges.sys, leaveFor]);

  const toggle = (key: QuickKey) => {
    const result = bridges.sys.toggle(key);
    leaveFor(result);
    setState(bridges.sys.getQuickState());
    return result;
  };
  const requestAccess = () => {
    const opened = bridges.notif.openPermissionSettings();
    if (opened) close();
    return opened;
  };
  const openNotification = (key: string) => {
    const result = bridges.notif.open(key);
    if (result.ok) close();
    return result;
  };

  const tiles = quickTiles(state, copy);
  const rows = visibleNotifications(shade.notifications);
  const levels: {id: 'brightness' | VolumeStream; label: string; value: number | null}[] = [
    {id: 'brightness', label: copy.brightness, value: state.brightness},
    {id: 'media', label: copy.media, value: state.volume.media},
    {id: 'ring', label: copy.ring, value: state.volume.ring},
  ];

  return (
    <View style={styles.root} pointerEvents="box-none">
      <Pressable accessibilityLabel={copy.close} style={StyleSheet.absoluteFill} onPress={close}/>
      {ControlsProgram ? (
        <View pointerEvents="box-none" style={[styles.generated, {marginTop: top}]}>
          <ControlsProgram state={state} tiles={tiles} levels={levels} rows={rows} copy={copy}
            width={width} height={height - top} topInset={top} close={close}
            toggle={toggle} setLevel={setLevel} openNotification={openNotification}
            available={shade.available} permissionGranted={shade.permissionGranted} requestAccess={requestAccess}
            dismissNotification={key => bridges.notif.dismiss(key)}
            replyNotification={(key, text) => bridges.notif.reply(key, text)} />
        </View>
      ) : (
        <View style={[styles.panel, {marginTop: top}]}>
          <View style={styles.header}>
            <Text style={styles.meta}>
              {copy.battery} {percent(state.battery?.level ?? null, copy)}{state.battery?.charging ? ` · ${copy.charging}` : ''}
            </Text>
            <Pressable accessibilityRole="button" onPress={close} hitSlop={12} style={styles.close}>
              <Text style={styles.link}>{copy.close}</Text>
            </Pressable>
          </View>
          <View style={styles.tiles}>
            {tiles.map(tile => (
              <Pressable
                key={tile.key}
                accessibilityRole="switch"
                accessibilityState={{checked: tile.on === true, disabled: tile.on === null && !tile.pending, busy: tile.pending}}
                style={[styles.tile, tile.on ? styles.tileOn : null]}
                onPress={() => toggle(tile.key)}>
                <Text style={styles.tileLabel}>{tile.label}</Text>
                <Text style={styles.meta}>{tile.status}</Text>
              </Pressable>
            ))}
          </View>
          {levels.map(level => (
            <View key={level.id} style={styles.level}>
              <Text style={styles.body}>{level.label}</Text>
              <View style={styles.stepper}>
                <Pressable accessibilityLabel={`${copy.lower} ${level.label}`} style={styles.stepButton} onPress={() => setLevel(level.id, step(level.value, -0.1))}>
                  <Text style={styles.body}>−</Text>
                </Pressable>
                <Text style={styles.meta}>{percent(level.value, copy)}</Text>
                <Pressable accessibilityLabel={`${copy.raise} ${level.label}`} style={styles.stepButton} onPress={() => setLevel(level.id, step(level.value, 0.1))}>
                  <Text style={styles.body}>+</Text>
                </Pressable>
              </View>
            </View>
          ))}
          <Text style={[styles.body, styles.section]}>{copy.notifications}</Text>
          {shade.available && !shade.permissionGranted ? (
            <Pressable accessibilityRole="button" onPress={requestAccess}>
              <Text style={styles.link}>{copy.allowAccess}</Text>
            </Pressable>
          ) : rows.length === 0 ? (
            <Text style={styles.meta}>{copy.noNotifications}</Text>
          ) : (
            <ScrollView style={styles.list}>
              {rows.map(n => (
                <View key={n.key} style={styles.notification}>
                  <Pressable style={styles.notificationBody} disabled={!n.openable}
                    onPress={() => openNotification(n.key)}>
                    <Text style={styles.meta} numberOfLines={1}>{n.appLabel ?? n.packageName}</Text>
                    {n.title ? <Text style={styles.body} numberOfLines={1}>{n.title}</Text> : null}
                    {n.text ? <Text style={styles.meta} numberOfLines={2}>{n.text}</Text> : null}
                  </Pressable>
                  {n.clearable ? (
                    <Pressable accessibilityLabel={copy.dismiss} hitSlop={8} onPress={() => { bridges.notif.dismiss(n.key); }}>
                      <Text style={styles.meta}>×</Text>
                    </Pressable>
                  ) : null}
                </View>
              ))}
            </ScrollView>
          )}
        </View>
      )}
    </View>
  );
}

const BRIDGES: LiveShellBridges = {sys, notif, overlay};

export default function LiveControlCenterRoot() {
  useHotBundleFirstFrame();
  return (
    <OverlayErrorBoundary overlay={overlay}>
      <LiveControlCenter bridges={BRIDGES} />
    </OverlayErrorBoundary>
  );
}

const styles = StyleSheet.create({
  root: {flex: 1, backgroundColor: 'transparent'},
  generated: {flex: 1, overflow: 'hidden'},
  panel: {
    marginHorizontal: layout.gutter, padding: layout.gutter, gap: layout.gap,
    borderRadius: layout.radius, backgroundColor: colors.surface, maxHeight: '85%',
  },
  header: {flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center'},
  close: {minHeight: layout.touch, minWidth: layout.touch, alignItems: 'flex-end', justifyContent: 'center'},
  tiles: {flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  tile: {minWidth: 96, minHeight: layout.touch, padding: 8, borderRadius: layout.buttonRadius, backgroundColor: colors.control},
  tileOn: {backgroundColor: colors.sage},
  tileLabel: {color: colors.ink, fontSize: 14},
  level: {flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center'},
  stepper: {flexDirection: 'row', alignItems: 'center', gap: 8},
  stepButton: {minWidth: layout.touch, minHeight: layout.touch, alignItems: 'center', justifyContent: 'center'},
  section: {marginTop: 4},
  list: {maxHeight: 320},
  notification: {flexDirection: 'row', alignItems: 'flex-start', gap: 8, paddingVertical: 6, borderTopWidth: StyleSheet.hairlineWidth, borderColor: colors.border},
  notificationBody: {flex: 1},
  body: {color: colors.ink, fontSize: 15},
  meta: {color: colors.secondary, fontSize: 13},
  link: {color: colors.brand, fontSize: 15},
});
