import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {
  ANDROID_KEYCODE_BACK,
  classifyMirrorGesture,
  isMirrorInteractive,
  mapMirrorTouchToFrame,
  mergeMirrorScreen,
  mirrorControlState,
  mirrorNeedsReturn,
  mirrorSubtitle,
  mirrorTitle,
  parseMirrorInputEvent,
} from './workspaceMirror.ts';
import {workspaceText} from '../i18n/workspaces.ts';

test('mapMirrorTouchToFrame maps fitCenter coordinates accurately in pillarboxed and letterboxed views', () => {
  // Portrait frame 720x1280 inside 1080x1280 view -> scale=1, left=180, top=0.
  const center = mapMirrorTouchToFrame(
    {width: 1080, height: 1280},
    {width: 720, height: 1280},
    {x: 540, y: 640},
  );
  assert.deepEqual(center, {x: 360, y: 640});

  // Left pillarbox margin (x < 180) returns null.
  assert.equal(
    mapMirrorTouchToFrame({width: 1080, height: 1280}, {width: 720, height: 1280}, {x: 179.5, y: 640}),
    null,
  );
  // Right pillarbox margin (x >= 900) returns null.
  assert.equal(
    mapMirrorTouchToFrame({width: 1080, height: 1280}, {width: 720, height: 1280}, {x: 900, y: 640}),
    null,
  );

  // Landscape frame 1280x720 inside 640x800 view -> scale=0.5, width=640, height=360, top=220.
  const mapped = mapMirrorTouchToFrame(
    {width: 640, height: 800},
    {width: 1280, height: 720},
    {x: 320, y: 400},
  );
  assert.deepEqual(mapped, {x: 640, y: 360});
  assert.equal(
    mapMirrorTouchToFrame({width: 640, height: 800}, {width: 1280, height: 720}, {x: 320, y: 219}),
    null,
  );

  // Invalid dimensions return null.
  assert.equal(mapMirrorTouchToFrame({width: 0, height: 800}, {width: 720, height: 1280}, {x: 10, y: 10}), null);
  assert.equal(mapMirrorTouchToFrame({width: 640, height: 800}, {width: 0, height: 1280}, {x: 10, y: 10}), null);
  assert.equal(mapMirrorTouchToFrame({width: 640, height: 800}, {width: 720, height: 1280}, {x: Number.NaN, y: 10}), null);
});

test('classifyMirrorGesture distinguishes tap vs swipe and clamps swipe duration', () => {
  assert.deepEqual(
    classifyMirrorGesture({x: 100.2, y: 200.4}, {x: 105.6, y: 204.2}, 80),
    {type: 'tap', x: 106, y: 204},
  );

  // Drag >= 18px is a swipe; short duration clamped to 150ms.
  assert.deepEqual(
    classifyMirrorGesture({x: 100, y: 500}, {x: 100, y: 200}, 40),
    {type: 'swipe', fromX: 100, fromY: 500, toX: 100, toY: 200, durationMs: 150},
  );

  // Long press >= 500ms is treated as swipe; very long duration clamped to 1200ms.
  assert.deepEqual(
    classifyMirrorGesture({x: 50, y: 60}, {x: 52, y: 61}, 2500),
    {type: 'swipe', fromX: 50, fromY: 60, toX: 52, toY: 61, durationMs: 1200},
  );
});

test('parseMirrorInputEvent validates native payloads and rejects malformed events', () => {
  assert.deepEqual(parseMirrorInputEvent({type: 'tap', x: 120.4, y: 340.6}), {type: 'tap', x: 120, y: 341});
  assert.deepEqual(
    parseMirrorInputEvent({type: 'swipe', fromX: 10, fromY: 20, toX: 30, toY: 40, durationMs: 50}),
    {type: 'swipe', fromX: 10, fromY: 20, toX: 30, toY: 40, durationMs: 150},
  );
  assert.equal(parseMirrorInputEvent({type: 'tap', x: 'bad', y: 10}), null);
  assert.equal(parseMirrorInputEvent({type: 'unknown'}), null);
  assert.equal(parseMirrorInputEvent(null), null);
  assert.equal(ANDROID_KEYCODE_BACK, 4);
});

