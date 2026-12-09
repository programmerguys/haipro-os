import React, {useEffect, useState} from 'react';
import {
  Animated,
  Easing,
  Modal,
  PermissionsAndroid,
  Platform,
  Pressable,
  StatusBar,
  StyleSheet,
  Text,
  View,
} from 'react-native';
import {requireNativeView} from 'expo';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import Svg, {Circle, Defs, LinearGradient, RadialGradient, Rect, Stop, SvgXml} from 'react-native-svg';
import {openVoiceSettings} from '../native/voice';
import {chatColors, chatType} from './chatTheme';
import {callErrorText} from './liveCallErrors';
import {
  engineLabel,
  LIVE_PROVIDERS,
  taskHint,
  useLiveProvider,
  type LiveTalkState,
  type LiveVisionState,
  type VisionMode,
} from './useLiveTalk';

/**
 * Full-screen immersive Live Talk modal, modeled 1:1 after OpenAI Advanced Voice Mode
 * and Grok Voice Mode:
 * - Independent full-screen Modal (`#090A0F` midnight canvas with subtle radial glow)
 *   that completely covers the chat instead of docking at the bottom.
 * - Top minimal bar: breathing status capsule (status + call timer + engine badge) on
 *   the left; camera flip (when camera is on), live captions toggle, and settings popover
 *   (engine switch + in-app `/system-ai?section=audio`) on the right.
 * - Center stage: pure SVG/Animated organic fluid breathing orb in voice mode, full-bleed
 *   native camera viewfinder in camera mode with a subtle "watching & listening" breathing
 *   dot, or a calm dark screen-sharing stage; plus optional 2-line translucent captions.
 * - Bottom thumb-zone 4-button circular frosted-glass control bar:
 *   Camera · Screen share · Mute · Crimson Hang Up.
 */

type Lang = 'zh' | 'en';

const EN = {
  camera: 'Camera',
  cameraOff: 'Turn off camera',
  screen: 'Share screen',
  screenStop: 'Stop sharing',
  voiceOnly: 'Voice only',
  mute: 'Mute',
  unmute: 'Unmute',
  flip: 'Flip camera',
  hangUp: 'End call',
  lookingAtScreen: 'Sharing screen',
  screenRate: 'Up to 1 fps',
  cameraFront: 'Front camera',
  cameraBack: 'Back camera',
  engine: 'Voice engine',
  nextCall: 'Applies from the next call',
  audioSettings: 'Audio & voice settings',
  settings: 'Call settings',
  captionsShow: 'Show captions',
  captionsHide: 'Hide captions',
  statusConnecting: 'Connecting…',
  statusListening: 'Listening…',
  statusSpeaking: 'Speaking…',
  statusInCall: 'In call',
  statusMuted: 'Muted',
  statusDisconnected: 'Disconnected',
  statusFailed: 'Connection failed',
  watchingAndListening: 'AI watching & listening',
  taskBusy: 'Working on a task',
  taskDone: 'Task update ready',
  visionMode: 'What Taku sees',
  cameraPermission: 'Camera not allowed — voice only',
  screenDenied: 'Screen sharing not allowed',
  cameraBusy: 'Camera unavailable',
  visionUnsupported: 'This assistant version cannot see yet',
  visionMissing: 'Vision needs a newer app build',
};

export type CallSheetText = Record<keyof typeof EN, string>;

const TEXT: Record<Lang, CallSheetText> = {
  en: EN,
  zh: {
    camera: '摄像头',
    cameraOff: '关闭摄像头',
    screen: '屏幕共享',
    screenStop: '停止共享',
    voiceOnly: '纯语音',
    mute: '静音',
    unmute: '取消静音',
    flip: '翻转镜头',
    hangUp: '挂断',
    lookingAtScreen: '正在共享屏幕',
    screenRate: '每秒最多一帧',
    cameraFront: '前置镜头',
    cameraBack: '后置镜头',
    engine: '通话引擎',
    nextCall: '下次通话生效',
    audioSettings: '语音与音频设置',
    settings: '通话设置',
    captionsShow: '显示字幕',
    captionsHide: '隐藏字幕',
    statusConnecting: '正在连接…',
    statusListening: '正在聆听…',
    statusSpeaking: '正在说话…',
    statusInCall: '通话中',
    statusMuted: '已静音',
    statusDisconnected: '连接已断开',
    statusFailed: '连接失败',
    watchingAndListening: 'AI 正在看与听',
    taskBusy: '正在处理任务',
    taskDone: '任务有新进展',
    visionMode: '让 Taku 看什么',
    cameraPermission: '未获得相机权限，已切到纯语音',
    screenDenied: '未允许屏幕共享',
    cameraBusy: '镜头暂不可用',
    visionUnsupported: '当前助手版本还不能看画面',
    visionMissing: '看画面需要更新 App',
  },
};

export const callSheetText = (language: Lang): CallSheetText => TEXT[language];


/** Formats elapsed call duration as `MM:SS` (e.g. `00:42`). */
export function formatCallDuration(totalSeconds: number): string {
  const safe = Math.max(0, Math.floor(totalSeconds));
  const minutes = Math.floor(safe / 60);
  const seconds = safe % 60;
  return `${String(minutes).padStart(2, '0')}:${String(seconds).padStart(2, '0')}`;
}

