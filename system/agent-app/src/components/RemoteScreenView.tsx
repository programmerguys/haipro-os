import React, {useCallback, useEffect, useRef, useState} from 'react';
import {ActivityIndicator, Animated, AppState, Easing, Image, Pressable, ScrollView, StyleSheet, Text, TextInput, View} from 'react-native';
import type {GestureResponderEvent, LayoutChangeEvent} from 'react-native';
import type {Language} from '../i18n';
import type {WorkspaceText} from '../i18n/workspaces';
import {
  AFTER_ACTION_MS, AUTO_REFRESH_MS, TAP_SLOP, dragToScroll, hasRemoteScreens, normalizedPoint, parseFrame, problemFor, switcherScreens,
  type ScreenEntry, type ScreenFrame,
} from '../model/screens';
import {AgentGatewayError, callAgent} from '../native/agent';
import {useMotionAllowed} from '../chat/useMotionAllowed';
import {colors, layout, typography} from '../theme';
import {Icon} from './Icon';

export interface ScreenPalette {page: string; surface: string; ink: string; secondary: string; border: string; control: string}
/** How the task service is asked: the gateway action `screens` in the app, a fixture in the gallery. */
export type ScreenClient = (operation: string, args: Record<string, unknown>) => Promise<unknown>;

/** The workspace page's colours: the design-system tokens in light, the page's existing dark palette in dark. */
export function workspacePalette(dark: boolean): ScreenPalette {
  return dark ? {page: '#141416', surface: '#242427', ink: '#F5F5F5', secondary: '#A8A8AE', border: '#38383D', control: '#343438'} : colors;
}

type Ripple = {id: number; x: number; y: number; progress: Animated.Value};
const RIPPLE = 44;

export const gatewayScreens: ScreenClient = (operation, args) => callAgent<unknown>('screens', {operation, args});
const codeOf = (failure: unknown) => failure instanceof AgentGatewayError ? failure.code : 'SOURCE_UNAVAILABLE';

/**
 * One Mac's live screen inside the workspace page: the picture (refreshed while the page is visible and the app in
 * front, never in the background), a tap that clicks where the finger landed, a drag that scrolls, and a quiet
 * input row for text and the three keys people need most. Every call goes to the task service (`screens`), which
 * checks it again; nothing here acts on the Mac by itself.
 */
