import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {
  ActivityIndicator,
  AppState,
  Modal,
  Pressable,
  StyleSheet,
  Text,
  useColorScheme,
  View,
} from 'react-native';
import {StatusBar} from 'expo-status-bar';
import {SafeAreaView} from 'react-native-safe-area-context';
import type {Language} from '../i18n';
import {workspaceText, type WorkspaceText} from '../i18n/workspaces';
import {sameWorkspace, type ManagedWorkspace, type WorkspaceCatalog} from '../model/workspaces';
import {
  ANDROID_KEYCODE_BACK,
  isMirrorInteractive,
  mergeMirrorScreen,
  mirrorControlState,
  mirrorNeedsReturn,
  mirrorSubtitle,
  mirrorTitle,
  parseMirrorInputEvent,
  type MirrorControlState,
  type MirrorFrameState,
  type MirrorInputCommand,
  type MirrorTarget,
} from '../model/workspaceMirror';
import {AgentGatewayError, callAgent, newRequestId, type AgentAction} from '../native/agent';
import {WorkspaceMirror, type MirrorFrameStateEvent, type MirrorInputEvent} from '../native/WorkspaceMirror';
import {colors, layout, typography} from '../theme';
import {workspacePalette} from './RemoteScreenView';

const STATE_POLL_MS = 2000;

export type MirrorGatewayClient = <T = Record<string, unknown>>(
  action: AgentAction,
  params?: Record<string, unknown>,
) => Promise<T>;

export interface WorkspaceMirrorModalProps {
  target: MirrorTarget | null;
  language: Language;
  dark?: boolean;
  onClose: () => void;
  onReleased?: () => void;
  client?: MirrorGatewayClient;
  makeRequestId?: () => string;
}

function controlLabel(state: MirrorControlState, t: WorkspaceText): string {
  if (state === 'takeover') return t('mirrorTakeover');
  if (state === 'paused') return t('mirrorPaused');
  return t('mirrorRunning');
}

function controlDotColor(state: MirrorControlState, frameState: MirrorFrameState): string {
  if (frameState === 'interrupted') return colors.error;
  if (state === 'takeover') return colors.brand;
  if (state === 'paused') return colors.muted;
  return colors.success;
}

function mirrorErrorMessage(code: string, t: WorkspaceText): string {
  if (code === 'INPUT_FAILED') return t('mirrorInputFailed');
  if (code === 'USER_UNAVAILABLE' || code === 'USER_LOCKED') return t('userUnavailable');
  if (/GENERATION|OWNER_MISMATCH|NOT_BOUND|REBIND|CHANGED|INVALID_SCREEN/.test(code)) return t('changed');
  if (/BUSY|STOPPING|STOP_UNCONFIRMED/.test(code)) return t('busy');
  if (/DENIED|DISABLED|NOT_ALLOWED/.test(code)) return t('policy');
  return t('failed');
}

function errorCodeOf(failure: unknown): string {
  return failure instanceof AgentGatewayError ? failure.code : 'SOURCE_UNAVAILABLE';
}

function ActionButton({
  title,
  onPress,
  disabled = false,
  primary = false,
  destructive = false,
  palette,
  chinese,
  testID,
}: {
  title: string;
  onPress: () => void;
  disabled?: boolean;
  primary?: boolean;
  destructive?: boolean;
  palette: {control: string; ink: string; border: string};
  chinese: boolean;
  testID?: string;
}) {
  const backgroundColor = primary ? colors.brand : palette.control;
  const textColor = primary ? colors.white : destructive ? colors.error : palette.ink;
  return (
    <Pressable
      testID={testID}
      accessibilityRole="button"
      accessibilityState={{disabled}}
      disabled={disabled}
      onPress={onPress}
      style={({pressed}) => [
        styles.actionButton,
        {backgroundColor, opacity: disabled ? 0.42 : pressed ? 0.72 : 1},
      ]}>
      <Text numberOfLines={1} style={[typography('label', chinese), {color: textColor}]}>
        {title}
      </Text>
    </Pressable>
  );
}

/**
 * Full-screen in-app background workspace mirror & takeover modal.
 * Renders the live screen via native `WorkspaceMirrorView` without leaving `TakuAgent.apk`.
 */
export function WorkspaceMirrorModal(props: WorkspaceMirrorModalProps) {
  if (!props.target) return null;
  const leaseKey = `${props.target.threadId}/${props.target.screenKey}/${props.target.generation}`;
  return <WorkspaceMirrorModalBody key={leaseKey} {...props} target={props.target}/>;
}