export type CallPhase = 'connecting' | 'speaking' | 'listening' | 'muted' | 'disconnected' | 'failed' | 'ready';

export function deriveCallPhase(voice: LiveTalkState | null, disconnected: boolean): CallPhase {
  if (!voice) return 'connecting';
  if (voice.lifecycle === 'failed') return 'failed';
  if (disconnected || voice.lifecycle === 'disconnected') return 'disconnected';
  if (voice.lifecycle === 'connecting') return 'connecting';
  if (voice.muted) return 'muted';
  if (voice.playback.state === 'speaking') return 'speaking';
  if (voice.capturing) return 'listening';
  return 'ready';
}

/** Minimal stroke icons (24 dp, 1.7 stroke, currentColor). */
const STROKE = 'fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"';
const HANDSET = 'M21 16.4v2.7a1.8 1.8 0 0 1-2 1.8 17.8 17.8 0 0 1-7.8-2.8 17.5 17.5 0 0 1-5.4-5.4A17.8 17.8 0 0 1 3 4.9 1.8 1.8 0 0 1 4.8 3h2.7a1.8 1.8 0 0 1 1.8 1.5c.1.9.3 1.7.6 2.5a1.8 1.8 0 0 1-.4 1.9L8.4 10a14.4 14.4 0 0 0 5.4 5.4l1.1-1.1a1.8 1.8 0 0 1 1.9-.4c.8.3 1.6.5 2.5.6a1.8 1.8 0 0 1 1.7 1.9z';
const ICONS = {
  /** The chat's call button: a plain handset, never the waveform the dictation mic suggests. */
  phone: `<svg viewBox="0 0 24 24" ${STROKE}><path d="${HANDSET}"/></svg>`,
  hangUp: `<svg viewBox="0 0 24 24" ${STROKE}><g transform="rotate(135 12 12)"><path d="${HANDSET}"/></g></svg>`,
  mic: `<svg viewBox="0 0 24 24" ${STROKE}><rect x="9" y="3" width="6" height="11" rx="3"/><path d="M5.5 11a6.5 6.5 0 0 0 13 0M12 17.5V21"/></svg>`,
  micOff: `<svg viewBox="0 0 24 24" ${STROKE}><path d="M15 9.3V6a3 3 0 0 0-5.7-1.3M9 9v2a3 3 0 0 0 4.9 2.3M18.5 11a6.5 6.5 0 0 1-.7 2.9M5.5 11a6.5 6.5 0 0 0 10.4 5.2M12 17.5V21M3 3l18 18"/></svg>`,
  flip: `<svg viewBox="0 0 24 24" ${STROKE}><path d="M4 8.5A2 2 0 0 1 6 6.5h2l1.5-2h5l1.5 2h2a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2z"/><path d="M9 12.5a3 3 0 0 1 5.2-2M15 12.5a3 3 0 0 1-5.2 2M14.2 8.6v1.9h-1.9M9.8 16.4v-1.9h1.9"/></svg>`,
  camera: `<svg viewBox="0 0 24 24" ${STROKE}><rect x="3" y="6.5" width="13" height="11" rx="2"/><path d="m16 10.5 5-3v9l-5-3"/></svg>`,
  screen: `<svg viewBox="0 0 24 24" ${STROKE}><rect x="3.5" y="4.5" width="17" height="12" rx="2.2"/><path d="M8.5 20h7M12 16.5V20"/></svg>`,
  voiceOnly: `<svg viewBox="0 0 24 24" ${STROKE}><path d="M4 10v4M8 7v10M12 4v16M16 7v10M20 10v4"/></svg>`,
  settings: `<svg viewBox="0 0 24 24" ${STROKE}><circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.6.85 1 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"/></svg>`,
  captions: `<svg viewBox="0 0 24 24" ${STROKE}><rect x="3" y="5" width="18" height="14" rx="2.5"/><path d="M7 11h4M13 11h4M7 14.5h6M15 14.5h2"/></svg>`,
  chevronRight: `<svg viewBox="0 0 24 24" ${STROKE}><path d="m9 6 6 6-6 6"/></svg>`,
} as const;
type CallIconName = keyof typeof ICONS;

export function CallIcon({name, size = 22, color = chatColors.icon}: {name: CallIconName; size?: number; color?: string}) {
  return <View style={{width: size, height: size}} accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
    <SvgXml xml={ICONS[name]} color={color} width={size} height={size}/>
  </View>;
}

/** The composer's Live Talk entry glyph (a handset), kept beside the dictation mic so the two never read alike. */
export function PhoneHandsetIcon({size = 18, color = chatColors.icon}: {size?: number; color?: string}) {
  return <CallIcon name="phone" size={size} color={color}/>;
}

/** The camera permission the default camera mode needs; a refusal keeps the call voice-only. */
export async function requestCameraPermission(): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  const permission = PermissionsAndroid.PERMISSIONS.CAMERA;
  if (await PermissionsAndroid.check(permission)) return true;
  return (await PermissionsAndroid.request(permission)) === PermissionsAndroid.RESULTS.GRANTED;
}

type PreviewProps = {style?: object};
const NativePreview = Platform.OS === 'android' ? requireNativeView<PreviewProps>('TakuVoice', 'LiveVisionPreviewView') : null;

