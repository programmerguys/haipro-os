// The conversation's bottom Back step (the system edge swipe, the Back key, predictive Back on
// Android 14/15 — MainActivity keeps enableOnBackInvokedCallback off, so all of them reach React
// Native's OnBackPressedDispatcher callback and arrive here as hardwareBackPress).
//
// React Native asks the most recently added listener first and stops at the first that returns
// true. Every overlay (sidebar search, attach menu, dictation, live talk, an expanded task, the
// reply menu) adds its listener when it opens, so it always closes before this one runs. This one
// is added once, when the conversation mounts, and reads the current state when Back arrives.
//
// The chat goes to the conversation list (the same sidebar the top-left menu opens); only the
// list itself leaves the app, which hands the running turn to the island like the close button.

export type ChatBackStep = 'openList' | 'leave';

export const chatBackStep = (listOpen: boolean): ChatBackStep => listOpen ? 'leave' : 'openList';

export type ChatBackControls = {listOpen: boolean; openList: () => void; leave: () => void};

type BackEvents = {addEventListener(event: 'hardwareBackPress', handler: () => boolean | null | undefined): {remove(): void}};

export function addChatBack(events: BackEvents, read: () => ChatBackControls): {remove(): void} {
  return events.addEventListener('hardwareBackPress', () => {
    const controls = read();
    if (chatBackStep(controls.listOpen) === 'openList') controls.openList();
    else controls.leave();
    // Always consumed: the default Activity Back would skip the draft save and the island handoff.
    return true;
  });
}