export function RemoteScreenView({screen, language, palette, dark, refreshToken, t, onGesture, client = gatewayScreens}: {
  screen: ScreenEntry; language: Language; palette: ScreenPalette; dark: boolean; refreshToken: number; t: WorkspaceText;
  client?: ScreenClient;
  /** A finger is on the picture (true) or left it (false): the page holds its own scrolling meanwhile. */
  onGesture?: (active: boolean) => void;
}) {
  const chinese = language === 'zh';
  const motion = useMotionAllowed();
  const [frame, setFrame] = useState<ScreenFrame | null>(null);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const [draft, setDraft] = useState('');
  const [ripples, setRipples] = useState<Ripple[]>([]);
  const [view, setView] = useState({width: 0, height: 0});
  const mounted = useRef(true), reading = useRef(false), acting = useRef(false), rippleId = useRef(0);
  const target = screen.target;
  const can = (operation: ScreenEntry['capabilities'][number]) => screen.capabilities.includes(operation);

  const look = useCallback(async () => {
    if (!mounted.current || reading.current || AppState.currentState !== 'active') return;
    reading.current = true;
    setLoading(true);
    try {
      const next = parseFrame(await client('screenshot', {target}));
      if (!mounted.current) return;
      if (next) { setFrame(next); setError(''); } else setError('SCREEN_IMAGE_INVALID');
    } catch (failure) {
      if (mounted.current) setError(codeOf(failure));
    } finally {
      reading.current = false;
      if (mounted.current) setLoading(false);
    }
  }, [client, target]);

  // Low-frequency refresh only while this view is mounted and the app is in front; leaving the page stops it.
  // The page keys this view by target, so another screen starts from an empty canvas.
  const watching = screen.online && can('screenshot');
  useEffect(() => {
    mounted.current = true;
    if (!watching) return () => { mounted.current = false; };
    const first = setTimeout(() => { void look(); }, 0);
    const timer = setInterval(() => { if (!acting.current) void look(); }, AUTO_REFRESH_MS);
    const lifecycle = AppState.addEventListener('change', state => { if (state === 'active') void look(); });
    return () => { mounted.current = false; clearTimeout(first); clearInterval(timer); lifecycle.remove(); };
  }, [look, watching]);
  useEffect(() => {
    if (refreshToken <= 0 || !watching) return undefined;
    const manual = setTimeout(() => { void look(); }, 0);
    return () => clearTimeout(manual);
  }, [refreshToken, look, watching]);

  const act = useCallback(async (operation: string, args: Record<string, unknown>) => {
    if (acting.current) return false;
    acting.current = true;
    try {
      await client(operation, {target, ...args});
      if (mounted.current) setError('');
      setTimeout(() => { if (mounted.current) void look(); }, AFTER_ACTION_MS);
      return true;
    } catch (failure) {
      if (mounted.current) setError(codeOf(failure));
      return false;
    } finally {
      acting.current = false;
    }
  }, [client, look, target]);

  const ripple = useCallback((x: number, y: number) => {
    if (!motion) return;
    const progress = new Animated.Value(0), id = ++rippleId.current;
    setRipples(previous => [...previous.slice(-2), {id, x, y, progress}]);
    Animated.timing(progress, {toValue: 1, duration: 380, easing: Easing.out(Easing.quad), useNativeDriver: true})
      .start(() => { if (mounted.current) setRipples(previous => previous.filter(r => r.id !== id)); });
  }, [motion]);

  // Where the finger went down: view coordinates for the click, page coordinates for the drag distance.
  const touch = useRef({x: 0, y: 0, pageX: 0, pageY: 0});
  const release = (event: GestureResponderEvent) => {
    onGesture?.(false);
    if (!frame) return;
    const begin = touch.current;
    const point = normalizedPoint(begin, view, frame);
    if (!point) return;
    const dx = event.nativeEvent.pageX - begin.pageX, dy = event.nativeEvent.pageY - begin.pageY;
    if (Math.hypot(dx, dy) < TAP_SLOP) {
      if (!can('click')) return;
      ripple(begin.x, begin.y);
      void act('click', point);
      return;
    }
    const wheel = dragToScroll(dx, dy);
    if (can('scroll') && (wheel.dx || wheel.dy)) void act('scroll', {...wheel, ...point});
  };

  const send = async () => {
    const text = draft;
    if (!text.trim()) return;
    if (await act('type', {text})) setDraft('');
  };

  const problem = !screen.online ? 'offline' : error ? problemFor(error) : null;
  const problemText = problem === 'offline' ? t('remoteOffline') : problem === 'permission' ? t('remotePermission')
    : problem === 'notEnabled' ? t('remoteNotEnabled') : problem === 'busy' ? t('remoteBusy') : problem ? t('remoteFailed') : '';
  const code = !screen.online ? screen.error : error;
  const ratio = frame ? frame.width / frame.height : screen.width && screen.height ? screen.width / screen.height : 16 / 10;
  const meta = [typography('caption', chinese), {color: palette.secondary}];
  const canvasColor = dark ? '#0B0B0C' : '#1A1A1C';

  return <View style={styles.stack}>
    <View accessibilityRole="image" accessibilityLabel={`${screen.label} · ${t('remoteHint')}`}
      style={[styles.canvas, {aspectRatio: ratio, backgroundColor: canvasColor, borderColor: palette.border}]}
      onLayout={(event: LayoutChangeEvent) => setView({width: event.nativeEvent.layout.width, height: event.nativeEvent.layout.height})}
      onStartShouldSetResponder={() => frame !== null} onMoveShouldSetResponder={() => frame !== null}
      // The drag belongs to the picture: the page must not scroll away under the finger.
      onResponderTerminationRequest={() => false}
      onResponderGrant={event => {
        const {locationX, locationY, pageX, pageY} = event.nativeEvent;
        touch.current = {x: locationX, y: locationY, pageX, pageY};
        onGesture?.(true);
      }}
      onResponderRelease={release} onResponderTerminate={() => onGesture?.(false)}>
      {frame && <Image source={{uri: frame.uri}} resizeMode="contain" fadeDuration={0} style={StyleSheet.absoluteFill}/>}
      {!frame && <View style={styles.placeholder}>
        {screen.online && !problem && <ActivityIndicator color={colors.white}/>}
        <Text style={[typography('meta', chinese), styles.placeholderText]}>{problem ? problemText : t('remoteConnecting')}</Text>
      </View>}
      {ripples.map(r => <Animated.View key={r.id} pointerEvents="none" style={[styles.ripple, {
        left: r.x - RIPPLE / 2, top: r.y - RIPPLE / 2,
        opacity: r.progress.interpolate({inputRange: [0, 1], outputRange: [0.34, 0]}),
        transform: [{scale: r.progress.interpolate({inputRange: [0, 1], outputRange: [0.35, 1.25]})}],
      }]}/>)}
    </View>
    {!problem && <View style={styles.statusRow}>
      <View style={[styles.dot, {backgroundColor: frame ? colors.successDot : palette.secondary}]}/>
      <Text style={[meta, styles.flex]} numberOfLines={1}>{`${t('liveUpdating')} · ${t('remoteHint')}`}</Text>
      {loading && <ActivityIndicator size="small" color={palette.secondary} accessibilityLabel={t('remoteConnecting')}/>}
    </View>}
    {!!problem && !!frame && <View accessibilityLiveRegion="polite" style={[styles.notice, {backgroundColor: palette.surface, borderColor: palette.border}]}>
      <Text style={[typography('meta', chinese), {color: palette.ink}]}>{problemText}</Text>
      {!!code && <Text style={meta}>{code}</Text>}
    </View>}
    {!!problem && !frame && !!code && <Text style={meta}>{code}</Text>}
    {screen.online && !!frame && (can('type') || can('press')) && <View style={[styles.inputPanel, {backgroundColor: palette.surface, borderColor: palette.border}]}>
      {can('type') && <View style={styles.inputRow}>
        <TextInput value={draft} onChangeText={setDraft} placeholder={t('typePlaceholder')} placeholderTextColor={palette.secondary}
          accessibilityLabel={t('typePlaceholder')} autoCorrect={false} autoCapitalize="none" maxLength={2000} returnKeyType="send"
          onSubmitEditing={() => { void send(); }} blurOnSubmit={false}
          style={[typography('body', chinese), styles.input, {color: palette.ink, backgroundColor: palette.control}]}/>
        <Pressable accessibilityRole="button" accessibilityLabel={t('send')} accessibilityState={{disabled: !draft.trim()}} disabled={!draft.trim()}
          onPress={() => { void send(); }} style={({pressed}) => [styles.send, {backgroundColor: palette.ink, opacity: !draft.trim() ? 0.3 : pressed ? 0.7 : 1}]}>
          <Icon name="arrow_up" size={layout.glyph} color={palette.page}/>
        </Pressable>
      </View>}
      {can('press') && <View style={styles.keys}>
        {([['enter', t('keyEnter')], ['escape', t('keyEscape')], ['backspace', t('keyBackspace')]] as const).map(([key, label]) =>
          <Pressable key={key} accessibilityRole="button" accessibilityLabel={label} hitSlop={4} onPress={() => { void act('press', {key}); }}
            style={({pressed}) => [styles.key, {backgroundColor: palette.control, opacity: pressed ? 0.6 : 1}]}>
            <Text style={[typography('meta', chinese), {color: palette.ink}]}>{label}</Text>
          </Pressable>)}
      </View>}
    </View>}
  </View>;
}