export const VISION_OPTIONS: readonly {mode: VisionMode; icon: CallIconName; label: keyof CallSheetText; testID: string}[] = [
  {mode: 'camera', icon: 'camera', label: 'camera', testID: 'live-vision-camera'},
  {mode: 'screen', icon: 'screen', label: 'screen', testID: 'live-vision-screen'},
  {mode: 'off', icon: 'voiceOnly', label: 'voiceOnly', testID: 'live-vision-off'},
];

/** The hint line for vision errors or unsupported backends. */
export function visionNotice(vision: LiveVisionState): keyof CallSheetText | null {
  if (!vision.supported) return 'visionMissing';
  if (vision.error === 'CAMERA_PERMISSION') return 'cameraPermission';
  if (vision.error === 'SCREEN_DENIED') return 'screenDenied';
  if (vision.error?.startsWith('CAMERA_')) return 'cameraBusy';
  if (vision.mode !== 'off' && vision.backend === 'unsupported') return 'visionUnsupported';
  return null;
}

type OrbPalette = {
  ambient: string;
  halo: string;
  coreLight: string;
  coreMid: string;
  coreDeep: string;
  dot: string;
};

const ORB_PALETTES: Record<CallPhase, OrbPalette> = {
  connecting: {
    ambient: '#1E293B',
    halo: '#94A3B8',
    coreLight: '#E2E8F0',
    coreMid: '#64748B',
    coreDeep: '#1E293B',
    dot: '#FBBF24',
  },
  listening: {
    ambient: '#0C4A6E',
    halo: '#38BDF8',
    coreLight: '#E0F2FE',
    coreMid: '#38BDF8',
    coreDeep: '#1D4ED8',
    dot: '#34D399',
  },
  speaking: {
    ambient: '#312E81',
    halo: '#818CF8',
    coreLight: '#EDE9FE',
    coreMid: '#60A5FA',
    coreDeep: '#4338CA',
    dot: '#60A5FA',
  },
  ready: {
    ambient: '#0C4A6E',
    halo: '#38BDF8',
    coreLight: '#BAE6FD',
    coreMid: '#2563EB',
    coreDeep: '#1E3A8A',
    dot: '#34D399',
  },
  muted: {
    ambient: '#18181B',
    halo: '#52525B',
    coreLight: '#A1A1AA',
    coreMid: '#3F3F46',
    coreDeep: '#18181B',
    dot: '#71717A',
  },
  disconnected: {
    ambient: '#18181B',
    halo: '#52525B',
    coreLight: '#A1A1AA',
    coreMid: '#3F3F46',
    coreDeep: '#18181B',
    dot: '#EF4444',
  },
  failed: {
    ambient: '#2A1215',
    halo: '#F87171',
    coreLight: '#FECACA',
    coreMid: '#DC2626',
    coreDeep: '#450A0A',
    dot: '#EF4444',
  },
};

/**
 * Pure SVG + RN Animated organic breathing orb (OpenAI AVM / Grok Voice inspired).
 * Responds smoothly to lifecycle phase and audio level without jitter.
 */
