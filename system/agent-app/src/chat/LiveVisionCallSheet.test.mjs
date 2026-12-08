import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

// The sheet is JSX over native views, so these checks read its source: what it offers, in what
// order, and how the chat mounts it. Behaviour (default camera, flip, modes, engine switch) is
// exercised against the hook in useLiveTalk.test.mjs.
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

test('the chat mounts the sheet in place of the old live panel, nowhere near the header or sidebar', () => {
  assert.match(screen, /\{voice \? <LiveVisionCallSheet voice=\{voice\} vision=\{live\.vision\}/);
  assert.doesNotMatch(screen, /accessibilityLabel="Video input unavailable"/);
  assert.doesNotMatch(screen, /styles\.livePanel/);
  for (const handler of ['onToggleMic', 'onHangUp={live.stop}', 'onVisionMode={mode => { void live.setVisionMode(mode)', 'onFlip={() => { void live.flipCamera()'])
    assert.ok(screen.includes(handler), handler);
  // Missing-key prompts (fal and Gemini Live) and reconnect stay with the chat, passed in as children.
  const mounted = screen.slice(screen.indexOf('<LiveVisionCallSheet'), screen.indexOf('</LiveVisionCallSheet>'));
  assert.match(mounted, /live-talk-add-fal-key/);
  assert.match(mounted, /live-talk-open-audio-settings/);
  assert.match(mounted, /live-talk-reconnect/);
  assert.match(screen, /const liveGeminiKeyMissing = voice\?\.setup === 'gemini';/);
  assert.match(screen, /openTakuAudioSettings/);
});

test('the sheet offers mute, flip and hang up, and a camera / screen / voice-only switch', () => {
  const ids = [...sheet.matchAll(/testID(?:=|: )["'`]([a-z0-9-]+)/g)].map(match => match[1]);
  for (const id of ['live-vision-call-sheet', 'live-engine-badge', 'live-task-pill', 'live-screen-bar', 'live-camera-preview',
    'live-engine-picker', 'live-vision-camera', 'live-vision-screen', 'live-vision-off', 'live-vision-notice',
    'live-talk-mic', 'live-vision-flip', 'live-talk-close'])
    assert.ok(ids.includes(id), id);
  // Controls in reading order: mute, flip, hang up (hang up last, in the destructive colour).
  const order = ['testID="live-talk-mic"', 'testID="live-vision-flip"', 'testID="live-talk-close"'].map(id => sheet.indexOf(id));
  assert.deepEqual([...order].sort((a, b) => a - b), order);
  assert.match(sheet, /hangUp: \{backgroundColor: chatColors\.destructive\}/);
  // Flip only works while the camera is on.
  assert.match(sheet, /testID="live-vision-flip"[\s\S]*?disabled=\{!cameraOn \|\| disconnected\}/);
  // The mode switch lists camera first, then screen, then voice only.
  assert.match(sheet, /mode: 'camera'[\s\S]*mode: 'screen'[\s\S]*mode: 'off'/);
});

test('the engine badge names Gemini Live 4 or FAL AI and switches the next call', () => {
  assert.match(sheet, /const engine = engineLabel\(voice\.provider\) \?\? engineLabel\(next\.provider\)/);
  assert.match(sheet, /testID=\{`live-engine-\$\{option\}`\}/);
  assert.match(sheet, /void next\.choose\(option\)/);
  assert.match(sheet, /nextCall: '下次通话生效'/);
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