test('WorkspaceMirrorModal state helpers cover running, takeover, paused, and interactive transitions', () => {
  const base = {
    threadId: '11111111-1111-1111-1111-111111111111',
    screenKey: 'task-0123456789abcdef0123',
    generation: '22222222-2222-2222-2222-222222222222',
    packageName: 'com.example.shop',
    appLabel: 'Shop',
    taskTitle: 'Checkout order',
    status: 'running',
    controlOwner: 'agent',
    controlRevision: 2,
    admitted: true,
  };

  assert.equal(mirrorControlState(base), 'running');
  assert.equal(isMirrorInteractive(base, false), false);
  assert.equal(mirrorNeedsReturn(base), false);
  assert.equal(mirrorTitle(base, 'App task'), 'Shop');
  assert.equal(mirrorSubtitle(base), 'Checkout order');

  // Takeover transitions to interactive = true when not busy and controlRevision >= 0.
  const takeover = mergeMirrorScreen(base, {...base, controlOwner: 'user', controlRevision: 3});
  assert.equal(mirrorControlState(takeover), 'takeover');
  assert.equal(isMirrorInteractive(takeover, false), true);
  assert.equal(isMirrorInteractive(takeover, true), false);
  assert.equal(isMirrorInteractive({...takeover, stopping: true}, false), false);
  assert.equal(isMirrorInteractive({...takeover, controlRevision: undefined}, false), false);
  assert.equal(mirrorNeedsReturn(takeover), true);

  // Paused / awaiting_resume transitions to paused and needs return.
  const paused = {...base, controlOwner: 'paused', status: 'awaiting_resume', resumeRequired: true};
  assert.equal(mirrorControlState(paused), 'paused');
  assert.equal(isMirrorInteractive(paused, false), false);
  assert.equal(mirrorNeedsReturn(paused), true);
});

test('bilingual mirror copy is complete in both English and Chinese', () => {
  const en = workspaceText('en');
  const zh = workspaceText('zh');
  const keys = [
    'mirrorRunning',
    'mirrorTakeover',
    'mirrorPaused',
    'mirrorTakeControl',
    'mirrorReturnResume',
    'mirrorBackKey',
    'mirrorPause',
    'mirrorRelease',
    'mirrorClose',
    'mirrorConnecting',
    'mirrorInterrupted',
    'mirrorTouchHint',
    'mirrorViewOnlyHint',
    'mirrorInputFailed',
    'mirrorReleased',
  ];
  for (const key of keys) {
    assert.ok(en(key).trim().length > 0, `en.${key} must be non-empty`);
    assert.ok(zh(key).trim().length > 0, `zh.${key} must be non-empty`);
    assert.notEqual(en(key), zh(key), `${key} should be translated`);
  }
});

test('WorkspaceMirrorModal, native view, and entry points avoid external MirrorActivity', () => {
  const modal = readFileSync(new URL('../components/WorkspaceMirrorModal.tsx', import.meta.url), 'utf8');
  const wrapper = readFileSync(new URL('../native/WorkspaceMirror.tsx', import.meta.url), 'utf8');
  const workspacesScreen = readFileSync(new URL('../components/WorkspaceManagementScreen.tsx', import.meta.url), 'utf8');
  const chatScreen = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  const agentModule = readFileSync(new URL('../../modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/TakuAgentModule.kt', import.meta.url), 'utf8');
  const mirrorView = readFileSync(new URL('../../modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/WorkspaceMirrorView.kt', import.meta.url), 'utf8');

  // Native wrapper + module registration.
  assert.match(wrapper, /requireNativeView<WorkspaceMirrorProps>\('TakuAgent', 'WorkspaceMirrorView'\)/);
  assert.match(agentModule, /View\(WorkspaceMirrorView::class\)/);
  for (const prop of ['threadId', 'screenKey', 'generation', 'interactive', 'active']) {
    assert.match(agentModule, new RegExp(`Prop\\("${prop}"\\)`));
  }
  assert.match(agentModule, /Events\("onMirrorInput", "onFrameState"\)/);
  assert.match(mirrorView, /ScaleType\.FIT_CENTER/);
  assert.match(mirrorView, /previous\.recycle\(\)/);
  assert.match(mirrorView, /appendPath\("preview"\)/);

  // Modal controls and gateway actions.
  for (const action of ['workspaces/takeControl', 'workspaces/returnAndResume', 'workspaces/input', 'workspaces/pause', 'workspaces/release']) {
    assert.ok(modal.includes(`'${action}'`), `modal should call ${action}`);
  }
  assert.match(modal, /ANDROID_KEYCODE_BACK/);

  // /workspaces and chat open WorkspaceMirrorModal in-app without calling workspaces/preview or onOpenWorkspace.
  assert.match(workspacesScreen, /<WorkspaceMirrorModal/);
  assert.doesNotMatch(workspacesScreen, /workspaces\/preview/);
  assert.match(chatScreen, /<WorkspaceMirrorModal/);
  assert.doesNotMatch(chatScreen, /props\.onOpenWorkspace\(workspace\)/);
});