function LiveVoiceOrb({phase, level, compact = false}: {phase: CallPhase; level: number; compact?: boolean}) {
  const [breath] = useState(() => new Animated.Value(0));
  const [drift] = useState(() => new Animated.Value(0));
  const [energy] = useState(() => new Animated.Value(0));
  const palette = ORB_PALETTES[phase];
  const active = phase === 'listening' || phase === 'speaking' || phase === 'ready';
  const size = compact ? 152 : 220;

  useEffect(() => {
    const duration = phase === 'speaking' ? 1650 : phase === 'connecting' ? 2200 : 2800;
    const loop = Animated.loop(
      Animated.sequence([
        Animated.timing(breath, {toValue: 1, duration, easing: Easing.inOut(Easing.sin), useNativeDriver: true}),
        Animated.timing(breath, {toValue: 0, duration, easing: Easing.inOut(Easing.sin), useNativeDriver: true}),
      ]),
    );
    const driftLoop = Animated.loop(
      Animated.sequence([
        Animated.timing(drift, {toValue: 1, duration: Math.round(duration * 1.35), easing: Easing.inOut(Easing.sin), useNativeDriver: true}),
        Animated.timing(drift, {toValue: 0, duration: Math.round(duration * 1.35), easing: Easing.inOut(Easing.sin), useNativeDriver: true}),
      ]),
    );
    loop.start();
    driftLoop.start();
    return () => {
      loop.stop();
      driftLoop.stop();
    };
  }, [breath, drift, phase]);

  useEffect(() => {
    const clamped = active ? Math.max(0, Math.min(1, level)) : 0;
    const target = phase === 'speaking' ? Math.max(0.32, clamped) : clamped;
    Animated.timing(energy, {
      toValue: target,
      duration: 240,
      easing: Easing.out(Easing.quad),
      useNativeDriver: true,
    }).start();
  }, [active, energy, level, phase]);

  const outerScale = Animated.add(
    breath.interpolate({inputRange: [0, 1], outputRange: [0.96, phase === 'speaking' ? 1.12 : 1.05]}),
    energy.interpolate({inputRange: [0, 1], outputRange: [0, 0.14]}),
  );
  const outerOpacity = breath.interpolate({
    inputRange: [0, 1],
    outputRange: [active ? 0.22 : 0.1, active ? 0.42 : 0.18],
  });
  const coreScale = Animated.add(
    breath.interpolate({inputRange: [0, 1], outputRange: [0.97, phase === 'speaking' ? 1.06 : 1.025]}),
    energy.interpolate({inputRange: [0, 1], outputRange: [0, 0.08]}),
  );
  const ringScale = drift.interpolate({inputRange: [0, 1], outputRange: [0.92, 1.07]});
  const ringOpacity = drift.interpolate({inputRange: [0, 1], outputRange: [0.16, 0.36]});

  return (
    <View testID="live-voice-orb" style={[styles.orbStage, {width: size + 64, height: size + 64}]}>
      <Animated.View
        pointerEvents="none"
        style={[
          styles.orbAura,
          {
            width: size + 56,
            height: size + 56,
            borderRadius: (size + 56) / 2,
            backgroundColor: palette.halo,
            opacity: outerOpacity,
            transform: [{scale: outerScale}],
          },
        ]}
      />
      <Animated.View
        pointerEvents="none"
        style={[
          styles.orbRing,
          {
            width: size + 18,
            height: size + 18,
            borderRadius: (size + 18) / 2,
            borderColor: palette.coreLight,
            opacity: ringOpacity,
            transform: [{scale: ringScale}],
          },
        ]}
      />
      <Animated.View style={{width: size, height: size, transform: [{scale: coreScale}]}}>
        <Svg width={size} height={size} viewBox="0 0 220 220">
          <Defs>
            <RadialGradient id="orbCore" cx="38%" cy="32%" r="68%" fx="34%" fy="28%">
              <Stop offset="0%" stopColor={palette.coreLight} stopOpacity="0.98"/>
              <Stop offset="42%" stopColor={palette.coreMid} stopOpacity="0.92"/>
              <Stop offset="85%" stopColor={palette.coreDeep} stopOpacity="0.96"/>
              <Stop offset="100%" stopColor="#090A0F" stopOpacity="0.9"/>
            </RadialGradient>
            <RadialGradient id="orbHighlight" cx="30%" cy="24%" r="42%">
              <Stop offset="0%" stopColor="#FFFFFF" stopOpacity="0.58"/>
              <Stop offset="65%" stopColor="#FFFFFF" stopOpacity="0.08"/>
              <Stop offset="100%" stopColor="#FFFFFF" stopOpacity="0"/>
            </RadialGradient>
          </Defs>
          <Circle cx="110" cy="110" r="98" fill="url(#orbCore)"/>
          <Circle cx="110" cy="110" r="98" fill="url(#orbHighlight)"/>
          <Circle cx="110" cy="110" r="97" fill="none" stroke="rgba(255,255,255,0.22)" strokeWidth="1.2"/>
        </Svg>
      </Animated.View>
    </View>
  );
}

/** Subtle animated breathing dot used in the top status capsule and camera watching badge. */
function BreathingDot({color, pulse = true, size = 7}: {color: string; pulse?: boolean; size?: number}) {
  const [opacity] = useState(() => new Animated.Value(1));
  useEffect(() => {
    if (!pulse) {
      opacity.setValue(0.85);
      return;
    }
    const loop = Animated.loop(
      Animated.sequence([
        Animated.timing(opacity, {toValue: 0.35, duration: 950, easing: Easing.inOut(Easing.sin), useNativeDriver: true}),
        Animated.timing(opacity, {toValue: 1, duration: 950, easing: Easing.inOut(Easing.sin), useNativeDriver: true}),
      ]),
    );
    loop.start();
    return () => { loop.stop(); };
  }, [opacity, pulse]);
  return <Animated.View style={{width: size, height: size, borderRadius: size / 2, backgroundColor: color, opacity}}/>;
}

export type LiveVisionCallSheetProps = {
  /** Controls visibility of the full-screen call modal. Defaults to `Boolean(voice)`. */
  open?: boolean;
  voice: LiveTalkState | null;
  vision: LiveVisionState;
  language: Lang;
  level: number;
  /** The accessible connection status (Connecting…, Listening…), already localised. */
  statusLabel: string;
  disconnected: boolean;
  /** Extra rows the chat owns (fal key prompt, Gemini audio settings, reconnect). */
  children?: React.ReactNode;
  onToggleMic: () => void;
  onHangUp: () => void;
  onVisionMode: (mode: VisionMode) => void;
  onFlip: () => void;
  /** Opens in-app audio settings (`/system-ai?section=audio`). */
  onOpenAudioSettings?: () => void;
};

