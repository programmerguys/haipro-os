/**
 * The window a conversation screen lives in. AgentChatScreen renders inside the conversation Activity's Expo Router
 * stack (Taku, the standalone Agent). The `minusOne` host is a chat outside that Activity, with no router, sharing
 * the React host: Taku Home's embedded -1 page was the one such window and is removed (Home has no -1 page), so today
 * it is only the detached default (ChatHostContext) for a screen rendered without a host. The rules below keep their
 * -1 page wording because that is what they were written for. Everything the screen used to take from the
 * router or from "its" Activity window goes through this:
 *
 * - `focused`: owns hardware Back and the voice focus. Back on the -1 page belongs to Home, and the
 *   voice focus is one native owner per app, so the -1 page never takes either.
 * - `ownsWindow`: may set the Activity window's blur backdrop and status bar style. The -1 page draws
 *   in Home's window, where Home owns both; setting them would restyle the conversation Activity.
 * - `ime`: `activity` follows the conversation Activity's IME geometry (onImeInsets); `host` means the
 *   embedding window already pads the React root above the keyboard (ReactEmbeddedSurface.setImeInset).
 * - `activityFeatures`: dictation and Live Talk need the conversation Activity (its voice focus);
 *   elsewhere their buttons hand off to it instead.
 * - `attachmentPicker`: the image, camera and file pickers open in place. Both hosts can: with the
 *   conversation Activity in front they open over it, otherwise (the -1 page) over Home through a
 *   transparent picker host of their own (TakuAgentModule.pickComposerAttachment). Handing a pick off
 *   to the app would put the conversation Activity over Home, which is never what a pick means.
 * - `navigate`: a route push in the stack; on the -1 page it opens the app at that route.
 * - `viewScope`: keeps each window's remembered reading position apart.
 * - `chrome`: `full` draws the chat's own title row and Task strip; `bare` leaves both to the page around the chat
 *   (the Fusion -1 page, FM-5, draws its tabs and run strip there) and starts the list `topInset` dp from the top.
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
  attachmentPicker: boolean;
  navigate(route: ChatRoute): void;
  /** Opens the conversation Activity on the main chat (the -1 page's way to a feature it cannot host). */
  openConversation(): void;
  viewScope: string;
  chrome: 'full' | 'bare';
  /** With `chrome: 'bare'`: the space the surrounding page keeps above the chat, in dp. */
  topInset?: number;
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
  return {kind: 'conversation', focused, ownsWindow: true, ime: 'activity', activityFeatures: true, attachmentPicker: true, navigate: push, openConversation() {}, viewScope: 'chat', chrome: 'full'};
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
    kind: 'minusOne', focused: false, ownsWindow: false, ime: 'host', activityFeatures: false, attachmentPicker: true,
    navigate: route => open(routeLink(route)),
    openConversation: () => open(APP_SCHEME),
    viewScope: 'minus-one',
    chrome: 'full',
  };
}

/** What the composer's attach menu does with a choice in [host]. */
export type AttachmentAction = 'pick' | 'mention' | 'openConversation';

export function attachmentAction(host: Pick<ChatHost, 'attachmentPicker'>, choice: string): AttachmentAction {
  if (choice === 'plugins') return 'mention';
  return host.attachmentPicker ? 'pick' : 'openConversation';
}