/**
 * The screen switcher: one quiet capsule per screen, the phone's background screen first. When no remote computer
 * has enabled its screen yet, keeps the phone capsule visible and shows a lightweight computer-screen status hint
 * with a quick refresh action; once a remote node appears, one tap switches directly to it.
 */
export function ScreenSwitcher({screens, selected, onSelect, onRefresh, refreshing = false, palette, dark, chinese, t}: {
  screens: ScreenEntry[]; selected: string; onSelect: (target: string) => void;
  onRefresh?: () => void; refreshing?: boolean;
  palette: ScreenPalette; dark: boolean; chinese: boolean; t: WorkspaceText;
}) {
  // The selected capsule is always the lighter of the two page tones, its track the darker one, in both appearances.
  const track = dark ? palette.surface : palette.control, raised = dark ? palette.control : palette.surface;
  const items = switcherScreens(screens);
  const remotePresent = hasRemoteScreens(items);
  return <View style={styles.switcherWrap}>
    <ScrollView horizontal showsHorizontalScrollIndicator={false} accessibilityLabel={t('screens')}>
      <View accessibilityRole="tablist" style={[styles.switcher, {backgroundColor: track}]}>
        {items.map(screen => {
          const active = screen.target === selected;
          const label = screen.kind === 'local' ? t('phoneScreen') : screen.label;
          return <Pressable key={screen.target} testID={`screen-tab-${screen.target}`} accessibilityRole="tab" accessibilityState={{selected: active}}
            accessibilityLabel={screen.kind === 'remote' && !screen.online ? `${label} · ${t('remoteOffline')}` : label}
            onPress={() => onSelect(screen.target)}
            style={({pressed}) => [styles.segment, active && {backgroundColor: raised}, pressed && !active && {opacity: 0.6}]}>
            {screen.kind === 'remote' && <View style={[styles.segmentDot, {backgroundColor: screen.online ? colors.successDot : palette.secondary}]}/>}
            <Text numberOfLines={1} style={[typography(active ? 'label' : 'body', chinese), styles.segmentText, {color: active ? palette.ink : palette.secondary}]}>{label}</Text>
          </Pressable>;
        })}
      </View>
    </ScrollView>
    {!remotePresent && <View testID="screens-remote-empty" style={[styles.remoteHintRow, {backgroundColor: palette.surface, borderColor: palette.border}]}>
      <View style={[styles.dot, {backgroundColor: palette.secondary}]}/>
      <Text style={[typography('caption', chinese), styles.flex, {color: palette.secondary}]}>
        {`${t('computerScreen')} · ${refreshing ? t('checkingRemoteScreens') : t('noRemoteScreens')}`}
      </Text>
      {onRefresh && <Pressable testID="screens-remote-refresh" accessibilityRole="button" accessibilityLabel={t('refresh')}
        accessibilityState={{disabled: refreshing}} disabled={refreshing} onPress={onRefresh}
        style={({pressed}) => [styles.remoteRefresh, {backgroundColor: palette.control, opacity: refreshing ? 0.45 : pressed ? 0.65 : 1}]}>
        <Text style={[typography('caption', chinese), {color: palette.ink}]}>{t('refresh')}</Text>
      </Pressable>}
    </View>}
  </View>;
}