export function LiveVisionCallSheet(props: LiveVisionCallSheetProps) {
  const {voice, vision, language, disconnected} = props;
  const open = props.open ?? Boolean(voice);
  const text = callSheetText(language);
  const zh = language === 'zh';
  const insets = useSafeAreaInsets();
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [captionsVisible, setCaptionsVisible] = useState(true);
  const [elapsed, setElapsed] = useState<{sessionId: string | null; seconds: number}>({sessionId: null, seconds: 0});

  // The engine for the next call (Gemini Live 4 by default, FAL AI as the fallback).
  const next = useLiveProvider();
  const engine = engineLabel(voice?.provider) ?? engineLabel(next.provider);
  const phase = deriveCallPhase(voice, disconnected);
  const palette = ORB_PALETTES[phase];
  const task = taskHint(voice?.task ?? null);
  const notice = visionNotice(vision);
  const failure = callErrorText(voice?.error, voice?.errorDetail, language);
  const cameraOn = vision.mode === 'camera';
  const screenOn = vision.mode === 'screen';
  const activeSessionId = voice?.sessionId ?? null;
  const isConnected = open && Boolean(voice) && voice?.lifecycle === 'active';
  const elapsedSeconds = open && activeSessionId && elapsed.sessionId === activeSessionId ? elapsed.seconds : 0;
  const showSettings = open && settingsOpen;

  useEffect(() => {
    if (!open || !activeSessionId || !isConnected) return;
    const timer = setInterval(() => {
      setElapsed(prev => ({
        sessionId: activeSessionId,
        seconds: prev.sessionId === activeSessionId ? prev.seconds + 1 : 1,
      }));
    }, 1000);
    return () => { clearInterval(timer); };
  }, [open, activeSessionId, isConnected]);

  const statusHeadline = (() => {
    if (phase === 'connecting') return text.statusConnecting;
    if (phase === 'failed') return text.statusFailed;
    if (phase === 'disconnected') return text.statusDisconnected;
    const duration = formatCallDuration(elapsedSeconds);
    if (phase === 'muted') return `${text.statusMuted} ${duration}`;
    if (phase === 'speaking') return `${text.statusSpeaking} ${duration}`;
    if (phase === 'listening') return `${text.statusListening} ${duration}`;
    return `${text.statusInCall} ${duration}`;
  })();

  const handleOpenAudioSettings = () => {
    setSettingsOpen(false);
    if (props.onOpenAudioSettings) {
      props.onOpenAudioSettings();
      return;
    }
    void openVoiceSettings().catch(() => {});
  };

  const hasCaptions = Boolean(voice?.output?.text || voice?.input?.text);
  const topInset = Math.max(insets.top, 16) + 8;
  const bottomInset = Math.max(insets.bottom, 24) + 12;

  return (
    <Modal
      visible={open}
      animationType="fade"
      presentationStyle="fullScreen"
      statusBarTranslucent
      onRequestClose={props.onHangUp}
    >
      <View testID="live-vision-call-sheet" style={styles.screen}>
        <StatusBar barStyle="light-content"/>

        {/* Background layer: full-bleed camera viewfinder OR midnight radial ambient glow */}
        {cameraOn ? (
          <View
            testID="live-camera-preview"
            accessible
            accessibilityLabel={vision.facing === 'front' ? text.cameraFront : text.cameraBack}
            style={StyleSheet.absoluteFill}
          >
            {NativePreview ? <NativePreview style={StyleSheet.absoluteFill}/> : null}
            <Svg pointerEvents="none" width="100%" height="100%" style={StyleSheet.absoluteFill}>
              <Defs>
                <LinearGradient id="cameraTopScrim" x1="0" y1="0" x2="0" y2="1">
                  <Stop offset="0%" stopColor="#090A0F" stopOpacity="0.68"/>
                  <Stop offset="26%" stopColor="#090A0F" stopOpacity="0"/>
                </LinearGradient>
                <LinearGradient id="cameraBottomScrim" x1="0" y1="0" x2="0" y2="1">
                  <Stop offset="58%" stopColor="#090A0F" stopOpacity="0"/>
                  <Stop offset="100%" stopColor="#090A0F" stopOpacity="0.82"/>
                </LinearGradient>
              </Defs>
              <Rect x="0" y="0" width="100%" height="100%" fill="url(#cameraTopScrim)"/>
              <Rect x="0" y="0" width="100%" height="100%" fill="url(#cameraBottomScrim)"/>
            </Svg>
          </View>
        ) : (
          <View pointerEvents="none" style={StyleSheet.absoluteFill}>
            <Svg width="100%" height="100%" style={StyleSheet.absoluteFill}>
              <Defs>
                <RadialGradient id="ambientGlow" cx="50%" cy="44%" r="58%">
                  <Stop offset="0%" stopColor={palette.ambient} stopOpacity="0.58"/>
                  <Stop offset="55%" stopColor={palette.ambient} stopOpacity="0.16"/>
                  <Stop offset="100%" stopColor="#090A0F" stopOpacity="0"/>
                </RadialGradient>
              </Defs>
              <Rect x="0" y="0" width="100%" height="100%" fill="#090A0F"/>
              <Rect x="0" y="0" width="100%" height="100%" fill="url(#ambientGlow)"/>
            </Svg>
          </View>
        )}

        {/* Top minimal status bar */}
        <View style={[styles.topBar, {paddingTop: topInset}]}>
          <Pressable
            testID="live-status-pill"
            accessibilityRole="button"
            accessibilityLabel={engine ? `${props.statusLabel}, ${text.engine}: ${engine}` : props.statusLabel}
            accessibilityState={{expanded: showSettings}}
            onPress={() => setSettingsOpen(prev => !prev)}
            style={styles.statusPill}
          >
            <BreathingDot color={palette.dot} pulse={phase !== 'muted' && phase !== 'disconnected' && phase !== 'failed'}/>
            <Text style={[chatType.bodySmMedium(zh), styles.statusText]} numberOfLines={1}>
              {statusHeadline}
            </Text>
            {!!engine && (
              <>
                <View style={styles.pillDivider}/>
                <Text testID="live-engine-badge" style={[chatType.bodySm(zh), styles.engineTag]} numberOfLines={1}>
                  {engine}
                </Text>
              </>
            )}
          </Pressable>

          <View style={styles.topActions}>
            {cameraOn && (
              <Pressable
                testID="live-vision-flip"
                accessibilityRole="button"
                accessibilityLabel={text.flip}
                accessibilityHint={vision.facing === 'front' ? text.cameraBack : text.cameraFront}
                accessibilityState={{disabled: disconnected}}
                disabled={disconnected}
                onPress={props.onFlip}
                style={[styles.topIconButton, disconnected && styles.dim]}
              >
                <CallIcon name="flip" size={19} color="#FFFFFF"/>
              </Pressable>
            )}
            <Pressable
              testID="live-captions-toggle"
              accessibilityRole="button"
              accessibilityLabel={captionsVisible ? text.captionsHide : text.captionsShow}
              accessibilityState={{selected: captionsVisible}}
              onPress={() => setCaptionsVisible(prev => !prev)}
              style={[styles.topIconButton, captionsVisible && styles.topIconButtonActive]}
            >
              <CallIcon name="captions" size={19} color="#FFFFFF"/>
            </Pressable>
            <Pressable
              testID="live-settings-button"
              accessibilityRole="button"
              accessibilityLabel={text.settings}
              accessibilityState={{expanded: showSettings}}
              onPress={() => setSettingsOpen(prev => !prev)}
              style={[styles.topIconButton, showSettings && styles.topIconButtonActive]}
            >
              <CallIcon name="settings" size={19} color="#FFFFFF"/>
            </Pressable>
          </View>
        </View>

        {/* Lightweight floating settings & engine switcher popover */}
        {showSettings && (
          <View testID="live-engine-picker" style={[styles.settingsPopover, {top: topInset + 52}]}>
            <View style={styles.settingsHeader}>
              <Text style={[chatType.bodySmMedium(zh), styles.settingsTitle]}>{text.engine}</Text>
              <Text style={[chatType.bodySm(zh), styles.settingsHint]}>{text.nextCall}</Text>
            </View>
            <View style={styles.engineChipRow}>
              {LIVE_PROVIDERS.map(option => {
                const selected = (next.provider ?? voice?.provider) === option;
                return (
                  <Pressable
                    key={option}
                    testID={`live-engine-${option}`}
                    accessibilityRole="radio"
                    accessibilityState={{selected, disabled: next.busy}}
                    disabled={next.busy}
                    onPress={() => { if (!selected) void next.choose(option); }}
                    style={[styles.engineChip, selected && styles.engineChipOn]}
                  >
                    <Text style={[chatType.bodySmMedium(zh), selected ? styles.engineChipTextOn : styles.engineChipText]}>
                      {engineLabel(option)}
                    </Text>
                  </Pressable>
                );
              })}
            </View>
            <View style={styles.settingsDivider}/>
            <Pressable
              testID="live-settings-audio-link"
              accessibilityRole="button"
              accessibilityLabel={text.audioSettings}
              onPress={handleOpenAudioSettings}
              style={styles.settingsLinkRow}
            >
              <Text style={[chatType.bodySmMedium(zh), styles.settingsLinkText]}>{text.audioSettings}</Text>
              <CallIcon name="chevronRight" size={16} color="rgba(255,255,255,0.68)"/>
            </Pressable>
          </View>
        )}

        {/* Secondary floating status pills: dispatched task or camera watching indicator */}
        <View pointerEvents="box-none" style={styles.subHeader}>
          {task && (
            <View
              testID="live-task-pill"
              accessible
              accessibilityLiveRegion="polite"
              accessibilityLabel={task.busy ? text.taskBusy : text.taskDone}
              style={styles.floatingPill}
            >
              <BreathingDot color={task.busy ? '#60A5FA' : '#34D399'} pulse={task.busy} size={6}/>
              <Text style={[chatType.bodySm(zh), styles.floatingPillText]} numberOfLines={1}>
                {task.busy ? text.taskBusy : text.taskDone}
              </Text>
            </View>
          )}
          {cameraOn && (
            <View
              testID="live-camera-watching-dot"
              accessible
              accessibilityLiveRegion="polite"
              accessibilityLabel={text.watchingAndListening}
              style={styles.floatingPill}
            >
              <BreathingDot color="#34D399" pulse={!disconnected && !voice?.muted} size={6}/>
              <Text style={[chatType.bodySm(zh), styles.floatingPillText]} numberOfLines={1}>
                {text.watchingAndListening}
              </Text>
            </View>
          )}
        </View>

        {/* Center immersive stage */}
        <View style={[styles.centerStage, cameraOn && styles.centerStageCamera]}>
          {!cameraOn && (
            <View
              testID={screenOn ? 'live-screen-stage' : 'live-voice-stage'}
              accessible
              accessibilityLabel={props.statusLabel}
              accessibilityLiveRegion="polite"
              style={styles.orbContainer}
            >
              <LiveVoiceOrb phase={phase} level={props.level} compact={screenOn}/>
              {screenOn && (
                <View
                  testID="live-screen-bar"
                  accessible
                  accessibilityLiveRegion="polite"
                  accessibilityLabel={text.lookingAtScreen}
                  style={styles.screenPill}
                >
                  <CallIcon name="screen" size={15} color="#60A5FA"/>
                  <Text style={[chatType.bodySmMedium(zh), styles.screenPillText]} numberOfLines={1}>
                    {text.lookingAtScreen} · {text.screenRate}
                  </Text>
                </View>
              )}
            </View>
          )}

          {captionsVisible && hasCaptions && (
            <View testID="live-captions" style={[styles.captionsBox, cameraOn && styles.captionsCamera]}>
              {!!voice?.input?.text && (
                <Text numberOfLines={2} style={[chatType.bodyMd(zh), styles.captionInput]}>
                  {voice.input.text}
                </Text>
              )}
              {!!voice?.output?.text && (
                <Text numberOfLines={2} style={[chatType.bodyLg(zh), styles.captionOutput]}>
                  {voice.output.text}
                </Text>
              )}
            </View>
          )}

          {!!failure && (phase === 'failed' || phase === 'disconnected') && (
            <View testID="live-call-error" style={styles.errorCard}>
              <Text style={[chatType.bodyMd(zh), styles.errorMessage]}>{failure.message}</Text>
              {!!failure.detail && (
                <Text testID="live-call-error-detail" selectable numberOfLines={3} style={[chatType.bodySm(zh), styles.errorDetail]}>
                  {failure.detail}
                </Text>
              )}
            </View>
          )}

          {!!props.children && (
            <View style={styles.childrenSlot}>
              {props.children}
            </View>
          )}
        </View>

        {/* Vision notice pill */}
        {notice && (
          <View style={styles.noticeWrap}>
            <Text testID="live-vision-notice" style={[chatType.bodySm(zh), styles.noticeText]}>
              {text[notice]}
            </Text>
          </View>
        )}

        {/* Bottom 4-button circular frosted-glass control bar (OpenAI / Grok thumb zone) */}
        <View testID="live-bottom-controls" style={[styles.controlsBar, {paddingBottom: bottomInset}]}>
          <Pressable
            testID="live-vision-camera"
            accessibilityRole="button"
            accessibilityLabel={cameraOn ? text.cameraOff : text.camera}
            accessibilityState={{selected: cameraOn, disabled: disconnected || !vision.supported}}
            disabled={disconnected || !vision.supported}
            onPress={() => props.onVisionMode(cameraOn ? 'off' : 'camera')}
            style={[styles.controlBtn, cameraOn && styles.controlBtnActive, (disconnected || !vision.supported) && styles.dim]}
          >
            <CallIcon name="camera" size={23} color={cameraOn ? '#090A0F' : '#FFFFFF'}/>
          </Pressable>

          <Pressable
            testID="live-vision-screen"
            accessibilityRole="button"
            accessibilityLabel={screenOn ? text.screenStop : text.screen}
            accessibilityState={{selected: screenOn, disabled: disconnected || !vision.supported}}
            disabled={disconnected || !vision.supported}
            onPress={() => props.onVisionMode(screenOn ? 'off' : 'screen')}
            style={[styles.controlBtn, screenOn && styles.controlBtnActive, (disconnected || !vision.supported) && styles.dim]}
          >
            <CallIcon name="screen" size={23} color={screenOn ? '#090A0F' : '#FFFFFF'}/>
          </Pressable>

          <Pressable
            testID="live-talk-mic"
            accessibilityRole="button"
            accessibilityLabel={voice?.muted ? text.unmute : text.mute}
            accessibilityState={{disabled: disconnected, selected: Boolean(voice?.muted)}}
            disabled={disconnected}
            onPress={props.onToggleMic}
            style={[styles.controlBtn, voice?.muted && styles.controlBtnActive, disconnected && styles.dim]}
          >
            <CallIcon name={voice?.muted ? 'micOff' : 'mic'} size={23} color={voice?.muted ? '#090A0F' : '#FFFFFF'}/>
          </Pressable>

          <Pressable
            testID="live-talk-close"
            accessibilityRole="button"
            accessibilityLabel={text.hangUp}
            onPress={props.onHangUp}
            style={[styles.controlBtn, styles.hangUpBtn]}
          >
            <CallIcon name="hangUp" size={24} color="#FFFFFF"/>
          </Pressable>
        </View>
      </View>
    </Modal>
  );
}

