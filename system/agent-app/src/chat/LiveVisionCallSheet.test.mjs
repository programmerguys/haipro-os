import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

// The call screen is JSX over native views, so these checks verify its full-screen Modal contract,
// three visual stages (voice orb, full-bleed camera, screen share), bottom 4-button thumb-zone bar,
// full zh/en i18n coverage, and how AgentChatScreen mounts it independently from the chat composer.
// Hook lifecycle, vision mode switching, and CE-09 generation/ghost-mic fixes are exercised in
// useLiveTalk.test.mjs.
const sheet = readFileSync(new URL('./LiveVisionCallSheet.tsx', import.meta.url), 'utf8');
const screen = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
const settings = readFileSync(new URL('../app/system-ai.tsx', import.meta.url), 'utf8');
const voiceModule = readFileSync(new URL('../../modules/taku-home/android/src/main/java/org/agentos/agent/home/TakuVoiceModule.kt', import.meta.url), 'utf8');

test('the chat call button shows a phone handset, not the dictation waveform', () => {
  const button = screen.slice(screen.indexOf('testID="live-talk-start"'));
  const end = button.indexOf('</Pressable>');
  const body = button.slice(0, end);
  assert.match(body, /<PhoneHandsetIcon size=\{18\}\/>/);
  assert.doesNotMatch(body, /ChromeIcon name="voice"/);
  // The dictation mic next to it keeps its own glyph, so the two never read alike.
  assert.match(screen, /testID="voice-input"[\s\S]*?<ChromeIcon name="mic"/);
  // The handset is a stroke path in the chat's outline style, drawn in the icon colour.
  assert.match(sheet, /phone: `<svg viewBox="0 0 24 24" \$\{STROKE\}><path d="\$\{HANDSET\}"\/><\/svg>`/);
});

