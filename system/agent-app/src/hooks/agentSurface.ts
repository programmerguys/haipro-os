/**
 * Where a conversation controller runs. The conversation Activity (`conversation`) and Taku Home's
 * embedded -1 page (`minusOne`) share one React host and one JS runtime, so they also share every
 * native singleton the controller touches. Only the conversation Activity may own them:
 *
 * - the native selection / launch route (selectConversation, launchThreadId, launchPanelTarget,
 *   onOpenThread): opening a thread from the -1 page must not move the Activity's route;
 * - the island hand-off (setHandoffCandidate): one global slot, written by the Activity on leave;
 * - closing the Activity (closeAgent);
 * - the legacy selected-thread preference.
 *
 * The -1 page reads and writes conversations through the same gateway (drafts, sends, reads), and is
 * on screen while the conversation Activity is not: Taku Home is then the window in front. The host
 * reports no finer -1 visibility to JS yet (SET_VISIBILITY only marks the surface dormant natively).
 *
 * Pure: the native calls are passed in, so node tests drive it.
 */
import type {HandoffReport, PanelTarget} from '../native/agent';

export type AgentSurface = 'conversation' | 'minusOne';

type Subscription = {remove(): void};

export interface AgentSurfaceNative {
  selectConversation(threadId: string | null): unknown;
  closeAgent(): Promise<unknown>;
  setHandoffCandidate(report: HandoffReport): unknown;
  launchThreadId(): string;
  launchPanelTarget(refresh?: boolean): Promise<PanelTarget | null>;
  onOpenThread(listener: (threadId: string, target: PanelTarget | null, problem?: Error) => void): Subscription;
  watchConversationVisible(listener: (visible: boolean) => void): Subscription;
  appState: {
    currentState: string | null | undefined;
    addEventListener(type: 'change', listener: (state: string) => void): Subscription;
  };
}

export interface AgentSurfaceBindings {
  surface: AgentSurface;
  selectConversation(threadId: string | null): void;
  closeAgent(): Promise<void>;
  setHandoffCandidate(report: HandoffReport): void;
  launchThreadId(): string;
  launchPanelTarget(refresh?: boolean): Promise<PanelTarget | null>;
  onOpenThread: AgentSurfaceNative['onOpenThread'];
  /** Whether the user can see this surface's conversation now; reported at once, then on every change. */
  watchVisible(listener: (visible: boolean) => void): Subscription;
  /** Whether the selected thread is also written to the legacy selected-thread preference. */
  remembersSelection: boolean;
}

const none: Subscription = {remove() {}};

export function bindAgentSurface(surface: AgentSurface, native: AgentSurfaceNative): AgentSurfaceBindings {
  if (surface === 'minusOne') {
    return {
      surface,
      selectConversation() {},
      closeAgent: async () => {},
      setHandoffCandidate() {},
      launchThreadId: () => '',
      launchPanelTarget: async () => null,
      onOpenThread: () => none,
      // AppState follows the React Activity, not Taku Home, so it says nothing about the -1 page.
      // The conversation Activity in front covers Home: the page is out of sight until it stops.
      watchVisible: listener => native.watchConversationVisible(started => listener(!started)),
      remembersSelection: false,
    };
  }
  return {
    surface,
    selectConversation: threadId => { native.selectConversation(threadId); },
    closeAgent: async () => { await native.closeAgent(); },
    setHandoffCandidate: report => { native.setHandoffCandidate(report); },
    launchThreadId: () => native.launchThreadId(),
    launchPanelTarget: refresh => native.launchPanelTarget(refresh),
    onOpenThread: listener => native.onOpenThread(listener),
    watchVisible: listener => {
      let appActive = native.appState.currentState === 'active', started = false, last: boolean | undefined;
      const update = () => {
        const next = appActive && started;
        if (next === last) return;
        last = next;
        listener(next);
      };
      const lifecycle = native.appState.addEventListener('change', state => { appActive = state === 'active'; update(); });
      const visibility = native.watchConversationVisible(value => { started = value; update(); });
      update();
      return {remove() { lifecycle.remove(); visibility.remove(); }};
    },
    remembersSelection: true,
  };
}