function WorkspaceMirrorModalBody({
  target,
  language,
  dark: darkOverride,
  onClose,
  onReleased,
  client = callAgent,
  makeRequestId = newRequestId,
}: Omit<WorkspaceMirrorModalProps, 'target'> & {target: MirrorTarget}) {
  const systemDark = useColorScheme() === 'dark';
  const dark = darkOverride ?? systemDark;
  const palette = useMemo(() => workspacePalette(dark), [dark]);
  const chinese = language === 'zh';
  const t = useMemo(() => workspaceText(language), [language]);

  const [liveScreen, setLiveScreen] = useState<ManagedWorkspace | undefined>(undefined);
  const [frameState, setFrameState] = useState<MirrorFrameState>('connecting');
  const [busy, setBusy] = useState(false);
  const [errorCode, setErrorCode] = useState('');
  const [foreground, setForeground] = useState(AppState.currentState === 'active');

  const mounted = useRef(true);
  const inputInFlight = useRef(false);

  const screen = useMemo(
    () => mergeMirrorScreen(target, liveScreen),
    [target, liveScreen],
  );
  const controlState = mirrorControlState(screen);
  const interactive = isMirrorInteractive(screen, busy);
  const needsReturn = mirrorNeedsReturn(screen);

  useEffect(() => {
    mounted.current = true;
    const sub = AppState.addEventListener('change', next => {
      setForeground(next === 'active');
    });
    return () => {
      mounted.current = false;
      sub.remove();
    };
  }, []);

  const refreshState = useCallback(async () => {
    if (!target || !mounted.current) return;
    try {
      const catalog = await client<WorkspaceCatalog>('workspaces/list', {threadId: target.threadId});
      if (!mounted.current) return;
      const matched = catalog.screens?.find(item => sameWorkspace(item, target));
      if (matched) {
        setLiveScreen(matched);
      }
    } catch {
      // Keep the last known state; user actions surface explicit errors.
    }
  }, [client, target]);

  useEffect(() => {
    if (!target || !foreground) return;
    const first = setTimeout(() => { void refreshState(); }, 0);
    const timer = setInterval(() => { void refreshState(); }, STATE_POLL_MS);
    return () => {
      clearTimeout(first);
      clearInterval(timer);
    };
  }, [target, foreground, refreshState]);

  const leaseParams = useCallback((withAllocation: boolean, withRevision: boolean) => {
    if (!screen) return null;
    const params: Record<string, unknown> = {
      threadId: screen.threadId,
      screenKey: screen.screenKey,
      generation: screen.generation,
    };
    if (withAllocation && screen.allocationId) {
      params.allocationId = screen.allocationId;
    }
    if (withRevision && typeof screen.controlRevision === 'number' && screen.controlRevision >= 0) {
      params.controlRevision = screen.controlRevision;
    }
    return params;
  }, [screen]);

  const handleTakeControl = useCallback(async () => {
    const params = leaseParams(true, false);
    if (!params || busy) return;
    setBusy(true);
    setErrorCode('');
    try {
      const result = await client<{screen?: ManagedWorkspace}>('workspaces/takeControl', params);
      if (!mounted.current) return;
      if (result?.screen) setLiveScreen(result.screen);
      else void refreshState();
    } catch (failure) {
      if (mounted.current) setErrorCode(errorCodeOf(failure));
    } finally {
      if (mounted.current) setBusy(false);
    }
  }, [busy, client, leaseParams, refreshState]);

  const handleReturnAndResume = useCallback(async () => {
    const params = leaseParams(false, true);
    if (!params || busy) return;
    if (typeof params.controlRevision !== 'number') {
      await refreshState();
      return;
    }
    setBusy(true);
    setErrorCode('');
    try {
      const requestId = makeRequestId();
      const result = await client<{screen?: ManagedWorkspace}>('workspaces/returnAndResume', {
        ...params,
        requestId,
      });
      if (!mounted.current) return;
      if (result?.screen) setLiveScreen(result.screen);
      void refreshState();
    } catch (failure) {
      if (mounted.current) setErrorCode(errorCodeOf(failure));
    } finally {
      if (mounted.current) setBusy(false);
    }
  }, [busy, client, leaseParams, makeRequestId, refreshState]);

  const handlePause = useCallback(async () => {
    const params = leaseParams(true, true);
    if (!params || busy) return;
    setBusy(true);
    setErrorCode('');
    try {
      const result = await client<{screen?: ManagedWorkspace}>('workspaces/pause', params);
      if (!mounted.current) return;
      if (result?.screen) setLiveScreen(result.screen);
      void refreshState();
    } catch (failure) {
      if (mounted.current) setErrorCode(errorCodeOf(failure));
    } finally {
      if (mounted.current) setBusy(false);
    }
  }, [busy, client, leaseParams, refreshState]);

  const handleRelease = useCallback(async () => {
    const params = leaseParams(true, true);
    if (!params || busy) return;
    setBusy(true);
    setErrorCode('');
    try {
      await client('workspaces/release', params);
      if (!mounted.current) return;
      onReleased?.();
      onClose();
    } catch (failure) {
      if (mounted.current) setErrorCode(errorCodeOf(failure));
    } finally {
      if (mounted.current) setBusy(false);
    }
  }, [busy, client, leaseParams, onClose, onReleased]);

  const sendInput = useCallback(async (command: MirrorInputCommand) => {
    if (!screen || !isMirrorInteractive(screen, busy) || inputInFlight.current) return;
    const revision = screen.controlRevision;
    if (typeof revision !== 'number' || revision < 0) return;
    inputInFlight.current = true;
    try {
      await client('workspaces/input', {
        threadId: screen.threadId,
        screenKey: screen.screenKey,
        generation: screen.generation,
        controlRevision: revision,
        input: command,
      });
      if (mounted.current && errorCode === 'INPUT_FAILED') setErrorCode('');
    } catch {
      if (mounted.current) {
        setErrorCode('INPUT_FAILED');
        void refreshState();
      }
    } finally {
      inputInFlight.current = false;
    }
  }, [busy, client, errorCode, refreshState, screen]);

  const handleMirrorInput = useCallback((event: MirrorInputEvent) => {
    const parsed = parseMirrorInputEvent(event.nativeEvent);
    if (parsed) void sendInput(parsed);
  }, [sendInput]);

  const handleFrameState = useCallback((event: MirrorFrameStateEvent) => {
    const next = event.nativeEvent?.state;
    if (next === 'connecting' || next === 'connected' || next === 'interrupted') {
      setFrameState(next);
    }
  }, []);

  const handleBackKey = useCallback(() => {
    void sendInput({type: 'key', keyCode: ANDROID_KEYCODE_BACK});
  }, [sendInput]);

  if (!target || !screen) return null;

  const title = mirrorTitle(screen, t('appTask'));
  const subtitle = mirrorSubtitle(screen);
  const stateLabel = controlLabel(controlState, t);
  const dotColor = controlDotColor(controlState, frameState);

  return (
    <Modal
      visible={!!target}
      animationType="slide"
      presentationStyle="fullScreen"
      onRequestClose={onClose}>
      <SafeAreaView testID="workspace-mirror-modal" style={[styles.root, {backgroundColor: palette.page}]}>
        <StatusBar style={dark ? 'light' : 'dark'}/>

        <View style={[styles.header, {borderBottomColor: palette.border}]}>
          <View style={styles.titleBlock}>
            <Text numberOfLines={1} style={[typography('context', chinese), {color: palette.ink}]}>
              {title}
            </Text>
            <View style={styles.statusRow}>
              <View style={[styles.statusDot, {backgroundColor: dotColor}]}/>
              <Text testID="workspace-mirror-status" numberOfLines={1} style={[typography('meta', chinese), {color: palette.secondary}]}>
                {subtitle ? `${stateLabel} · ${subtitle}` : stateLabel}
              </Text>
            </View>
          </View>
          <Pressable
            testID="workspace-mirror-close"
            accessibilityRole="button"
            accessibilityLabel={t('mirrorClose')}
            onPress={onClose}
            style={({pressed}) => [styles.closeButton, {backgroundColor: palette.control, opacity: pressed ? 0.68 : 1}]}>
            <Text style={[typography('label', chinese), {color: palette.ink}]}>{t('mirrorClose')}</Text>
          </Pressable>
        </View>

        <View style={[styles.stage, {backgroundColor: dark ? '#0B0B0D' : '#18181B'}]}>
          <WorkspaceMirror
            testID="workspace-mirror-view"
            style={styles.mirrorView}
            threadId={screen.threadId}
            screenKey={screen.screenKey}
            generation={screen.generation}
            interactive={interactive}
            active={foreground}
            onMirrorInput={handleMirrorInput}
            onFrameState={handleFrameState}
          />
          {frameState === 'connecting' && (
            <View pointerEvents="none" style={styles.stageOverlay}>
              <ActivityIndicator color={colors.white}/>
              <Text style={[typography('meta', chinese), styles.overlayText]}>{t('mirrorConnecting')}</Text>
            </View>
          )}
          {frameState === 'interrupted' && (
            <View pointerEvents="none" style={styles.interruptedBanner}>
              <Text style={[typography('meta', chinese), styles.overlayText]}>{t('mirrorInterrupted')}</Text>
            </View>
          )}
        </View>

        <View style={[styles.footer, {backgroundColor: palette.surface, borderTopColor: palette.border}]}>
          {!!errorCode && (
            <Text testID="workspace-mirror-error" accessibilityLiveRegion="polite" style={[typography('meta', chinese), {color: colors.error}]}>
              {mirrorErrorMessage(errorCode, t)}
            </Text>
          )}
          <Text style={[typography('meta', chinese), {color: palette.secondary}]}>
            {interactive ? t('mirrorTouchHint') : t('mirrorViewOnlyHint')}
          </Text>
          <View style={styles.actionsRow}>
            {!needsReturn ? (
              <>
                <ActionButton
                  testID="workspace-mirror-take-control"
                  title={t('mirrorTakeControl')}
                  onPress={() => { void handleTakeControl(); }}
                  disabled={busy || screen.stopping}
                  primary
                  palette={palette}
                  chinese={chinese}
                />
                <ActionButton
                  testID="workspace-mirror-pause"
                  title={t('mirrorPause')}
                  onPress={() => { void handlePause(); }}
                  disabled={busy || screen.stopping}
                  palette={palette}
                  chinese={chinese}
                />
              </>
            ) : (
              <>
                <ActionButton
                  testID="workspace-mirror-return-resume"
                  title={t('mirrorReturnResume')}
                  onPress={() => { void handleReturnAndResume(); }}
                  disabled={busy || screen.stopping}
                  primary
                  palette={palette}
                  chinese={chinese}
                />
                {controlState === 'takeover' ? (
                  <ActionButton
                    testID="workspace-mirror-back-key"
                    title={t('mirrorBackKey')}
                    onPress={handleBackKey}
                    disabled={!interactive}
                    palette={palette}
                    chinese={chinese}
                  />
                ) : (
                  <ActionButton
                    testID="workspace-mirror-take-control"
                    title={t('mirrorTakeControl')}
                    onPress={() => { void handleTakeControl(); }}
                    disabled={busy || screen.stopping}
                    palette={palette}
                    chinese={chinese}
                  />
                )}
                <ActionButton
                  testID="workspace-mirror-release"
                  title={t('mirrorRelease')}
                  onPress={() => { void handleRelease(); }}
                  disabled={busy}
                  destructive
                  palette={palette}
                  chinese={chinese}
                />
              </>
            )}
          </View>
        </View>
      </SafeAreaView>
    </Modal>
  );
}

