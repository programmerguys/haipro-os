import test from 'node:test';
import assert from 'node:assert/strict';
import {addChatBack, chatBackStep} from './chatBack.ts';

// React Native's BackHandler: the newest listener is asked first, the first true wins, and when
// none consumes Back the Activity's default runs (the app leaves without saving the draft).
function backEvents() {
  const listeners = [];
  let defaultBacks = 0;
  return {
    addEventListener(event, handler) {
      assert.equal(event, 'hardwareBackPress');
      const entry = {handler};
      listeners.push(entry);
      return {remove() { listeners.splice(listeners.indexOf(entry), 1); }};
    },
    press() {
      for (const {handler} of [...listeners].reverse()) if (handler()) return;
      defaultBacks += 1;
    },
    get defaultBacks() { return defaultBacks; },
    get size() { return listeners.length; },
  };
}

// The conversation as AgentChatScreen drives it: the list is the sidebar the menu button opens.
function conversation(events) {
  const state = {listOpen: false, left: 0, opened: 0};
  const back = addChatBack(events, () => ({
    listOpen: state.listOpen,
    openList: () => { state.opened += 1; state.listOpen = true; },
    leave: () => { state.left += 1; },
  }));
  return {state, back};
}

test('the step goes from the chat to the list, and from the list out of the app', () => {
  assert.equal(chatBackStep(false), 'openList');
  assert.equal(chatBackStep(true), 'leave');
});

test('Back in the chat opens the conversation list instead of leaving the app', () => {
  const events = backEvents();
  const {state} = conversation(events);
  events.press();
  assert.deepEqual(state, {listOpen: true, left: 0, opened: 1});
  assert.equal(events.defaultBacks, 0);
});

test('Back on the conversation list leaves the app; Back again after returning opens the list', () => {
  const events = backEvents();
  const {state} = conversation(events);
  events.press();
  events.press();
  assert.equal(state.left, 1);
  assert.equal(state.opened, 1);
  // Picking a conversation closes the list; the next Back is the chat's again.
  state.listOpen = false;
  events.press();
  assert.equal(state.opened, 2);
  assert.equal(state.left, 1);
  assert.equal(events.defaultBacks, 0, 'Back is always consumed, so the draft is saved before leaving');
});

test('an open overlay closes first, and the chat then goes to the list', () => {
  const events = backEvents();
  const {state} = conversation(events);
  // An overlay that opens later (attach menu, dictation, live talk, an expanded task, the reply menu).
  let overlay = true;
  const sub = events.addEventListener('hardwareBackPress', () => { if (!overlay) return false; overlay = false; sub.remove(); return true; });
  events.press();
  assert.equal(overlay, false);
  assert.deepEqual(state, {listOpen: false, left: 0, opened: 0});
  events.press();
  assert.deepEqual(state, {listOpen: true, left: 0, opened: 1});
});

test('the list\'s own search closes before Back leaves from the list', () => {
  const events = backEvents();
  const {state} = conversation(events);
  events.press();
  // ChatSidebar adds its listener while searching and removes it when the search ends.
  let searching = true;
  const search = events.addEventListener('hardwareBackPress', () => { searching = false; search.remove(); return true; });
  events.press();
  assert.equal(searching, false);
  assert.equal(state.left, 0);
  assert.equal(state.listOpen, true);
  events.press();
  assert.equal(state.left, 1);
});

test('the listener reads the state when Back arrives and is removed with the conversation', () => {
  const events = backEvents();
  const {state, back} = conversation(events);
  state.listOpen = true; // opened by the menu button, or arriving with ?sidebar=1 from Panels
  events.press();
  assert.equal(state.left, 1);
  back.remove();
  assert.equal(events.size, 0);
});

test('only the conversation screen handles its bottom Back step', async () => {
  const {readFile} = await import('node:fs/promises');
  // A root listener added by the controller (a parent, so its effect runs after the screen's)
  // would sit above this one and leave the app straight from the chat again.
  const controller = await readFile(new URL('../hooks/useAgentController.ts', import.meta.url), 'utf8');
  assert.doesNotMatch(controller, /hardwareBackPress/);
  const screen = await readFile(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  assert.match(screen, /addChatBack\(BackHandler, \(\) => chatBack\.current\)/);
});

test('AgentLayout keeps the chat alive in a Stack with a transparent backdrop and prefers dismissAll/back over replace', async () => {
  const {readFile} = await import('node:fs/promises');
  const layout = await readFile(new URL('../app/_layout.tsx', import.meta.url), 'utf8');
  assert.match(layout, /<Stack\s+screenOptions=\{\{[\s\S]*?headerShown:\s*false[\s\S]*?\}\}\s*\/>/);
  assert.match(layout, /contentStyle:\s*\{\s*backgroundColor:\s*['"]transparent['"]\s*\}/);
  assert.match(layout, /animation:\s*['"]none['"]/);
  assert.doesNotMatch(layout, /<Slot\b/);
  assert.match(layout, /router\.canDismiss\(\)/);
  assert.match(layout, /router\.dismissAll\(\)/);
  assert.match(layout, /router\.canGoBack\(\)/);
  assert.match(layout, /router\.back\(\)/);
});

test('AgentChatScreen guards hardware Back listeners with the chat host focus and registers chatBack first', async () => {
  const {readFile} = await import('node:fs/promises');
  const screen = await readFile(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  // Focus is the host's: the router's useIsFocused in the conversation Activity, never on Home's -1 page.
  assert.match(screen, /const \{focused: isFocused, ownsWindow\} = host;/);
  const routerHost = await readFile(new URL('./RouterChatHost.tsx', import.meta.url), 'utf8');
  assert.match(routerHost, /const focused = useIsFocused\(\);/);
  // Every BackHandler effect in AgentChatScreen must be gated on isFocused so pushed sub-pages keep Back.
  const backEffects = [...screen.matchAll(/useEffect\(\(\) => \{\s*([^\n]+)\n(?:(?!useEffect\()[\s\S])*?(?:addChatBack|BackHandler\.addEventListener)\(/g)];
  assert.equal(backEffects.length, 8, `expected all 8 BackHandler effects, found ${backEffects.length}`);
  for (const [, guard] of backEffects) {
    assert.match(guard, /!isFocused/, `BackHandler effect missing isFocused guard: ${guard}`);
  }
  const chatBackAt = screen.indexOf('addChatBack(BackHandler, () => chatBack.current)');
  const firstOverlayBackAt = screen.indexOf("BackHandler.addEventListener('hardwareBackPress'");
  assert.ok(chatBackAt > 0 && firstOverlayBackAt > chatBackAt, 'addChatBack must register before overlay listeners');
});
