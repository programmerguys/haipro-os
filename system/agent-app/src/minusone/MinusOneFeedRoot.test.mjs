import assert from 'node:assert/strict';
import {existsSync, readFileSync} from 'node:fs';
import {dirname, join, relative, resolve} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {BOTTOM_GAP, FALLBACK_STATUS_BAR, TOP_GAP, minusOneInsets} from './minusOneLayout.ts';

const here = dirname(fileURLToPath(import.meta.url));
const appDir = join(here, '..', '..');
const root = readFileSync(join(here, 'MinusOneFeedRoot.tsx'), 'utf8');

function resolveModule(from, specifier) {
  const base = resolve(dirname(from), specifier);
  for (const candidate of [base, `${base}.tsx`, `${base}.ts`, join(base, 'index.ts'), join(base, 'index.tsx')]) {
    // The Android build picks `.android.ts(x)` over the plain file, so that is what the page really runs.
    const android = candidate.replace(/\.(tsx?)$/, '.android.$1');
    if (/\.(tsx?)$/.test(candidate) && existsSync(android)) return android;
    if (/\.(tsx?)$/.test(candidate) && existsSync(candidate)) return candidate;
  }
  return null;
}

/** Every app module the -1 page loads statically (type-only imports and dynamic import() excluded). */
function staticGraph(entry) {
  const seen = new Map(), queue = [entry];
  while (queue.length) {
    const file = queue.pop();
    if (seen.has(file)) continue;
    const text = readFileSync(file, 'utf8');
    seen.set(file, text);
    for (const [, kind, specifier] of text.matchAll(/^(?:import|export)\s+(type\s+)?[^'";]*?from\s+'([^']+)'/gm).map(m => [m[0], m[1], m[2]])) {
      if (kind || !specifier.startsWith('.')) continue;
      const next = resolveModule(file, specifier);
      if (next) queue.push(next);
    }
  }
  return seen;
}

test('the -1 page mounts the real conversation: the chat screen, its controller and chat host', () => {
  assert.match(root, /import \{AgentChatScreen\} from '\.\.\/components\/AgentChatScreen';/);
  assert.match(root, /useAgentController\(\{surface: 'minusOne'\}\)/);
  assert.match(root, /<ChatHostProvider host=\{host\}>/);
  assert.match(root, /<AgentChatScreen key=\{appearance\} \{\.\.\.controller\} renderMarkdown=\{renderChatMarkdown\} renderCard=\{renderCard\}\/>/);
  assert.match(root, /<InlinePromptContext\.Provider value=\{controller\.onSendPrompt\}>/);
  // Safe-area values are given, not measured: the embedded window has no system insets.
  assert.match(root, /<SafeAreaInsetsContext\.Provider value=\{insets\}>/);
  assert.match(root, /<SafeAreaFrameContext\.Provider value=\{frame\}>/);
  assert.doesNotMatch(root, /onCollapse|initialSidebar|launchDraft|onDraft\b/, 'island collapse and Home drafts are the Activity\'s');
});

test('the -1 page keeps reporting its first frame to the hot-bundle watchdog', () => {
  assert.match(root, /import \{useHotBundleFirstFrame\} from '\.\.\/native\/hotBundle';/);
  const body = root.slice(root.indexOf('export default function MinusOneFeedRoot()'));
  assert.match(body, /^export default function MinusOneFeedRoot\(\) \{\n  useHotBundleFirstFrame\(\);/, 'reported first, before anything can wait or fail');
});

test('a render failure stays on the -1 page instead of taking down the shared runtime', () => {
  assert.match(root, /static getDerivedStateFromError\(\)/);
  const tree = root.slice(root.indexOf('return <View style={styles.root}>'), root.indexOf('function MinusOneChat'));
  assert.ok(tree.indexOf('<MinusOneBoundary') < tree.indexOf('<MinusOneChat/>'), 'the boundary wraps the whole chat');
});

test('nothing the -1 page loads needs a mounted Expo Router', () => {
  const graph = staticGraph(join(here, 'MinusOneFeedRoot.tsx'));
  assert.ok(graph.has(join(appDir, 'src/components/AgentChatScreen.tsx')), 'walks into the chat screen');
  assert.ok(graph.has(join(appDir, 'src/hooks/useAgentController.ts')), 'walks into the controller');
  assert.ok(graph.size > 50, `walked ${graph.size} modules`);
  const offenders = [...graph].filter(([, text]) => /from\s+'expo-router'/.test(text)).map(([file]) => relative(appDir, file));
  assert.deepEqual(offenders, [], 'router hooks throw without a navigator; route through src/chat/chatHost.ts instead');
});

test('the conversation Activity gives the chat its router host', () => {
  const screen = readFileSync(join(appDir, 'src/screens/AgentScreen.tsx'), 'utf8');
  assert.match(screen, /<RouterChatHost><InlinePromptContext\.Provider/);
  assert.match(screen, /useAgentController\(\)/, 'the Activity keeps the conversation surface');
});

test('the chat clears the status bar and leaves a small gap above Home\'s bottom glass', () => {
  assert.deepEqual(minusOneInsets(48), {top: 48 + TOP_GAP, right: 0, bottom: BOTTOM_GAP, left: 0});
  assert.deepEqual(minusOneInsets(24.4), {top: Math.round(24.4 + TOP_GAP), right: 0, bottom: BOTTOM_GAP, left: 0});
  for (const missing of [undefined, null, 0, Number.NaN, -3]) assert.equal(minusOneInsets(missing).top, FALLBACK_STATUS_BAR + TOP_GAP);
});

test('the chat screen leaves the Activity window, IME, voice focus and Activity-only tools to its host', () => {
  const screen = readFileSync(join(appDir, 'src/components/AgentChatScreen.tsx'), 'utf8');
  assert.match(screen, /const nativeIme = !hostIme && Platform\.OS === 'android'/, 'no Activity IME geometry on the -1 page');
  assert.match(screen, /if \(!hostIme\) void showKeyboard\(\)/, 'showKeyboard targets the Activity window; Home shows the IME for the -1 page');
  assert.match(screen, /useChatBackdrop\(ownsWindow\);/);
  assert.match(screen, /\{ownsWindow && <StatusBar /);
  assert.match(screen, /useVoiceChatFocus\(props\.draftSessionId, !layer && isFocused,/);
  assert.match(screen, /onPress=\{host\.activityFeatures \? dictation\.start : host\.openConversation\}/);
  assert.match(screen, /if \(!host\.activityFeatures\) \{ host\.openConversation\(\); return; \}\n\s*beginLiveCall\(\);/);
  assert.match(screen, /if \(choice !== 'plugins' && !host\.activityFeatures\) \{ host\.openConversation\(\); return; \}/);
  assert.match(screen, /const viewKey = `\$\{props\.conversationKey \?\? sessionId\}\/\$\{host\.viewScope\}`;/);
  assert.doesNotMatch(screen, /router\./, 'every route goes through host.navigate');
});
