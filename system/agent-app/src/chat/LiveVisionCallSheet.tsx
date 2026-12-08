import React, {useState} from 'react';
import {PermissionsAndroid, Platform, Pressable, StyleSheet, Text, View, type LayoutChangeEvent} from 'react-native';
import {requireNativeView} from 'expo';
import {SvgXml} from 'react-native-svg';
import {VoiceEffect} from '../native/VoiceEffect';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {
  engineLabel, LIVE_PROVIDERS, taskHint, useLiveProvider,
  type LiveTalkState, type LiveVisionState, type VisionMode,
} from './useLiveTalk';

/**
 * Live Talk's call sheet, Doubao-style and restrained: one engine badge, what Taku is looking at
 * (a native camera thumbnail or a quiet "looking at your screen" bar), a light pill for a task the
 * call dispatched, the captions, a three-way vision switch, then mute · flip · hang up.
 *
 * The camera thumbnail is a native view drawn from the frames the model receives, so no image
 * crosses the JS bridge and the camera has a single client.
 */

type Lang = 'zh' | 'en';
const EN = {
    camera: 'Camera', screen: 'Screen', voiceOnly: 'Voice only', mute: 'Mute', unmute: 'Unmute', flip: 'Flip camera',
    hangUp: 'Hang up', lookingAtScreen: 'Looking at your screen', screenRate: 'one frame per second at most',
    cameraFront: 'Front camera', cameraBack: 'Back camera', engine: 'Voice engine', nextCall: 'Applies from the next call',
    taskBusy: 'Working on a task', taskDone: 'Task update ready', visionMode: 'What Taku sees',
    cameraPermission: 'Camera not allowed — voice only', screenDenied: 'Screen sharing not allowed', cameraBusy: 'Camera unavailable',
    visionUnsupported: 'This assistant version cannot see yet', visionMissing: 'Vision needs a newer app build',
};
export type CallSheetText = Record<keyof typeof EN, string>;
const TEXT: Record<Lang, CallSheetText> = {
  en: EN,
  zh: {
    camera: '摄像头', screen: '屏幕共享', voiceOnly: '纯语音', mute: '静音', unmute: '取消静音', flip: '翻转镜头',
    hangUp: '挂断', lookingAtScreen: '正在共享屏幕', screenRate: '每秒最多一帧',
    cameraFront: '前置镜头', cameraBack: '后置镜头', engine: '通话引擎', nextCall: '下次通话生效',
    taskBusy: '正在处理任务', taskDone: '任务有新进展', visionMode: '让 Taku 看什么',
    cameraPermission: '未获得相机权限，已切到纯语音', screenDenied: '未允许屏幕共享', cameraBusy: '镜头暂不可用',
    visionUnsupported: '当前助手版本还不能看画面', visionMissing: '看画面需要更新 App',
  },
};
export const callSheetText = (language: Lang): CallSheetText => TEXT[language];