test('the call button opens a camera call; reconnect does not', () => {
  assert.match(screen, /const beginLiveCall = \(\) => \{ void live\.start\(DEFAULT_CALL_VISION\)/);
  const button = screen.slice(screen.indexOf('testID="live-talk-start"'), screen.indexOf('testID="live-talk-start"') + 400);
  assert.match(button, /beginLiveCall\(\);/);
  assert.match(screen, /testID="live-talk-reconnect"[^\n]*onPress=\{beginLiveTalk\}/);
  assert.match(screen, /const beginLiveTalk = \(\) => \{ void live\.start\(\)\./);
  assert.match(screen, /useLiveTalk\(props\.draftSessionId, props\.loading, props\.onSelectThread, \{requestCamera: requestCameraPermission\}\)/);
});

test('LiveVisionCallSheet renders as an independent full-screen Modal covering the chat', () => {
  assert.match(sheet, /<Modal[\s\S]*?visible=\{open\}[\s\S]*?animationType="fade"[\s\S]*?presentationStyle="fullScreen"[\s\S]*?statusBarTranslucent[\s\S]*?onRequestClose=\{props\.onHangUp\}/);
  assert.match(sheet, /backgroundColor: '#090A0F'/);
  assert.match(sheet, /<StatusBar barStyle="light-content"\/>/);
  // Mounted independently in AgentChatScreen rather than replacing the bottom composer bar.
  assert.match(screen, /<LiveVisionCallSheet open=\{Boolean\(voice\)\} voice=\{voice\} vision=\{live\.vision\}/);
  assert.doesNotMatch(screen, /\{voice \? <LiveVisionCallSheet/);
  assert.doesNotMatch(screen, /styles\.livePanel/);
  for (const handler of [
    'onToggleMic',
    'onHangUp={live.stop}',
    'onVisionMode={mode => { void live.setVisionMode(mode)',
    'onFlip={() => { void live.flipCamera()',
    'onOpenAudioSettings={openAudioSettings}',
  ]) {
    assert.ok(screen.includes(handler), handler);
  }
  // Missing-key prompts (fal and Gemini Live) and reconnect stay with the chat, passed in as children.
  const mounted = screen.slice(screen.indexOf('<LiveVisionCallSheet'), screen.indexOf('</LiveVisionCallSheet>'));
  assert.match(mounted, /live-talk-add-fal-key/);
  assert.match(mounted, /live-talk-open-audio-settings/);
  assert.match(mounted, /live-talk-reconnect/);
  assert.match(screen, /const liveGeminiKeyMissing = voice\?\.setup === 'gemini';/);
  assert.match(screen, /openTakuAudioSettings/);
});

test('full-screen modal covers voice orb, full-bleed camera, and screen-sharing stages', () => {
  const ids = [...sheet.matchAll(/testID(?:=|: )["'`]([a-z0-9-]+)/g)].map(match => match[1]);
  for (const id of [
    'live-vision-call-sheet',
    'live-status-pill',
    'live-engine-badge',
    'live-captions-toggle',
    'live-settings-button',
    'live-engine-picker',
    'live-settings-audio-link',
    'live-task-pill',
    'live-camera-preview',
    'live-camera-watching-dot',
    'live-voice-orb',
    'live-screen-bar',
    'live-captions',
    'live-vision-notice',
    'live-bottom-controls',
    'live-vision-camera',
    'live-vision-screen',
    'live-talk-mic',
    'live-vision-flip',
    'live-talk-close',
  ]) {
    assert.ok(ids.includes(id), `missing testID: ${id}`);
  }
  // Voice mode renders pure SVG/Animated orb stage; screen share renders live-screen-stage + bar.
  assert.match(sheet, /testID=\{screenOn \? 'live-screen-stage' : 'live-voice-stage'\}/);
  assert.match(sheet, /<LiveVoiceOrb phase=\{phase\} level=\{props\.level\} compact=\{screenOn\}\/>/);
  // Camera preview fills the entire screen with top-right flip button and corner watching dot.
  assert.match(sheet, /testID="live-camera-preview"[\s\S]*?style=\{StyleSheet\.absoluteFill\}/);
  assert.match(sheet, /\{cameraOn && \([\s\S]*?testID="live-vision-flip"/);
  assert.match(sheet, /testID="live-camera-watching-dot"/);
});

test('bottom 4-button circular frosted-glass control bar follows OpenAI/Grok thumb-zone order', () => {
  const controlsSection = sheet.slice(sheet.indexOf('testID="live-bottom-controls"'));
  const order = [
    'testID="live-vision-camera"',
    'testID="live-vision-screen"',
    'testID="live-talk-mic"',
    'testID="live-talk-close"',
  ].map(id => controlsSection.indexOf(id));
  assert.ok(order.every(index => index >= 0), 'all 4 bottom controls must exist inside live-bottom-controls');
  assert.deepEqual([...order].sort((a, b) => a - b), order);
  // Camera & screen buttons toggle on/off and highlight active state; hang up uses crimson red.
  assert.match(controlsSection, /onPress=\{\(\) => props\.onVisionMode\(cameraOn \? 'off' : 'camera'\)\}/);
  assert.match(controlsSection, /onPress=\{\(\) => props\.onVisionMode\(screenOn \? 'off' : 'screen'\)\}/);
  assert.match(sheet, /hangUpBtn:\s*\{[\s\S]*?backgroundColor:\s*'#EF4444'/);
  assert.match(sheet, /controlBtnActive:\s*\{[\s\S]*?backgroundColor:\s*'#FFFFFF'/);
});

test('top bar exposes status timer, engine switcher, captions toggle, and in-app audio settings link', () => {
  assert.match(sheet, /export function formatCallDuration\(totalSeconds: number\): string/);
  assert.match(sheet, /const engine = engineLabel\(voice\?\.provider\) \?\? engineLabel\(next\.provider\)/);
  assert.match(sheet, /testID=\{`live-engine-\$\{option\}`\}/);
  assert.match(sheet, /void next\.choose\(option\)/);
  assert.match(sheet, /testID="live-settings-audio-link"[\s\S]*?onPress=\{handleOpenAudioSettings\}/);
  assert.match(sheet, /openVoiceSettings/);
});

test('all call sheet copy is fully localized in both zh and en without hardcoded leaks', () => {
  const enBlock = sheet.slice(sheet.indexOf('const EN = {'), sheet.indexOf('export type CallSheetText'));
  const zhStart = sheet.indexOf('  zh: {') + '  zh: {'.length;
  const zhBlock = sheet.slice(zhStart, sheet.indexOf('export const callSheetText'));
  const enKeys = [...enBlock.matchAll(/^\s+([a-zA-Z0-9_]+):/gm)].map(m => m[1]);
  const zhKeys = [...zhBlock.matchAll(/^\s+([a-zA-Z0-9_]+):/gm)].map(m => m[1]);
  assert.ok(enKeys.length >= 25, `expected rich i18n dictionary, got ${enKeys.length} keys`);
  assert.deepEqual(zhKeys, enKeys, 'zh and en text maps must have identical keys');
  for (const key of ['statusConnecting', 'statusListening', 'statusSpeaking', 'statusInCall', 'watchingAndListening', 'audioSettings', 'nextCall']) {
    assert.ok(enKeys.includes(key), `missing i18n key: ${key}`);
  }
  assert.match(zhBlock, /statusConnecting: '正在连接…'/);
  assert.match(zhBlock, /statusListening: '正在聆听…'/);
  assert.match(zhBlock, /statusSpeaking: '正在说话…'/);
  assert.match(zhBlock, /statusInCall: '通话中'/);
  assert.match(zhBlock, /nextCall: '下次通话生效'/);
});

test('the camera preview is the native frame view, never an image passed through JS', () => {
  assert.match(sheet, /requireNativeView<PreviewProps>\('TakuVoice', 'LiveVisionPreviewView'\)/);
  assert.doesNotMatch(sheet, /data:image|base64/);
  assert.match(voiceModule, /View\(LiveVisionPreviewView::class\)/);
});

test('settings offers Gemini Live 4 (default) and FAL AI (fallback)', () => {
  assert.match(settings, /testID="live-provider-settings"/);
  assert.match(settings, /LIVE_PROVIDERS\.map\(\(option\) => <Row/);
  assert.match(settings, /option === "gemini-live" \? t\("liveEngineDefault"\) : t\("liveEngineFallback"\)/);
  assert.match(settings, /void liveEngine\.choose\(option\)/);
});

test('native accepts only the two new Live Talk methods and both engines', () => {
  assert.match(voiceModule, /"assistant\/live-set-vision", "assistant\/live-provider"/);
  assert.match(voiceModule, /internal val LIVE_PROVIDERS = setOf\("gemini-live", "fal-grok"\)/);
  assert.match(voiceModule, /envelope\.optString\("code"\) == "UNKNOWN_METHOD" -> null/);
});