const styles = StyleSheet.create({
  screen: {
    flex: 1,
    backgroundColor: '#090A0F',
  },
  topBar: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    paddingHorizontal: 18,
    gap: 12,
    zIndex: 10,
  },
  statusPill: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    height: 36,
    maxWidth: '68%',
    paddingHorizontal: 13,
    borderRadius: 18,
    backgroundColor: 'rgba(255,255,255,0.10)',
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: 'rgba(255,255,255,0.14)',
  },
  statusText: {
    color: 'rgba(255,255,255,0.92)',
    flexShrink: 1,
  },
  pillDivider: {
    width: 1,
    height: 12,
    backgroundColor: 'rgba(255,255,255,0.22)',
  },
  engineTag: {
    color: 'rgba(255,255,255,0.68)',
    flexShrink: 0,
  },
  topActions: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
  },
  topIconButton: {
    width: 38,
    height: 38,
    borderRadius: 19,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: 'rgba(255,255,255,0.10)',
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: 'rgba(255,255,255,0.14)',
  },
  topIconButtonActive: {
    backgroundColor: 'rgba(255,255,255,0.22)',
    borderColor: 'rgba(255,255,255,0.30)',
  },
  settingsPopover: {
    position: 'absolute',
    right: 18,
    width: 248,
    padding: 14,
    borderRadius: 18,
    backgroundColor: 'rgba(18,20,28,0.94)',
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: 'rgba(255,255,255,0.14)',
    zIndex: 20,
    gap: 10,
  },
  settingsHeader: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
  },
  settingsTitle: {
    color: 'rgba(255,255,255,0.92)',
  },
  settingsHint: {
    color: 'rgba(255,255,255,0.48)',
  },
  engineChipRow: {
    flexDirection: 'row',
    gap: 8,
  },
  engineChip: {
    flex: 1,
    height: 34,
    borderRadius: 12,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: 'rgba(255,255,255,0.08)',
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: 'rgba(255,255,255,0.12)',
  },
  engineChipOn: {
    backgroundColor: '#FFFFFF',
    borderColor: '#FFFFFF',
  },
  engineChipText: {
    color: 'rgba(255,255,255,0.82)',
  },
  engineChipTextOn: {
    color: '#090A0F',
  },
  settingsDivider: {
    height: StyleSheet.hairlineWidth,
    backgroundColor: 'rgba(255,255,255,0.12)',
  },
  settingsLinkRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    paddingVertical: 4,
  },
  settingsLinkText: {
    color: 'rgba(255,255,255,0.88)',
  },
  subHeader: {
    flexDirection: 'row',
    flexWrap: 'wrap',
    alignItems: 'center',
    paddingHorizontal: 18,
    paddingTop: 10,
    gap: 8,
    zIndex: 5,
  },
  floatingPill: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 7,
    height: 28,
    paddingHorizontal: 11,
    borderRadius: 14,
    backgroundColor: 'rgba(15,17,24,0.62)',
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: 'rgba(255,255,255,0.14)',
  },
  floatingPillText: {
    color: 'rgba(255,255,255,0.84)',
  },
  centerStage: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    paddingHorizontal: 28,
    gap: 24,
  },
  centerStageCamera: {
    justifyContent: 'flex-end',
    paddingBottom: 24,
  },
  orbContainer: {
    alignItems: 'center',
    justifyContent: 'center',
    gap: 20,
  },
  orbStage: {
    alignItems: 'center',
    justifyContent: 'center',
  },
  orbAura: {
    position: 'absolute',
  },
  orbRing: {
    position: 'absolute',
    borderWidth: 1,
  },
  screenPill: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    height: 34,
    paddingHorizontal: 14,
    borderRadius: 17,
    backgroundColor: 'rgba(255,255,255,0.10)',
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: 'rgba(96,165,250,0.34)',
  },
  screenPillText: {
    color: 'rgba(255,255,255,0.90)',
  },
  captionsBox: {
    width: '100%',
    maxWidth: 340,
    alignItems: 'center',
    gap: 8,
    paddingHorizontal: 12,
  },
  captionsCamera: {
    paddingVertical: 10,
    paddingHorizontal: 16,
    borderRadius: 16,
    backgroundColor: 'rgba(9,10,15,0.52)',
  },
  captionInput: {
    color: 'rgba(255,255,255,0.62)',
    textAlign: 'center',
  },
  captionOutput: {
    color: 'rgba(255,255,255,0.90)',
    textAlign: 'center',
  },
  childrenSlot: {
    alignItems: 'center',
    gap: 10,
    marginTop: 4,
  },
  errorCard: {
    marginTop: 12,
    marginHorizontal: 24,
    paddingVertical: 12,
    paddingHorizontal: 16,
    borderRadius: 16,
    backgroundColor: 'rgba(239,68,68,0.16)',
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: 'rgba(239,68,68,0.45)',
  },
  errorMessage: {
    color: '#FFFFFF',
    textAlign: 'center',
  },
  errorDetail: {
    marginTop: 6,
    color: 'rgba(255,255,255,0.66)',
    textAlign: 'center',
  },
  noticeWrap: {
    alignItems: 'center',
    paddingHorizontal: 24,
    marginBottom: 14,
  },
  noticeText: {
    color: 'rgba(255,255,255,0.74)',
    textAlign: 'center',
    paddingHorizontal: 14,
    paddingVertical: 6,
    borderRadius: 12,
    backgroundColor: 'rgba(255,255,255,0.08)',
    overflow: 'hidden',
  },
  controlsBar: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    gap: 20,
    paddingHorizontal: 24,
    paddingTop: 8,
  },
  controlBtn: {
    width: 60,
    height: 60,
    borderRadius: 30,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: 'rgba(255,255,255,0.14)',
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: 'rgba(255,255,255,0.18)',
  },
  controlBtnActive: {
    backgroundColor: '#FFFFFF',
    borderColor: '#FFFFFF',
  },
  hangUpBtn: {
    backgroundColor: '#EF4444',
    borderColor: '#EF4444',
  },
  dim: {
    opacity: 0.38,
  },
});
