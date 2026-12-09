/**
 * The window a conversation screen lives in. The same AgentChatScreen renders inside the conversation
 * Activity's Expo Router stack and inside Taku Home's embedded -1 page (src/minusone), which has no
 * router and shares the React host with the Activity. Everything the screen used to take from the
 * router or from "its" Activity window goes through this:
 *
 * - `focused`: owns hardware Back and the voice focus. Back on the -1 page belongs to Home, and the
 *   voice focus is one native owner per app, so the -1 page never takes either.
 * - `ownsWindow`: may set the Activity window's blur backdrop and status bar style. The -1 page draws
 *   in Home's window, where Home owns both; setting them would restyle the conversation Activity.
 * - `ime`: `activity` follows the conversation Activity's IME geometry (onImeInsets); `host` means the
 *   embedding window already pads the React root above the keyboard (ReactEmbeddedSurface.setImeInset).
 * - `activityFeatures`: attachment pickers, dictation and Live Talk need the conversation Activity
 *   (permissions, pickers, the voice focus); elsewhere their buttons hand off to it instead.
 * - `navigate`: a route push in the stack; on the -1 page it opens the app at that route.
 * - `viewScope`: keeps each window's remembered reading position apart.
 *
 * No React or router import here, so node tests drive the -1 policy directly.
 */
export type ChatRoute = string | {pathname: string; params?: Record<string, string>};

export interface ChatHost {
  kind: 'conversation' | 'minusOne';
  focused: boolean;
  ownsWindow: boolean;
  ime: 'activity' | 'host';
  activityFeatures: boolean;
  navigate(route: ChatRoute): void;
  /** Opens the conversation Activity on the main chat (the -1 page's way to a feature it cannot host). */
  openConversation(): void;
  viewScope: string;
}

/** The app's own deep-link scheme (app.json `scheme`), filtered by src/native/assistantRoute.ts. */
export const APP_SCHEME = 'taku-agent://';

/** A route as an app deep link: `/system-ai?section=audio` → `taku-agent:///system-ai?section=audio`. */
export function routeLink(route: ChatRoute): string {
  if (typeof route === 'string') return `${APP_SCHEME}${route.startsWith('/') ? route : `/${route}`}`;
  const path = route.pathname.startsWith('/') ? route.pathname : `/${route.pathname}`;
  const query = new URLSearchParams(Object.entries(route.params ?? {}).filter(([, value]) => typeof value === 'string' && value !== '')).toString();
  return `${APP_SCHEME}${path}${query ? `?${query}` : ''}`;
}

/** In the Expo Router stack: the router navigates; focus is the screen's navigation focus. */
export function conversationChatHost(push: (route: ChatRoute) => void, focused: boolean): ChatHost {
  return {kind: 'conversation', focused, ownsWindow: true, ime: 'activity', activityFeatures: true, navigate: push, openConversation() {}, viewScope: 'chat'};
}

/**
 * On the -1 page: no router, so every route opens the app through its deep link. Opening may fail
 * (no handler, the app being replaced); the page then stays as it is and says so through [onFailure].
 */
export function minusOneChatHost(openUrl: (url: string) => Promise<unknown>, onFailure: () => void = () => {}): ChatHost {
  const open = (url: string) => {
    try { void Promise.resolve(openUrl(url)).catch(onFailure); } catch { onFailure(); }
  };
  return {
    kind: 'minusOne', focused: false, ownsWindow: false, ime: 'host', activityFeatures: false,
    navigate: route => open(routeLink(route)),
    openConversation: () => open(APP_SCHEME),
    viewScope: 'minus-one',
  };
}
