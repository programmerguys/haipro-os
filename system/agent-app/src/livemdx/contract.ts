// Each signed module is its own entry. Import types only: a lock or -1 root
// must not initialize Chat, a router, or a different surface's native bridge.
import type {ComponentRef, ComponentType, ReactNode, RefObject} from 'react';
import type {ScrollView, ScrollViewProps} from 'react-native';
import type {AgentChatScreenProps} from '../components/AgentChatScreen';
import type {Language} from '../i18n';
import type {LockCanvasBridge, LockStatus, LockTheme} from '../liveapps/LockCanvasBridge';
import type {SysAppsBridge} from '../liveapps/SysAppsBridge';
import type {LiveCopy} from '../liveapps/liveCopy';
import type {LiveTokens} from '../liveapps/liveTokens';
import type {SysApp} from '../liveapps/sysAppsRoute';
import type {LiveNotification, NotifAnswer} from '../liveshell/NotificationBridge';
import type {QuickKey, QuickState, ToggleResult, VolumeStream} from '../liveshell/SystemControlBridge';
import type {ControlCopy, QuickTile} from '../liveshell/controlCenterModel';
import type {Feed, FeedAction} from '../minusone/feedModel';

export type Program<Props> = ComponentType<Props> | null;

type LevelId = 'brightness' | VolumeStream;

export interface ControlsProps {
  topInset: number;
  width: number;
  height: number;
  state: QuickState;
  tiles: readonly QuickTile[];
  levels: readonly {id: LevelId; label: string; value: number | null}[];
  copy: ControlCopy;
  toggle(key: QuickKey): ToggleResult;
  setLevel(id: LevelId, value: number | null): ToggleResult | undefined;
  /** Availability and permission refer to the notification listener. */
  available: boolean;
  permissionGranted: boolean;
  rows: readonly LiveNotification[];
  requestAccess(): boolean;
  openNotification(key: string): NotifAnswer;
  dismissNotification(key: string): NotifAnswer;
  replyNotification(key: string, text: string): NotifAnswer;
  close(): void;
}

/** Read-only lock information. Android retains the entire authentication path. */
export interface LockProps {
  time: string;
  date: string;
  agentLabel: string;
  status: LockStatus;
  theme: LockTheme;
  tokens: LiveTokens;
  language: Language;
}

export interface SysAppsProps {
  app: SysApp;
  apps: readonly SysApp[];
  go(app: SysApp): void;
  onBack(): boolean;
  bridge: SysAppsBridge;
  lock: LockCanvasBridge;
  theme: LockTheme;
  language: Language;
  tokens: LiveTokens;
  text: LiveCopy;
  /** A real tool, optionally embedded without the stock title or tab bar. */
  activeTool: ReactNode;
}

export interface ChatProps extends AgentChatScreenProps {
  onCollapse(): void;
  onSendPrompt(prompt: string): Promise<boolean>;
  /** Reuse the original conversation view only when the design calls for it. */
  stockChat: ReactNode;
}

export interface MinusOneProps extends Feed {
  lang: Language;
  labels: Readonly<Record<FeedAction | 'empty' | 'loading' | 'unavailable' | 'removed' | 'failed' | 'pinned' | 'close', string>>;
  topInset: number;
  canChange: boolean;
  change(op: FeedAction, id: string): Promise<void>;
  failed: boolean;
  removed: string | null;
  clearFailure(): void;
  clearUndo(): void;
  motion: boolean;
  scrollProps: ScrollViewProps;
  listRef: RefObject<ComponentRef<typeof ScrollView> | null>;
  today: ReactNode;
  before: ReactNode;
  after: ReactNode;
}