const styles = StyleSheet.create({
  switcherWrap: {gap: 8},
  switcher: {flexDirection: 'row', alignSelf: 'flex-start', padding: 4, gap: 4, borderRadius: layout.touch / 2, minHeight: layout.touch},
  segment: {flexDirection: 'row', alignItems: 'center', gap: 6, minHeight: 40, paddingHorizontal: 16, borderRadius: 20, maxWidth: 200},
  segmentDot: {width: 6, height: 6, borderRadius: 3},
  segmentText: {flexShrink: 1},
  remoteHintRow: {flexDirection: 'row', alignItems: 'center', gap: 8, paddingHorizontal: 12, paddingVertical: 8, borderRadius: layout.buttonRadius, borderWidth: StyleSheet.hairlineWidth},
  remoteRefresh: {minHeight: 30, paddingHorizontal: 12, borderRadius: 15, alignItems: 'center', justifyContent: 'center'},
  stack: {gap: layout.gap},
  canvas: {width: '100%', borderRadius: layout.radius, borderWidth: StyleSheet.hairlineWidth, overflow: 'hidden', maxHeight: 560},
  placeholder: {position: 'absolute', top: 0, right: 0, bottom: 0, left: 0, alignItems: 'center', justifyContent: 'center', gap: 10, padding: 20},
  placeholderText: {color: colors.white, opacity: 0.72, textAlign: 'center'},
  ripple: {position: 'absolute', width: RIPPLE, height: RIPPLE, borderRadius: RIPPLE / 2, backgroundColor: colors.white},
  statusRow: {flexDirection: 'row', alignItems: 'center', gap: 8, minHeight: 20, paddingHorizontal: 4},
  dot: {width: 6, height: 6, borderRadius: 3},
  flex: {flex: 1},
  notice: {padding: 16, borderRadius: layout.radius, borderWidth: StyleSheet.hairlineWidth, gap: 4},
  inputPanel: {padding: 12, borderRadius: layout.radius, borderWidth: StyleSheet.hairlineWidth, gap: 10},
  inputRow: {flexDirection: 'row', alignItems: 'center', gap: 8},
  input: {flex: 1, minHeight: layout.touch, borderRadius: layout.buttonRadius, paddingHorizontal: 14, paddingVertical: 10},
  send: {width: layout.touch, height: layout.touch, borderRadius: layout.touch / 2, alignItems: 'center', justifyContent: 'center'},
  keys: {flexDirection: 'row', gap: 8},
  key: {minHeight: 36, minWidth: 64, paddingHorizontal: 14, borderRadius: 18, alignItems: 'center', justifyContent: 'center'},
});