/** Minimal stroke icons (24 dp, 1.6 stroke, currentColor), in the chat's own outline style. */
const STROKE = 'fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"';
const HANDSET = 'M21 16.4v2.7a1.8 1.8 0 0 1-2 1.8 17.8 17.8 0 0 1-7.8-2.8 17.5 17.5 0 0 1-5.4-5.4A17.8 17.8 0 0 1 3 4.9 1.8 1.8 0 0 1 4.8 3h2.7a1.8 1.8 0 0 1 1.8 1.5c.1.9.3 1.7.6 2.5a1.8 1.8 0 0 1-.4 1.9L8.4 10a14.4 14.4 0 0 0 5.4 5.4l1.1-1.1a1.8 1.8 0 0 1 1.9-.4c.8.3 1.6.5 2.5.6a1.8 1.8 0 0 1 1.7 1.9z';
const ICONS = {
  /** The chat's call button: a plain handset, never the waveform the dictation mic suggests. */
  phone: `<svg viewBox="0 0 24 24" ${STROKE}><path d="${HANDSET}"/></svg>`,
  hangUp: `<svg viewBox="0 0 24 24" ${STROKE}><g transform="rotate(135 12 12)"><path d="${HANDSET}"/></g></svg>`,
  mic: `<svg viewBox="0 0 24 24" ${STROKE}><rect x="9" y="3" width="6" height="11" rx="3"/><path d="M5.5 11a6.5 6.5 0 0 0 13 0M12 17.5V21"/></svg>`,
  micOff: `<svg viewBox="0 0 24 24" ${STROKE}><path d="M15 9.3V6a3 3 0 0 0-5.7-1.3M9 9v2a3 3 0 0 0 4.9 2.3M18.5 11a6.5 6.5 0 0 1-.7 2.9M5.5 11a6.5 6.5 0 0 0 10.4 5.2M12 17.5V21M3 3l18 18"/></svg>`,
  flip: `<svg viewBox="0 0 24 24" ${STROKE}><path d="M4 8.5A2 2 0 0 1 6 6.5h2l1.5-2h5l1.5 2h2a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2z"/><path d="M9 12.5a3 3 0 0 1 5.2-2M15 12.5a3 3 0 0 1-5.2 2M14.2 8.6v1.9h-1.9M9.8 16.4v-1.9h1.9"/></svg>`,
  camera: `<svg viewBox="0 0 24 24" ${STROKE}><rect x="3" y="6.5" width="13" height="11" rx="2"/><path d="m16 10.5 5-3v9l-5-3"/></svg>`,
  screen: `<svg viewBox="0 0 24 24" ${STROKE}><rect x="6.5" y="2.5" width="11" height="19" rx="2.2"/><path d="M10.5 18.5h3"/></svg>`,
  voiceOnly: `<svg viewBox="0 0 24 24" ${STROKE}><path d="M4 10v4M8 7v10M12 4v16M16 7v10M20 10v4"/></svg>`,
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

/** The hint line under the vision switch, if any: a failure first, then a backend that cannot see. */
export function visionNotice(vision: LiveVisionState): keyof CallSheetText | null {
  if (!vision.supported) return 'visionMissing';
  if (vision.error === 'CAMERA_PERMISSION') return 'cameraPermission';
  if (vision.error === 'SCREEN_DENIED') return 'screenDenied';
  if (vision.error?.startsWith('CAMERA_')) return 'cameraBusy';
  if (vision.mode !== 'off' && vision.backend === 'unsupported') return 'visionUnsupported';
  return null;
}

export type LiveVisionCallSheetProps = {
  voice: LiveTalkState;
  vision: LiveVisionState;
  language: Lang;
  level: number;
  /** The accessible connection status (Connecting…, Listening…), already localised. */
  statusLabel: string;
  bottom: number;
  onLayout?: (event: LayoutChangeEvent) => void;
  disconnected: boolean;
  /** Extra rows the chat owns (fal key prompt, reconnect), rendered under the captions. */
  children?: React.ReactNode;
  onToggleMic: () => void;
  onHangUp: () => void;
  onVisionMode: (mode: VisionMode) => void;
  onFlip: () => void;
};

export function LiveVisionCallSheet(props: LiveVisionCallSheetProps) {
  const {voice, vision, language, disconnected} = props;
  const text = callSheetText(language);
  const zh = language === 'zh';
  const [engineOpen, setEngineOpen] = useState(false);
  // The engine for the next call (Gemini Live 4 by default, FAL AI as the fallback).
  const next = useLiveProvider();
  const engine = engineLabel(voice.provider) ?? engineLabel(next.provider);
  const task = taskHint(voice.task);
  const notice = visionNotice(vision);
  const cameraOn = vision.mode === 'camera';
  return <View testID="live-vision-call-sheet" style={[styles.sheet, {bottom: props.bottom}]} onLayout={props.onLayout}>
    <View style={styles.topRow}>
      <View style={styles.badges}>
        {!!engine && <Pressable testID="live-engine-badge" accessibilityRole="button" accessibilityLabel={`${text.engine}: ${engine}`}
          accessibilityState={{expanded: engineOpen}} onPress={() => setEngineOpen(!engineOpen)}
          style={styles.badge}>
          <View style={[styles.dot, {backgroundColor: disconnected ? chatColors.textTertiary : chatColors.statusDone}]}/>
          <Text style={[chatType.bodySmMedium(zh), styles.badgeText]}>{engine}</Text>
        </Pressable>}
        {task && <View testID="live-task-pill" accessible accessibilityLiveRegion="polite"
          accessibilityLabel={task.busy ? text.taskBusy : text.taskDone} style={styles.badge}>
          <View style={[styles.dot, {backgroundColor: task.busy ? chatColors.statusProgress : chatColors.statusDone}]}/>
          <Text style={[chatType.bodySm(zh), styles.badgeText]} numberOfLines={1}>{task.busy ? text.taskBusy : text.taskDone}</Text>
        </View>}
        {vision.mode === 'screen' && <View testID="live-screen-bar" accessible accessibilityLiveRegion="polite"
          accessibilityLabel={text.lookingAtScreen} style={styles.badge}>
          <View style={[styles.dot, {backgroundColor: chatColors.brand}]}/>
          <Text style={[chatType.bodySm(zh), styles.badgeText]} numberOfLines={1}>{text.lookingAtScreen} · {text.screenRate}</Text>
        </View>}
      </View>
      {cameraOn && <View testID="live-camera-preview" accessible accessibilityLabel={vision.facing === 'front' ? text.cameraFront : text.cameraBack}
        style={styles.preview}>
        {NativePreview ? <NativePreview style={StyleSheet.absoluteFill}/> : null}
      </View>}
    </View>
    {engineOpen && <View testID="live-engine-picker" style={styles.engineRow}>
      {LIVE_PROVIDERS.map(option => {
        const selected = (next.provider ?? voice.provider) === option;
        return <Pressable key={option} testID={`live-engine-${option}`} accessibilityRole="radio" accessibilityState={{selected, disabled: next.busy}}
          disabled={next.busy} onPress={() => { if (!selected) void next.choose(option); }} style={[styles.chip, selected && styles.chipOn]}>
          <Text style={[chatType.bodySmMedium(zh), selected ? styles.chipTextOn : styles.badgeText]}>{engineLabel(option)}</Text>
        </Pressable>;
      })}
      <Text style={[chatType.bodySm(zh), styles.muted]}>{text.nextCall}</Text>
    </View>}
    <View style={styles.transcript}>
      <View accessible accessibilityLabel={props.statusLabel} accessibilityLiveRegion="polite">
        <VoiceEffect kind="wave" target="live" level={props.level} flat={!voice.capturing}
          style={{width: 66, height: 28, opacity: voice.capturing ? 1 : 0.45}}/>
      </View>
      {!!voice.input?.text && <Text numberOfLines={2} style={[chatType.bodyMd(zh), styles.center]}>{voice.input.text}</Text>}
      {!!voice.output?.text && <Text numberOfLines={3} style={[chatType.bodyMd(zh), styles.center, styles.muted]}>{voice.output.text}</Text>}
      {props.children}
    </View>
    <View accessibilityRole="radiogroup" accessibilityLabel={text.visionMode} style={styles.modes}>
      {VISION_OPTIONS.map(option => {
        const selected = vision.mode === option.mode;
        return <Pressable key={option.mode} testID={option.testID} accessibilityRole="radio" accessibilityLabel={text[option.label]}
          accessibilityState={{selected, disabled: disconnected || !vision.supported}} disabled={disconnected || !vision.supported}
          onPress={() => { if (!selected) props.onVisionMode(option.mode); }}
          style={[styles.mode, selected && styles.modeOn, (disconnected || !vision.supported) && styles.dim]}>
          <CallIcon name={option.icon} size={16} color={selected ? chatColors.pillText : chatColors.icon}/>
          <Text style={[chatType.bodySmMedium(zh), selected ? styles.chipTextOn : styles.badgeText]}>{text[option.label]}</Text>
        </Pressable>;
      })}
    </View>
    {notice && <Text testID="live-vision-notice" style={[chatType.bodySm(zh), styles.center, styles.muted, styles.notice]}>{text[notice]}</Text>}
    <View style={styles.controls}>
      <Pressable testID="live-talk-mic" accessibilityRole="button" accessibilityLabel={voice.muted ? text.unmute : text.mute}
        accessibilityState={{disabled: disconnected, selected: voice.muted}} disabled={disconnected}
        onPress={props.onToggleMic} style={[styles.control, voice.muted && styles.controlOn, disconnected && styles.dim]}>
        <CallIcon name={voice.muted ? 'micOff' : 'mic'} color={voice.muted ? chatColors.pillText : chatColors.icon}/>
      </Pressable>
      <Pressable testID="live-vision-flip" accessibilityRole="button" accessibilityLabel={text.flip}
        accessibilityHint={vision.facing === 'front' ? text.cameraBack : text.cameraFront}
        accessibilityState={{disabled: !cameraOn || disconnected}} disabled={!cameraOn || disconnected}
        onPress={props.onFlip} style={[styles.control, (!cameraOn || disconnected) && styles.dim]}>
        <CallIcon name="flip"/>
      </Pressable>
      <Pressable testID="live-talk-close" accessibilityRole="button" accessibilityLabel={text.hangUp}
        onPress={props.onHangUp} style={[styles.control, styles.hangUp]}>
        <CallIcon name="hangUp" color="#FFFFFF"/>
      </Pressable>
    </View>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  sheet: {position: 'absolute', left: 16, right: 16},
  topRow: {flexDirection: 'row', alignItems: 'flex-start', justifyContent: 'space-between', gap: 12, marginBottom: 16},
  badges: {flex: 1, flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  badge: {flexDirection: 'row', alignItems: 'center', gap: 6, height: 28, paddingHorizontal: 10, borderRadius: 14,
    backgroundColor: chatColors.fillControl},
  badgeText: {color: chatColors.textSecondary},
  dot: {width: 6, height: 6, borderRadius: 3},
  preview: {width: 96, height: 128, borderRadius: 16, overflow: 'hidden', backgroundColor: chatColors.fillControl,
    borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  engineRow: {flexDirection: 'row', alignItems: 'center', flexWrap: 'wrap', gap: 8, marginBottom: 16},
  chip: {height: 28, paddingHorizontal: 12, borderRadius: 14, justifyContent: 'center', backgroundColor: chatColors.fillControl},
  chipOn: {backgroundColor: chatColors.pill},
  chipTextOn: {color: chatColors.pillText},
  transcript: {alignItems: 'center', gap: 20, marginBottom: 20},
  center: {textAlign: 'center'},
  muted: {color: chatColors.textTertiary},
  modes: {flexDirection: 'row', alignSelf: 'center', gap: 4, padding: 4, borderRadius: 20, backgroundColor: chatColors.fillControl},
  mode: {flexDirection: 'row', alignItems: 'center', gap: 6, height: 32, paddingHorizontal: 12, borderRadius: 16},
  modeOn: {backgroundColor: chatColors.pill},
  notice: {marginTop: 8},
  controls: {flexDirection: 'row', justifyContent: 'center', gap: 28, marginTop: 20},
  control: {width: 56, height: 56, borderRadius: 28, alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.fillControl},
  controlOn: {backgroundColor: chatColors.pill},
  hangUp: {backgroundColor: chatColors.destructive},
  dim: {opacity: 0.4},
}));