const styles = StyleSheet.create({
  root: {flex: 1},
  header: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: 12,
    paddingHorizontal: layout.gutter,
    paddingVertical: 12,
    borderBottomWidth: StyleSheet.hairlineWidth,
  },
  titleBlock: {flex: 1, gap: 4},
  statusRow: {flexDirection: 'row', alignItems: 'center', gap: 6},
  statusDot: {width: 8, height: 8, borderRadius: 4},
  closeButton: {
    minHeight: layout.touch,
    paddingHorizontal: 16,
    borderRadius: layout.buttonRadius,
    justifyContent: 'center',
    alignItems: 'center',
  },
  stage: {flex: 1, position: 'relative', justifyContent: 'center', alignItems: 'center'},
  mirrorView: {width: '100%', height: '100%'},
  stageOverlay: {
    position: 'absolute',
    top: 0,
    left: 0,
    right: 0,
    bottom: 0,
    justifyContent: 'center',
    alignItems: 'center',
    gap: 10,
    backgroundColor: 'rgba(0,0,0,0.45)',
    paddingHorizontal: 24,
  },
  interruptedBanner: {
    position: 'absolute',
    top: 12,
    left: 16,
    right: 16,
    paddingHorizontal: 14,
    paddingVertical: 10,
    borderRadius: layout.buttonRadius,
    backgroundColor: 'rgba(0,0,0,0.72)',
    alignItems: 'center',
  },
  overlayText: {color: colors.white, textAlign: 'center'},
  footer: {
    paddingHorizontal: layout.gutter,
    paddingTop: 12,
    paddingBottom: 16,
    gap: 10,
    borderTopWidth: StyleSheet.hairlineWidth,
  },
  actionsRow: {
    flexDirection: 'row',
    flexWrap: 'wrap',
    gap: 10,
  },
  actionButton: {
    flexGrow: 1,
    minHeight: layout.touch,
    borderRadius: layout.buttonRadius,
    paddingHorizontal: 14,
    paddingVertical: 12,
    justifyContent: 'center',
    alignItems: 'center',
  },
});
