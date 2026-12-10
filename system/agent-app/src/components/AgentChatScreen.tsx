import React, {createContext, useCallback, useContext, useEffect, useLayoutEffect, useMemo, useReducer, useRef, useState, type ReactNode} from 'react';
import {ActivityIndicator, Alert, Animated, AppState, BackHandler, Easing, FlatList, Image, Keyboard, KeyboardAvoidingView, Platform, Pressable, ScrollView, StyleSheet, Text, TextInput, ToastAndroid, useWindowDimensions, View} from 'react-native';
import type {NativeScrollEvent, NativeSyntheticEvent, StyleProp, TextProps, ViewProps, ViewStyle} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {useLocales} from 'expo-localization';
import {StatusBar} from 'expo-status-bar';
import Svg, {Defs, LinearGradient, Rect, Stop} from 'react-native-svg';
import {VoiceEffect} from '../native/VoiceEffect';
import {AssistantBubble, ComposerGlassRim, GlassRim, QuickStarts} from '../chat/ChatSurfaces';
import {DEFAULT_CALL_VISION, useLiveTalk} from '../chat/useLiveTalk';
import {LiveVisionCallSheet, PhoneHandsetIcon, requestCameraPermission} from '../chat/LiveVisionCallSheet';
import {liveLightStyle, shouldShowLiveLight} from '../chat/liveGlow';
import * as Haptics from 'expo-haptics';
import {colors as baseColors, containsChinese, layout, typography, type TypeRole} from '../theme';
import {languageFromLocales, textFor, type Language, type TextKey} from '../i18n';
import {list, record, sentImageId, string, type Json, type MessageBlock, type MessagePart, type PendingQuestion, type SessionView, type ThreadSummary, type WorkspaceView} from '../model/session';
import {Icon, IconButton} from './Icon';
import {chatPresentation, steerNote, type ChatMessageBlock, type SteerNoteKey} from '../model/chatPresentation';
import {turnError, turnErrorKey} from '../model/turnError';
import {taskMessage} from '../model/taskMessage';
import {FIRST_RESPONSE_TIMEOUT_MS, type OptimisticSubmission} from '../model/optimisticChat';
import {WorkingDots} from '../chat/WorkingDots';
import {gatewayLoad, onImeInsets, showKeyboard, type PanelTarget} from '../native/agent';
import {useChatBackdrop} from '../chat/useChatBackdrop';
import {useChatHost} from '../chat/ChatHostContext';
import {attachmentAction} from '../chat/chatHost';
import {chatEdgeZones} from '../chat/chatEdgeZones';
import {AUDIO_SETTINGS_ROUTE} from '../model/audioSettings';
import {BotBackdropTint} from '../chat/BotBackdropLayer';
import {ReplyMenu, type ReplyMenuTarget} from './ReplyMenu';
import {cardPanelActions, pinCardToPanels} from '../hooks/useGenUi';
import {cardId} from '../model/genuiStore';
import {presentationRequest} from '../model/genui';
import {QuoteChip, SentQuote} from '../chat/QuoteViews';
import {EdgeBlur} from '../native/EdgeBlur';
import {ChatIcon} from '../chat/ChatIcon';
import {chatBlur, chatColors, getChatAppearance, homeColors, chatMetrics, chatMotion, chatTitle, chatType, themed, themedStyles} from '../chat/chatTheme';
import {chatText} from '../chat/chatText';
import {MenuAppCard} from '../chat/MenuAppCard';
import {useDictation, type DictationFailure} from '../chat/useDictation';
import {failureOf, insertDictation, type DraftSelection} from '../chat/dictationText';
import {useReplySpeechState, useVoiceChatFocus} from '../chat/useVoiceChatFocus';
import {openVoiceSettings, stopReplySpeech} from '../native/voice';
import {openAiSetup} from '../native/aiSetup';
import {chatHotCut} from '../native/hotCutInstall';
import {useAttachmentMemory, useComposerFocusMemory, usePanelMemory, useRestoredPanels} from '../state/useChatStateCells';
import {DictationBar} from './DictationBar';
import {ChatSidebar} from '../chat/ChatSidebar';
import {TaskTrace} from '../chat/TaskTrace';
import {useRemoteTasks} from '../hooks/useRemoteTasks';
import {useExternalSessions} from '../hooks/useExternalSessions';
import {hasTrace, turnPresentation} from '../model/taskTrace';
import {addChatBack, type ChatBackControls} from '../chat/chatBack';
import {type TakuBotState} from '../chat/TakuBotAvatar';
import {useAvatarMood} from '../chat/AvatarBubble';
import {projectsTextFor} from '../i18n/projects';
import {TakuHeaderFace} from '../chat/TakuHeaderFace';
import {AllTasksSheet} from '../chat/AllTasksSheet';
import {JumpHighlightRow, OutboundDispatchesSheet, OutboundPaperplaneButton} from '../chat/OutboundDispatchesSheet';
import {BotInfoGlyph, BotSettingsSheet} from '../chat/BotSettingsSheet';
import {avatarLanguage, avatarLineText, takuFace} from '../chat/avatarExpression';
import {takuBotState} from '../chat/takuBotState';
import {PanelContextChip, PanelEditPrompt, usePanelTitle} from '../chat/PanelEditing';
import {TOP_STRIP_HEIGHT, TopTaskStrip, useClock} from '../chat/TopTaskStrip';
import {TaskRunSheet} from '../chat/TaskRunSheet';
import {MessageTimeSeparator, TimeRevealProvider, TimeRevealRow, useTimeReveal} from '../chat/MessageTimeSeparator';
import {rowTimes, timeSeparators} from '../chat/chatTimestamp';
import {projectsStore, useProjects, useProjectTasks} from '../hooks/useProjects';
import {useTaskRun} from '../hooks/useTaskRun';
import {activeStripTasks, projectConversations, STRIP_LIMIT, stripFromDelegation, stripTasks, type ProjectSummary, type StripTask} from '../model/projects';
import type {MirrorTarget} from '../model/workspaceMirror';
import {WorkspaceMirrorModal} from './WorkspaceMirrorModal';
import {extractOutboundDispatches, findTargetMessage, type OutboundDispatch} from '../model/outboundDispatches';
import {pendingSessions} from '../model/externalSessions';
import {SentImage} from '../chat/SentImage';
import {ProposalCard} from '../chat/ProposalCard';
import {EventWakeMarker} from '../chat/EventWakeMarker';
import {DelegationCards} from '../chat/DelegationCard';
import {StandaloneDelegationList} from '../chat/StandaloneDelegationCard';
import {StandaloneTaskIds} from '../chat/standaloneDelegations';
import {cardComputer, conversationDelegations, placeDelegations} from '../model/delegationTimeline';
import type {Delegation} from '../model/delegation';
import {isMainConversation, partitionThreads} from '../model/singleChat';
import {STRIP_TASKS} from '../model/taskStatus';
import {useTaskStatuses} from '../hooks/useTaskStatuses';
import {useProactiveProposals} from '../hooks/useProactiveProposals';
import {proposalsFor} from '../model/proactiveEvents';
import {sheetSpace, type ImeGeometry} from '../model/sheetGeometry';
import {emptyPreview, PREVIEW_FRESH_MS, PREVIEW_LOAD_TIMEOUT_MS, PREVIEW_REFRESH_MS, previewReducer} from '../model/preview';
import {rowDemand, sameBand, visibleBand, type CardDemand, type RowBand} from '../chat/cardDemand';
import {createChatScrollState, createScrollIntent, nextScrollIntent, distanceFromBottom, reduceChatScroll, sameChatScrollState, type ChatScrollEffect, type ChatScrollEvent, type ChatScrollState, type ScrollIntentEvent} from '../chat/chatScroll';
import {capturePosition, extendWindow, hasOlder, INITIAL_WINDOW_SIZE, initialWindow, restoreOffset, ScrollPositionCache, SETTLE_TIMEOUT_MS, shouldLoadOlder, windowForPosition, windowedBlocks, type ChatWindow, type RowFrame, type ScrollPosition} from '../chat/chatWindow';
import {ATTACH_MENU_RADIUS, AttachMenu, PluginChip, PluginSuggestions, type AttachChoice} from '../chat/ComposerMenus';
import {ChromeIcon} from '../chat/ChromeIcon';
import {insertMentionTrigger, mentionAt, removeMention} from '../chat/pluginMention';
import type {ComposerAttachment, ComposerPlugin, ComposerQuote, ComposerRecovery} from '../hooks/composerDraft';
import type {PluginRepository} from '../plugins/contracts';
import {attachmentPreviewUri} from '../native/composerPicker';
import type {ComposerPickerKind} from '../native/composerPicker';
import {DocumentPreviewProvider, DocumentTurnScope, type DocumentPreviewContextValue} from '../documents/DocumentPreviewContext';
import {ArtifactCardList} from '../documents/ArtifactCard';
import {listArtifacts, type ArtifactSummary} from '../documents/documentClient';
import {
  buildArtifactScopeKey,
  buildMainArtifactsRequest,
  extractTurnArtifacts,
  mergeTurnArtifacts,
  selectScopedArtifacts,
} from '../documents/turnArtifacts';

const colors = themed(() => ({...baseColors, ink: chatColors.textPrimary, secondary: chatColors.textSecondary,
  muted: chatColors.textTertiary, border: chatColors.hairline, subtle: chatColors.fillControl,
  control: chatColors.fillControl, surface: chatColors.surfaceRaised, page: chatColors.backdropFallback,
  error: chatColors.textError, errorSurface: chatColors.errorSurface}));

export interface AgentChatScreenProps {
  session: SessionView | null;
  threads: ThreadSummary[];
  workspaces: WorkspaceView[];
  loading: boolean;
  busy: boolean;
  /** False until the conversation's saved draft is restored; draft actions wait for it (BUG-0058). */
  draftReady?: boolean;
  error?: string;
  historyError?: string;
  workspaceError?: string;
  draft: string;
  draftSessionId: string;
  draftRevision: string | null;
  attachments: readonly ComposerAttachment[];
  recovery: readonly ComposerRecovery[];
  onRestoreSavedDraft: (id: string) => void;
  onPickAttachment: (kind: ComposerPickerKind) => void;
  onRemoveAttachment: (id: string) => void;
  /** Plugins attached to the next message with `@` (Figma 1-3); the native draft owns them. */
  plugins: readonly ComposerPlugin[];
  onAddPlugin: (pluginId: string) => void;
  onRemovePlugin: (pluginId: string) => void;
  /** What the next message replies to (long press → Quote); the native draft owns it. */
  quote?: ComposerQuote | null;
  onQuote?: (quote: ComposerQuote) => void;
  onClearQuote?: () => void;
  /** The panel the next send edits (Edit with Taku, Figma 4-1), and removing it from the composer. */
  panelTarget?: PanelTarget | null;
  onDetachPanel?: () => void;
  /** Open with the sidebar showing (the Panels page's menu button returns here). */
  initialSidebar?: boolean;
  /** Where `@` suggestions come from; the native plugin manager (as Plugin Market) by default. */
  pluginRepository?: PluginRepository;
  conversationKey?: string;
  /** The rows last seen in this conversation, shown while its first read is pending (display only). */
  cachedBlocks?: readonly MessageBlock[] | null;
  /** Increments whenever a conversation is opened from outside the chat (e.g. the island card). */
  externalOpens?: number;
  optimisticSubmissions?: readonly OptimisticSubmission[];
  pendingSubmission?: {threadId: string; text: string; requestId: string; action: 'sendMessage' | 'steer' | 'continue'} | null;
  onRetrySubmission: () => void;
  onContinueWithoutResending: () => void;
  onRestoreFailedTask: (taskId: string) => void;
  onDraftChange: (value: string) => void;
  onDictationDraftChange: (value: string, expected: {threadId: string; revision: string; text: string}) => Promise<boolean>;
  onSend: () => void;
  onStop: () => void;
  onSelectThread: (id: string) => void;
  onCreateThread: () => void;
  primaryThreadId?: string;
  isMainChat?: boolean;
  onSelectMainChat?: () => void;
  /** TAKU carries on in a new conversation, taking the given unsent request along as a draft. */
  onStartMainAfresh?: (carry?: string, taskId?: string) => void;
  onCreateTaskThread?: () => void;
  onRefresh: () => void;
  onAnswer: (key: string, response: Json) => void;
  onOpenWorkspace: (workspace: WorkspaceView) => void;
  onClose: () => void;
  /** Reads the Task list again. Stable across renders. */
  onOpenHistory?: () => void;
  /** The conversation is on screen (the app is in front and its Activity started). */
  visible?: boolean;
  renderMarkdown?: (text: string, active: boolean, itemId: string) => ReactNode;
  /**
   * Generated cards render through the app; the chat only places them in order with the text.
   * `demand` is the row's share of native demand: visible on screen, preload in the bounded band
   * around it, or null once it is scrolled away.
   */
  renderCard?: (part: MessagePart, language: Language, demand: CardDemand) => ReactNode;
  /** Collapse (2-1 → 1-1): hand the conversation to the home Dynamic Island. */
  onCollapse?: () => void;
}

/** A missing fal key is fixable from the chat: the prompt opens the fal connection card (Figma 2-5). */
function promptFalKey(ct: ReturnType<typeof chatText>, message: 'voiceFalKeyMissing' | 'liveFalKeyMissing') {
  Alert.alert(ct('voiceFalKeyTitle'), ct(message), [
    {text: ct('cancel'), style: 'cancel'},
    {text: ct('addFalKey'), onPress: () => { openAiSetup('fal'); }},
  ]);
}

/** A missing Gemini Live API key is configured in Taku Audio settings. */
function promptGeminiLiveKey(ct: ReturnType<typeof chatText>, onOpenAudioSettings: () => void) {
  Alert.alert(ct('liveGeminiKeyTitle'), ct('liveGeminiKeyMissing'), [
    {text: ct('cancel'), style: 'cancel'},
    {text: ct('openTakuAudioSettings'), onPress: onOpenAudioSettings},
  ]);
}

function Label({children, role = 'body', style, ...props}: Omit<TextProps, 'role'> & {role?: TypeRole}) {
  const value = typeof children === 'string' ? children : '';
  return <Text {...props} style={[typography(role, containsChinese(value)), {color: colors.ink}, style]}>{children}</Text>;
}

function OriginalRequestPreview({text, language}: {text: string; language: Language}) {
  const [expanded, setExpanded] = useState(false), t = textFor(language);
  return <>
    <Pressable accessibilityRole="button" accessibilityState={{expanded}} accessibilityLabel={t(expanded ? 'hideOriginalRequest' : 'showOriginalRequest')}
      onPress={() => setExpanded(!expanded)} style={styles.pendingPreviewToggle}>
      <Label role="caption" numberOfLines={2} style={styles.flex}>{expanded ? t('originalRequest') : text}</Label>
      <Icon name={expanded ? 'chevron_down' : 'chevron_right'} size={16} color={colors.secondary}/>
    </Pressable>
    {expanded && <ScrollView style={styles.pendingPreviewExpanded} nestedScrollEnabled keyboardShouldPersistTaps="handled"><Label selectable role="caption">{text}</Label></ScrollView>}
  </>;
}

/**
 * Under a user message sent while a turn ran: guiding the current reply (live steer, or the turn yields to it at
 * its next safe step), or honestly queued until the reply ends (with why, when the engine cannot take it mid-reply).
 */
function SteerNote({id, note, language}: {id: string; note: SteerNoteKey; language: Language}) {
  const queued = note === 'messageQueued' || note === 'messageQueuedNoMidTurn';
  return <Label testID={`${queued ? 'queued' : 'steering'}-${id}`} role="caption" style={[styles.secondary, styles.userNote]}>{textFor(language)(note)}</Label>;
}

/**
 * The one place an unconfirmed send is reported (no banner, no error under the message). It stays up
 * while a check runs, so the screen does not jump; Check delivery shows that it is working instead
 * of disappearing, and is tappable again as soon as the check ends.
 */
function PendingSubmissionCard({text, language, checking, compact, onRetry, onContinue}: {text: string; language: Language; checking: boolean; compact: boolean; onRetry: () => void; onContinue: () => void}) {
  const t = textFor(language);
  // The message is already in the conversation as its own bubble: one quiet line under it, not a card
  // that repeats it. Check asks by the original request ID; Edit takes it back into the composer.
  if (compact) return <View testID="pending-submission" style={styles.pendingInline}>
    {checking ? <ActivityIndicator size="small" color={chatColors.icon}/> : null}
    <Label role="caption" style={styles.secondary}>{t(checking ? 'checkingDelivery' : 'deliveryPendingShort')}</Label>
    <Pressable testID="retry-original-submission" accessibilityRole="button" accessibilityLabel={t('retryOriginalRequest')}
      accessibilityState={{disabled: checking, busy: checking}} disabled={checking} onPress={onRetry} hitSlop={8} style={checking && styles.sendDisabled}>
      <Label role="caption">{t('checkShort')}</Label>
    </Pressable>
    <Pressable testID="continue-unconfirmed" accessibilityRole="button" accessibilityLabel={t('continueWithoutResending')}
      accessibilityHint={t('continueUnconfirmedExplanation')} accessibilityState={{disabled: checking}} disabled={checking} onPress={onContinue} hitSlop={8} style={checking && styles.sendDisabled}>
      <Label role="caption">{t('editShort')}</Label>
    </Pressable>
  </View>;
  return <View testID="pending-submission" style={styles.pendingSubmission}>
    <Label role="meta">{t('deliveryUnconfirmed')}</Label>
    <Label role="caption" style={styles.secondary}>{t('retryOriginalExplanation')}</Label>
    <OriginalRequestPreview text={text} language={language}/>
    <Pressable testID="retry-original-submission" accessibilityRole="button" accessibilityLabel={t(checking ? 'checkingDelivery' : 'retryOriginalRequest')}
      accessibilityState={{disabled: checking, busy: checking}} disabled={checking} onPress={onRetry} style={styles.pendingRetry}>
      {checking ? <ActivityIndicator size="small" color={chatColors.icon}/> : <Icon name="refresh" size={16} color={chatColors.icon}/>}
      <Label role="meta">{t(checking ? 'checkingDelivery' : 'retryOriginalRequest')}</Label>
    </Pressable>
    <Label role="caption" style={styles.secondary}>{t('continueUnconfirmedExplanation')}</Label>
    <Pressable testID="continue-unconfirmed" accessibilityRole="button" accessibilityLabel={t('continueWithoutResending')}
      accessibilityState={{disabled: checking}} disabled={checking} onPress={onContinue} style={[styles.pendingRetry, checking && styles.sendDisabled]}>
      <Label role="meta">{t('continueWithoutResending')}</Label>
    </Pressable>
  </View>;
}

/**
 * [afresh] is offered on TAKU's own conversation only: when a request fails there, TAKU can carry
 * on in a new conversation instead of leaving the user with a main conversation that cannot answer.
 */
function FailedTaskCard({failure, language, busy, draftReady, onRestore, afresh}: {failure: {taskId: string; message: string; messageCode?: string; messageNotes?: readonly string[]; prompt: string}; language: Language; busy: boolean; draftReady: boolean; onRestore: (taskId: string) => void;
  afresh?: {label: string; hint: string; run: () => void}}) {
  const t = textFor(language);
  return <View testID="failed-task-card" style={styles.pendingSubmission}>
    <Label role="meta" style={{color: colors.error}}>{t('taskFailed')}</Label>
    {!!failure.message && <Label selectable role="meta">{taskMessage(language, failure.messageCode, failure.message, failure.messageNotes)}</Label>}
    {!!failure.prompt && <OriginalRequestPreview text={failure.prompt} language={language}/>}
    <Label role="caption" style={styles.secondary}>{t(busy || draftReady ? 'restoreDraftExplanation' : 'restoreNeedsDraft')}</Label>
    <Pressable testID="restore-failed-task" accessibilityRole="button" accessibilityLabel={t('restoreFailedRequest')}
      accessibilityState={{disabled: busy || !draftReady}} disabled={busy || !draftReady} onPress={() => onRestore(failure.taskId)}
      style={[styles.pendingRetry, (busy || !draftReady) && styles.sendDisabled]}>
      <Icon name="arrow_left" size={16} color={chatColors.icon}/><Label role="meta">{t('restoreFailedRequest')}</Label>
    </Pressable>
    {afresh && <>
      <Label role="caption" style={styles.secondary}>{afresh.hint}</Label>
      <Pressable testID="continue-afresh" accessibilityRole="button" accessibilityLabel={afresh.label} accessibilityState={{disabled: busy}} disabled={busy}
        onPress={afresh.run} style={[styles.pendingRetry, busy && styles.sendDisabled]}>
        <ChatIcon name="plus" size={16} color={chatColors.icon}/><Label role="meta">{afresh.label}</Label>
      </Pressable>
    </>}
  </View>;
}

const statusKey: Record<string, TextKey> = {running: 'working', completed: 'completed', failed: 'failed', stopped: 'stopped', waiting: 'waiting', unknown: 'unknown'};

type ViewHandle = React.ComponentRef<typeof View>;

const hasBody = (block: ChatMessageBlock) => !!block.text || !!block.parts?.some(part => part.card || part.menuAppPackage || part.replyState);


function MessageBody({block, language, renderMarkdown, renderCard, demand}: {block: ChatMessageBlock; language: Language; renderMarkdown?: AgentChatScreenProps['renderMarkdown']; renderCard?: AgentChatScreenProps['renderCard']; demand: CardDemand}) {
  return <View style={styles.messageParts}>
    {!renderMarkdown && !!block.text && <AssistantBubble><Label style={styles.replyText}>{block.text}</Label></AssistantBubble>}
    {block.parts.map(part => <React.Fragment key={part.id}>
      {renderMarkdown && (part.card && renderCard ? renderCard(part, language, demand) : <>
        {!!part.text && <AssistantBubble>{renderMarkdown(part.text, part.active, part.id)}</AssistantBubble>}
        {part.replyState && <Label role="meta" style={styles.secondary}>{textFor(language)(part.replyState.phase === 'interrupted' ? 'cardReplyInterrupted'
          : part.replyState.phase === 'failed' ? 'cardPresentationFailed' : 'cardUpdating')}</Label>}
      </>)}
      {part.menuAppPackage && <MenuAppCard key={part.menuAppPackage} packageName={part.menuAppPackage} language={language}/>}
    </React.Fragment>)}
  </View>;
}

/** What Taku is doing now: the nine-dot loader and one short line, updated step by step (BUG-0061). */
function WorkStatus({text}: {text: string}) {
  return <View testID="work-status" accessible accessibilityRole="progressbar" accessibilityLabel={text} accessibilityState={{busy: true}}
    accessibilityLiveRegion="polite" style={styles.workStatus}>
    <WorkingDots/>
    <Label role="meta" numberOfLines={1} style={[styles.secondary, styles.workStatusText]}>{text}</Label>
  </View>;
}

/** The owner's own row: their bubble (with its reaction and quote), or the marker of what woke TAKU. */
function UserMessage({block, language, onLongPressReply}: {block: ChatMessageBlock; language: Language; onLongPressReply?: (block: ChatMessageBlock, body: ViewHandle) => void}) {
  const mine = useRef<ViewHandle>(null);
  const t = textFor(language);
  // A turn the event bus started has no message from the user: the stream marks what woke TAKU.
  if (block.eventWake) return <EventWakeMarker frame={block.eventWake} language={language}/>;
  // Long press opens Quote / Copy / Select over the bubble (iMessage), as on Taku's replies.
  const longPress = () => { if (mine.current) onLongPressReply?.(block, mine.current); };
  const bubble = <Pressable ref={mine} testID={`user-message-${block.id}`} style={styles.userBubble}
    disabled={!block.text || !onLongPressReply} onLongPress={longPress}
    accessibilityActions={block.text ? [{name: 'longpress', label: t('copy')}] : undefined} onAccessibilityAction={longPress}>
    {!!block.text && <Text style={[chatType.bodyLg(containsChinese(block.text)), styles.userText]}>{block.text}</Text>}
    {block.attachments.map((name, i) => {
      // A sent image shows itself (issue #131 F04); a file or plugin keeps its name.
      const image = sentImageId(name);
      return image ? <SentImage key={`${name}-${i}`} fileId={image} language={language}/>
        : <Label key={`${name}-${i}`} role="caption" style={styles.attachment}>{name === 'image' ? t('image') : name}</Label>;
    })}
    {block.requestStopped && <Label role="caption" style={styles.secondary}>{t('requestStopped')}</Label>}
  </Pressable>;
  const quoted = block.quote && <SentQuote quote={block.quote} language={language}/>;
  return <View style={styles.userWrap}>{block.reaction ? <View>
    <View style={styles.userWrapReacted}>{bubble}</View>
    <View testID={`reaction-${block.id}`} accessible accessibilityLabel={`${t('reactionLabel')} ${block.reaction}`} style={styles.reaction}>
      <Svg pointerEvents="none" style={StyleSheet.absoluteFill} width="100%" height="100%">
        <Defs><LinearGradient id="reaction-frost" x1="0%" y1="0%" x2="0%" y2="100%">
          <Stop offset="0" stopColor={chatColors.bubble} stopOpacity={0.32}/>
          <Stop offset="1" stopColor={chatColors.bubble} stopOpacity={0.12}/>
        </LinearGradient></Defs>
        <Rect width="100%" height="100%" fill="url(#reaction-frost)"/>
      </Svg>
      <View pointerEvents="none" style={styles.reactionTint}/>
      <Text allowFontScaling={false} style={styles.reactionText}>{block.reaction}</Text>
    </View>
  </View> : bubble}{quoted}</View>;
}

/**
 * Every assistant reply, TAKU's single chat and a Task's alike: the process trace in place of a one-line work status,
 * live while the turn runs and folded into one line above the answer once it ends ("Worked for 24s · 8 steps ▸",
 * chat/TaskTrace, after pingdotgg/t3code's work log), then the answer, delegation cards and end state.
 */
function ReplyMessage({block, language, renderMarkdown, renderCard, demand, onLongPressReply, outboundDispatches, onOpenOutbound, conversationArtifacts, conversationId, projectId}: {block: ChatMessageBlock; language: Language; renderMarkdown?: AgentChatScreenProps['renderMarkdown']; renderCard?: AgentChatScreenProps['renderCard']; demand: CardDemand; onLongPressReply?: (block: ChatMessageBlock, body: ViewHandle) => void; outboundDispatches?: readonly OutboundDispatch[]; onOpenOutbound?: (dispatches: readonly OutboundDispatch[]) => void; conversationArtifacts?: readonly ArtifactSummary[]; conversationId?: string; projectId?: string}) {
  const t = textFor(language);
  const body = useRef<ViewHandle>(null);
  const {fontScale} = useWindowDimensions();
  const hasText = Boolean(block.text.trim());
  const traced = hasTrace(block);
  const waiting = block.active && !['failed', 'stopped'].includes(block.status) && !hasBody(block) && !traced;
  const untrackedPending = waiting && block.responsePending === undefined;
  const [timedOutBlock, setTimedOutBlock] = useState<string | null>(null);
  useEffect(() => {
    if (!untrackedPending) return;
    const id = block.id;
    const timer = setTimeout(() => setTimedOutBlock(id), FIRST_RESPONSE_TIMEOUT_MS);
    return () => clearTimeout(timer);
  }, [block.id, untrackedPending]);
  const canCopy = !!block.text && (!block.active || block.parts.some(part => part.card?.kind === 'primary'));
  const responseError = (block.responseError && taskMessage(language, block.responseErrorCode, block.responseError)) || (block.responseErrorKey ? t(block.responseErrorKey) : untrackedPending && timedOutBlock === block.id ? t('replyTimeout') : '');
  const showState = !responseError && (block.status === 'failed' || block.status === 'stopped');
  // Before the first step arrives the dots say the Task has started; after that the trace says what it does.
  const starting = !responseError && waiting && (block.responsePending ?? true);
  const hasOutbound = Boolean(outboundDispatches && outboundDispatches.length > 0 && onOpenOutbound);
  const hasReplyContent = hasBody(block) || !!responseError;
  const turnArtifacts = useMemo(
    () => mergeTurnArtifacts(extractTurnArtifacts(block.activity), {
      replyText: block.text,
      conversationArtifacts,
      conversationId,
      projectId,
      startedAtMs: block.startedAtMs,
      completedAtMs: block.completedAtMs,
    }),
    [block.activity, block.text, block.startedAtMs, block.completedAtMs, conversationArtifacts, conversationId, projectId],
  );
  return <View testID={`task-turn-${block.id}`} style={styles.assistant}>
    {traced && <TaskTrace block={block} language={language}/>}
    {starting && <WorkStatus text={t('working')}/>}
    {hasReplyContent && <View style={hasOutbound ? styles.replyBodyRow : undefined}>
      <Pressable ref={body} testID={`reply-body-${block.id}`} style={[hasOutbound && styles.replyBodyShrink, {minHeight: 26 * fontScale}]}
        disabled={!canCopy || !onLongPressReply} onLongPress={() => { if (body.current) onLongPressReply?.(block, body.current); }}
        accessibilityActions={canCopy ? [{name: 'longpress', label: t('copy')}] : undefined}
        onAccessibilityAction={() => { if (body.current) onLongPressReply?.(block, body.current); }}>
        {hasBody(block) && <DocumentTurnScope activity={block.activity}><MessageBody block={block} language={language} renderMarkdown={renderMarkdown} renderCard={renderCard} demand={demand}/></DocumentTurnScope>}
        {!!responseError && <Label accessibilityLiveRegion="polite" role="meta" style={{color: colors.error}}>{responseError}</Label>}
      </Pressable>
      {hasOutbound && outboundDispatches && onOpenOutbound && <OutboundPaperplaneButton count={outboundDispatches.length}
        language={language} testID={`outbound-dispatches-btn-${block.id}`} onPress={() => onOpenOutbound(outboundDispatches)}/>}
    </View>}
    {!hasReplyContent && hasOutbound && outboundDispatches && onOpenOutbound && <View style={styles.replyBodyRow}>
      <OutboundPaperplaneButton count={outboundDispatches.length} language={language}
        testID={`outbound-dispatches-btn-${block.id}`} onPress={() => onOpenOutbound(outboundDispatches)}/>
    </View>}
    {turnArtifacts.length > 0 && <ArtifactCardList artifacts={turnArtifacts} language={language} testID={`turn-artifacts-${block.id}`}/>}
    <DelegationCards activity={block.activity} language={language}/>
    {showState && <View style={styles.stateRow}><Label role="meta" style={{color: block.status === 'failed' ? colors.error : colors.secondary}}>{t(block.status === 'stopped' ? (hasText || block.activity.length ? 'responseStopped' : 'requestStopped') : statusKey[block.status])}</Label></View>}
  </View>;
}

function WorkspacePreview({uri, language, style}: {uri: string; language: Language; style?: StyleProp<ViewStyle>}) {
  const [state, dispatch] = useReducer(previewReducer, undefined, emptyPreview);
  const [viewport, setViewport] = useState({width: 0, height: 0});
  const t = textFor(language);
  useEffect(() => {
    const tick = () => {if (AppState.currentState === 'active') dispatch({type: 'tick', now: Date.now(), uri});};
    tick();
    const timer = setInterval(tick, PREVIEW_REFRESH_MS);
    const lifecycle = AppState.addEventListener('change', status => {
      dispatch({type: 'hide'});
      if (status === 'active') tick();
    });
    return () => {clearInterval(timer); lifecycle.remove();};
  }, [uri]);
  const expiry = Math.min(
    state.visible?.loadedAt !== null && state.visible ? state.visible.loadedAt + PREVIEW_FRESH_MS : Infinity,
    state.pending ? state.pending.requestedAt + PREVIEW_LOAD_TIMEOUT_MS : Infinity,
  );
  useEffect(() => {
    if (!Number.isFinite(expiry)) return;
    const timer = setTimeout(() => {
      if (AppState.currentState === 'active') dispatch({type: 'tick', now: Date.now(), uri});
    }, Math.max(1, expiry - Date.now()));
    return () => clearTimeout(timer);
  }, [expiry, uri]);
  const frames = [state.visible, state.pending].filter(frame => frame !== null);
  const unavailable = state.failed || !uri || uri.startsWith('data:') && state.inlineConsumed && !state.visible && !state.pending;
  return <View style={[styles.preview, style]} onLayout={event => setViewport({width: event.nativeEvent.layout.width, height: event.nativeEvent.layout.height})}>
    {frames.map(frame => {
      const scale = Number.isFinite(frame.width) && Number.isFinite(frame.height) && frame.width > 0 && frame.height > 0 && viewport.width > 0 && viewport.height > 0
        ? Math.max(viewport.width / frame.width, viewport.height / frame.height) : null;
      // Each Image retains its source. Promote the loaded back buffer without reloading it.
      const imageFrame = scale !== null
        ? {position: 'absolute' as const, top: 0, left: (viewport.width - frame.width * scale) / 2,
          width: frame.width * scale, height: frame.height * scale}
        : StyleSheet.absoluteFill;
      return <Image key={frame.id} source={{uri: frame.uri}} resizeMode="contain" fadeDuration={0}
        style={[imageFrame, state.visible?.id !== frame.id && {opacity: 0}]} onLoad={event => {
          if (AppState.currentState !== 'active') return;
          const {width, height} = event.nativeEvent.source;
          dispatch({type: 'loaded', id: frame.id, now: Date.now(), width, height});
        }} onError={() => dispatch({type: 'error', id: frame.id, now: Date.now()})}/>;
    })}
    {!state.visible && <View style={styles.previewPlaceholder}>{!unavailable && <ActivityIndicator color={colors.white}/>}<Label role="meta" style={styles.previewPlaceholderText}>{t(unavailable ? 'previewUnavailable' : 'loadingPreview')}</Label></View>}
  </View>;
}

function WorkspaceCard({workspace, language, onPress}: {workspace: WorkspaceView; language: Language; onPress: () => void}) {
  const t = textFor(language), identity = `${workspace.threadId}/${workspace.screenKey}/${workspace.generation}/${workspace.previewUri}`;
  return <Pressable accessibilityRole="button" accessibilityLabel={`${t('viewScreen')}: ${workspace.title || workspace.packageName}`} onPress={onPress} style={styles.workspace}>
    <View style={styles.workspaceHeading}><View style={[styles.statusDot, {backgroundColor: colors.muted}]}/><Label role="caption" numberOfLines={1} style={styles.workspaceTitle}>{workspace.title || workspace.packageName || t('virtualScreen')}</Label><Icon name="expand" size={16} color={colors.white}/></View>
    <WorkspacePreview key={identity} uri={workspace.previewUri} language={language}/>
  </Pressable>;
}

function PendingCard({question, language, busy, onAnswer, onOpenRequest}: {question: PendingQuestion; language: Language; busy: boolean; onAnswer: AgentChatScreenProps['onAnswer']; onOpenRequest: () => void}) {
  const t = textFor(language), [answers, setAnswers] = useState<Record<string, string>>({});
  const args = record(question.params.arguments), method = question.method;
  let title = string(args.title) || string(args.question) || t('needsYou');
  let description = string(args.summary), options: {label: string; response: Json; primary?: boolean}[] = [];
  if (method === 'phone/askUser') options = list(args.options).filter(v => typeof v === 'string').map((label, optionIndex) => ({label: string(label), response: {optionIndex}, primary: optionIndex === 0}));
  if (method === 'phone/confirmAction') options = [{label: string(args.confirmLabel) || t('confirm'), response: {decision: 'confirm'}, primary: true}, {label: t('editDetails'), response: {decision: 'modify'}}, {label: t('notNow'), response: {decision: 'cancel'}}];
  if (method === 'phone/action/requestApproval') { title = string(question.params.reason) || t('needsYou'); options = [{label: t('allowOnce'), response: {decision: 'accept'}, primary: true}, {label: t('decline'), response: {decision: 'decline'}}]; }
  const questions = method === 'item/tool/requestUserInput' ? list(question.params.questions).map(record) : [];
  const supported = options.length > 0 || questions.length > 0;
  const submitAnswers = () => onAnswer(question.key, {answers: Object.fromEntries(questions.map(q => [string(q.id), {answers: [answers[string(q.id)].trim()]}]))});
  return <View style={styles.question}>
    <View style={styles.questionEyebrow}><View style={[styles.statusDot, {backgroundColor: colors.brand}]}/><Label role="caption" style={styles.secondary}>{t('needsYou')}</Label></View>
    <Label role="label">{title}</Label>
    {!!description && <Label role="meta" style={styles.questionDescription}>{description}</Label>}
    {method === 'phone/confirmAction' && list(args.fields).map((field, i) => { const f = record(field); return <View key={i} style={[styles.fact, f.style === 'notice' && styles.notice]}><Label role="caption" style={styles.secondary}>{string(f.label)}</Label><Label>{string(f.value)}</Label></View>; })}
    {questions.map((q, i) => <View key={string(q.id) || i} style={styles.questionInput}>
      <Label>{string(q.question)}</Label>
      {list(q.options).map((option, j) => { const o = record(option), label = string(o.label), selected = answers[string(q.id)] === label; return <Pressable key={j} accessibilityRole="button" accessibilityState={{selected, disabled: busy}} disabled={busy} onPress={() => setAnswers(previous => ({...previous, [string(q.id)]: label}))} style={[styles.option, selected && styles.selectedOption]}><Label role="meta">{label}</Label>{!!o.description && <Label role="caption" style={styles.secondary}>{string(o.description)}</Label>}</Pressable>; })}
      <TextInput accessibilityLabel={string(q.question)} placeholder={t('answerPlaceholder')} placeholderTextColor={colors.muted}
        secureTextEntry={q.isSecret === true} autoCorrect={q.isSecret !== true} value={answers[string(q.id)] || ''} editable={!busy}
        onChangeText={value => setAnswers(previous => ({...previous, [string(q.id)]: value}))} style={[typography('body', language === 'zh'), styles.answerInput]}/>
    </View>)}
    {options.map((option, i) => <Pressable key={i} accessibilityRole="button" disabled={busy} onPress={() => onAnswer(question.key, option.response)}
      style={({pressed}) => [styles.answerButton, option.primary && styles.primaryButton, busy && {opacity: 0.4}, pressed && {opacity: 0.7}]}><Label role="meta" style={{color: option.primary ? colors.white : colors.ink}}>{option.label}</Label></Pressable>)}
    {questions.length > 0 && <Pressable accessibilityRole="button" disabled={busy || questions.some(q => !answers[string(q.id)]?.trim())} onPress={submitAnswers}
      style={[styles.answerButton, styles.primaryButton, (busy || questions.some(q => !answers[string(q.id)]?.trim())) && {opacity: 0.4}]}><Label role="meta" style={{color: colors.white}}>{t('submit')}</Label></Pressable>}
    {!supported && <><Label role="meta" style={styles.questionDescription}>{t('unsupportedRequest')}</Label><Pressable accessibilityRole="button" onPress={onOpenRequest} style={styles.answerButton}><Label role="meta">{t('nativeControls')}</Label></Pressable></>}
  </View>;
}

/** [opens] is the outside-open count when the layer was shown; a later outside open hides it. */
type Layer = {kind: 'sidebar'; opens: number};

/** Where the reader left each conversation, for as long as the app runs (LRU of SCROLL_CACHE_LIMIT). */
const chatPositions = new ScrollPositionCache();

/** Each mounted row's frame in the list's content, by block id, as the list lays the rows out. */
interface RowFrames {
  frames: Map<string, RowFrame>;
  onLaid: () => void;
}
const RowFramesContext = createContext<RowFrames | null>(null);

/** The list's own cell, which also records where its row sits (`layout.y` is in content coordinates). */
function ChatRowCell({item, style, onLayout, onFocusCapture, children}: Pick<ViewProps, 'style' | 'onLayout' | 'onFocusCapture' | 'children'> & {item: ChatMessageBlock}) {
  const rows = useContext(RowFramesContext);
  const id = item.id;
  useEffect(() => () => { rows?.frames.delete(id); }, [rows, id]);
  return <View style={style} onFocusCapture={onFocusCapture} onLayout={event => {
    const {y, height} = event.nativeEvent.layout;
    rows?.frames.set(id, {y, height});
    onLayout?.(event);
    rows?.onLaid();
  }}>{children}</View>;
}

interface WindowState {
  viewKey: string;
  /** null until the conversation has rows (it is still loading, or new). */
  window: ChatWindow | null;
  /** The remembered position it reopened with (undefined: never left, so it opens at the end). */
  position: ScrollPosition | undefined;
  /** Rows mounted at once when it opened: the whole opening window, so its anchor row is laid out. */
  mountedAtOpen: number;
  /** Whether the list hides until it sits on its opening position. */
  settle: boolean;
}

export function AgentChatScreen(props: AgentChatScreenProps) {
  // The window this chat lives in: the conversation Activity's router stack, or Taku Home's -1 page (src/chat/chatHost.ts).
  const host = useChatHost();
  // Live-OS state cells (src/state/restoreContract.ts): the sidebar and sheets this host had open before a reload.
  const restoredPanels = useRestoredPanels(host.viewScope);
  const {focused: isFocused, ownsWindow} = host;
  const locales = useLocales(), language = languageFromLocales(locales), t = textFor(language), ct = chatText(language), insets = useSafeAreaInsets();
  const dimensions = useWindowDimensions();
  const [measuredHostHeight, setMeasuredHostHeight] = useState<number | null>(null);
  // On the -1 page the embedding window pads the React root above the keyboard itself: the chat
  // just lays out in the smaller root, with no IME geometry or keyboard avoidance of its own.
  const hostIme = host.ime === 'host';
  const nativeIme = !hostIme && Platform.OS === 'android' && Number(Platform.Version) >= 30;
  const [imeGeometry, setImeGeometry] = useState<ImeGeometry | null>(null);
  const [legacyKeyboardVisible, setKeyboardVisible] = useState(() => Keyboard.isVisible());
  const keyboardVisible = nativeIme ? imeGeometry?.visible === true : !hostIme && legacyKeyboardVisible;
  useEffect(() => {
    if (hostIme) return;
    if (nativeIme) {
      const subscription = onImeInsets(setImeGeometry);
      return () => subscription.remove();
    }
    const show = Keyboard.addListener(Platform.OS === 'ios' ? 'keyboardWillShow' : 'keyboardDidShow', () => setKeyboardVisible(true));
    const hide = Keyboard.addListener(Platform.OS === 'ios' ? 'keyboardWillHide' : 'keyboardDidHide', () => setKeyboardVisible(false));
    const lifecycle = AppState.addEventListener('change', state => {
      if (state === 'active') setKeyboardVisible(Keyboard.isVisible());
    });
    return () => {show.remove(); hide.remove(); lifecycle.remove();};
  }, [nativeIme, hostIme]);
  // An outside open (island card, Feed, Panel) shows that conversation, and dismisses any open navigation overlay.
  const externalOpens = props.externalOpens ?? 0;
  const [openedLayer, setLayer] = useState<Layer | null>(() => props.initialSidebar || restoredPanels.sidebar ? {kind: 'sidebar', opens: externalOpens} : null);
  const layer = openedLayer?.opens === externalOpens ? openedLayer : null;
  // The sidebar pushes in from the left while the conversation slides right (0 closed, 1 open).
  const [drawer] = useState(() => new Animated.Value(props.initialSidebar || restoredPanels.sidebar ? 1 : 0));
  // An outside open dismisses the sidebar at once; the conversation is back in place.
  useEffect(() => { if (!layer) drawer.setValue(0); }, [layer, drawer]);
  useChatBackdrop(ownsWindow);
  // Taku Home lists panels; opening one hands off to the desktop.
  const [composerHeight, setComposerHeight] = useState(40);
  const [mirrorTarget, setMirrorTarget] = useState<MirrorTarget | null>(null);
  const [composerBox, setComposerBox] = useState(64);
  // Where the composer sits over the list (its stack, then the composer inside it), for its glass backdrop.
  const [stackFrame, setStackFrame] = useState<{x: number; y: number} | null>(null);
  const [composerFrame, setComposerFrame] = useState<{x: number; y: number; width: number; height: number} | null>(null);
  // The draft's length when it first wrapped in the pill: the composer stays stacked until the text
  // is cleared or well shorter, since the stacked line is wider and would otherwise flip it back.
  const [stackedAt, setStackedAt] = useState<number | null>(null);
  // Android uses one complete native geometry snapshot, never KAV's asynchronously resized child.
  const space = sheetSpace(nativeIme ? imeGeometry : null, measuredHostHeight ?? dimensions.height, 0);
  // Full host height; the keyboard covers its bottom `space.bottom` dp. Absolutely placed children
  // ignore the host's padding, so the composer and the list add that overlap themselves.
  const hostHeight = space.available + space.bottom;
  // Input limits follow the space left above the keyboard; shell insets are separate.
  const composerMaximum = space.available - insets.top < 500 ? 96 : 144;
  const oneLineHeight = Math.max(40, 24 * dimensions.fontScale + 16) + 2;
  const multilineComposer = props.draft.includes('\n') || composerHeight > oneLineHeight;
  // Figma 2-1: the title row sits under the status bar; the composer floats 40 dp above the screen
  // bottom (16 dp above the gesture bar). Figma 1-3: 16 dp above the keyboard.
  // `bare` chrome (the Fusion -1 page, src/chat/chatHost.ts): no title row; the page above the chat keeps `topInset`.
  const bareChrome = host.chrome === 'bare';
  const headerBottom = bareChrome ? host.topInset ?? 0 : insets.top + chatMetrics.header;
  const composerBottom = (keyboardVisible ? 16 : insets.bottom + 16) + space.bottom;
  const composerTop = hostHeight - composerBottom - composerBox;
  const scroll = useRef<FlatList<ChatMessageBlock>>(null);
  const [scrollState, setScrollState] = useState<ChatScrollState>(() => createChatScrollState());
  const scrollStateRef = useRef<ChatScrollState>(scrollState);
  const scrollMetrics = useRef({contentHeight: 0, viewportHeight: 0, offsetY: 0});
  const input = useRef<React.ComponentRef<typeof TextInput>>(null);
  const [demandBand, setDemandBand] = useState<RowBand | null>(null);
  // RN forbids replacing these handlers on the fly, so they live for the screen's lifetime.
  const [viewability] = useState(() => ({
    viewabilityConfig: {itemVisiblePercentThreshold: 10},
    onViewableItemsChanged: ({viewableItems}: {viewableItems: readonly {index?: number | null}[]}) => {
      const next = visibleBand(viewableItems.map(item => item.index));
      setDemandBand(previous => sameBand(previous, next) ? previous : next);
    },
  }));
  // Only a finger (a drag, or the fling right after it) moves the list as the user; see nextScrollIntent.
  const scrollIntent = useRef(createScrollIntent());
  const markScroll = (event: ScrollIntentEvent) => { scrollIntent.current = nextScrollIntent(scrollIntent.current, event); };
  // The opening position being applied while the list is hidden; null once it shows.
  const settling = useRef<{viewKey: string; position: ScrollPosition | undefined; revealing: boolean} | null>(null);
  const loadingOlder = useRef(false);
  const trySettleRef = useRef<() => void>(() => {});
  // A row laying out while the list is hidden may be the anchor it waits for.
  const [rowFrames] = useState<RowFrames>(() => ({frames: new Map(), onLaid: () => { if (settling.current) trySettleRef.current(); }}));
  // The native ScrollView's own end, not VirtualizedList.scrollToEnd: that one computes the offset from
  // JS cell metrics and the list's visible length, which are still empty right after a conversation
  // opens, so "the end" lands near the top and nothing later corrects it.
  const scrollToEnd = useCallback((animated: boolean) => {
    const native = scroll.current?.getNativeScrollRef();
    if (native) native.scrollToEnd({animated});
    else scroll.current?.scrollToEnd({animated});
  }, []);
  const applyScrollEffect = useCallback((effect: ChatScrollEffect) => {
    if (effect === 'none') return;
    scrollIntent.current = createScrollIntent();
    scrollToEnd(effect !== 'toBottomInstant');
  }, [scrollToEnd]);
  const dispatchScroll = useCallback((event: ChatScrollEvent) => {
    const {state: next, effect} = reduceChatScroll(scrollStateRef.current, event);
    scrollStateRef.current = next;
    setScrollState(previous => sameChatScrollState(previous, next) ? previous : next);
    applyScrollEffect(effect);
  }, [applyScrollEffect]);
  const sessionId = props.session?.id || '';
  const resolvedPrimaryId = props.primaryThreadId ?? '';
  const isMainChat = props.isMainChat ?? isMainConversation(sessionId, resolvedPrimaryId);
  const {mainThread, taskThreads} = useMemo(() => partitionThreads(props.threads, resolvedPrimaryId), [props.threads, resolvedPrimaryId]);
  const sidebarOpen = layer?.kind === 'sidebar';
  const visible = props.visible ?? true;
  // v2.0 workspace: the projects (read when the chat shows and each time the sidebar opens; an older system keeps them
  // on this phone) and the project whose supervisor conversation is on screen. A phone-only project has no conversation
  // until its first message makes one: `pendingProject` names it until then, and any other way out clears it.
  const projectsState = useProjects(visible, sidebarOpen);
  const [pendingMark, setPendingMark] = useState<{id: string; opens: number} | null>(null);
  const pendingProject = pendingMark?.opens === externalOpens ? pendingMark.id : '';
  const setPendingProject = (id: string) => setPendingMark(id ? {id, opens: externalOpens} : null);
  const activeProject: ProjectSummary | null = isMainChat ? null
    : projectsState.projects.find(project => !!project.conversationId && project.conversationId === sessionId)
      ?? (pendingProject ? projectsState.projects.find(project => project.id === pendingProject) ?? null : null);
  useEffect(() => {
    if (!pendingProject || !sessionId || isMainChat) return;
    void projectsStore().bindConversation(pendingProject, sessionId);
  }, [pendingProject, sessionId, isMainChat]);
  const projectThreads = useMemo(() => projectConversations(projectsState.projects), [projectsState.projects]);
  // The phone's other conversations of no project (followed for the sidebar's badges; they are conversations, not Tasks).
  const stripThreads = useMemo(() => taskThreads.filter(thread => !projectThreads.has(thread.id)), [taskThreads, projectThreads]);
  // TAKU follows the newest Tasks' status while it is on screen; the open sidebar follows TAKU itself, whose Taku Bot
  // it shows (R02: a TAKU turn that ended under the open sidebar kept the working badge until the sidebar was opened again).
  const mainId = sidebarOpen && !isMainChat ? mainThread?.id ?? '' : '';
  const followMain = !!mainId;
  const followedTasks = useMemo(() => {
    const ids = new Set<string>();
    if (mainId) ids.add(mainId);
    if (isMainChat) for (const thread of stripThreads.slice(0, STRIP_TASKS)) ids.add(thread.id);
    if (sidebarOpen) {
      for (const project of projectsState.projects) {
        if (project.conversationId) ids.add(project.conversationId);
        if (ids.size >= STRIP_TASKS + 16) break;
      }
    }
    return [...ids];
  }, [stripThreads, isMainChat, mainId, sidebarOpen, projectsState.projects]);
  // Following starts once the open conversation has loaded, never during its restore.
  const tasks = useTaskStatuses(followedTasks, visible && (isMainChat || sidebarOpen) && !props.loading, props.session);
  // The Task strip shows on TAKU's page and on a project's: the computers' runs (a failed read leaves them out), the
  // conversations imported from them (an older broker lists none) and, on a system with projects, the project's Tasks.
  const stripPage = isMainChat || !!activeProject;
  const remoteTasks = useRemoteTasks(stripPage && visible);
  const importedSessions = useExternalSessions(isMainChat && visible);
  const projectTasks = useProjectTasks(activeProject && !activeProject.local ? activeProject.id : null,
    visible && projectsState.supported && (isMainChat || (!!activeProject && !activeProject.local)));
  // Taku Bot in the sidebar: the main conversation working, or holding a reply the user has not read.
  // Its live status, when followed, is newer than the list's: the badge leaves "working" as the turn
  // ends, and the list read that follows (below) brings its unread reply.
  const mainBotState: TakuBotState = takuBotState({isMainChat, running: !!props.session?.running, listed: mainThread,
    live: followMain ? tasks.board.states[mainId]?.status : undefined});
  // A followed Task that stops working may have left an unread reply: the drawer needs the list's word.
  // So does TAKU followed from a Task's page, once the turn the list saw working has ended.
  const finishedTasks = followedTasks.filter(id => ['done', 'failed'].includes(tasks.board.states[id]?.status ?? '')
    && (id !== mainThread?.id || !!mainThread.working)).join(',');
  // What the event bus proposes: read while a conversation is on screen, like the Task statuses.
  const proactive = useProactiveProposals(visible && !props.loading);
  const {onOpenHistory, onStartMainAfresh} = props;
  // TAKU may start or finish a Task during its own turn, and anything may have while the chat was
  // away or on a Task's page: read the Task list again when a TAKU turn ends, when the chat returns
  // to the screen and when the user comes back to TAKU. On those events only, never on a timer:
  // every listing is a broker control request that leaves a record on the phone.
  const mainTurnRunning = isMainChat && !!props.session?.running;
  const listedOnce = useRef(false);
  useEffect(() => {
    if (!visible || mainTurnRunning) return;
    let current = true;
    // The first listing is the controller's own, at startup. Nobody waits on the later ones, so
    // they go when the conversation leaves the gateway room.
    if (listedOnce.current) void gatewayLoad.quiet().then(() => { if (current) onOpenHistory?.(); });
    listedOnce.current = true;
    return () => { current = false; };
  }, [visible, mainTurnRunning, isMainChat, onOpenHistory, finishedTasks]);
  // Requests the cards cannot answer in place are handled on the pending-requests page.
  const openRequests = (requestKey?: string) => host.navigate({pathname: '/assistant-management',
    params: {section: 'requests', ...(sessionId ? {threadId: sessionId} : {}), ...(requestKey ? {requestKey} : {})}});
  const live = useLiveTalk(props.draftSessionId, props.loading, props.onSelectThread, {requestCamera: requestCameraPermission});
  const pendingSubmission = props.pendingSubmission?.threadId === props.draftSessionId ? props.pendingSubmission : null;
  const viewKey = `${props.conversationKey ?? sessionId}/${host.viewScope}`;
  // Entering Panel editing follows the latest turn, so Taku's question and its suggestions show above
  // the composer even in a conversation whose reading position was restored (issue #52 item 5).
  const panelLaunch = props.panelTarget?.launchId ?? '';
  const workspaces = useMemo(() => props.workspaces.filter(w => w.threadId === sessionId), [props.workspaces, sessionId]);
  const blocks = props.session?.blocks || [];
  // TAKU's face in the title row: what the open turn is doing, as one of Taku Bot's expressions and a first-person line.
  const avatarMood = useAvatarMood({running: isMainChat && !!props.session?.running, blocks});
  // When viewing a Bot's conversation, track its live mood so its sidebar avatar + status line match right away.
  const activeBotMood = useAvatarMood({running: !isMainChat && !!activeProject && !!props.session?.running, blocks});
  // The one face Taku Bot shows in the title row and in the sidebar alike: the live mood on TAKU, the
  // coarse state (working, an unread reply) where TAKU's turn is only known from the list.
  const takuMood = takuFace(mainBotState, isMainChat ? avatarMood : null);
  const visibleBlocks = useMemo(() => {
    const nativeBlocks = props.session?.blocks ?? props.cachedBlocks ?? [];
    return chatPresentation(nativeBlocks, props.optimisticSubmissions);
  }, [props.session?.blocks, props.cachedBlocks, props.optimisticSubmissions]);
  // Only a window of the newest rows is mounted (see chatWindow.ts): INITIAL_WINDOW_SIZE when the
  // conversation opens at its end, or the window it had, back to its anchor row, when it reopens
  // mid-history. Older pages join as the reader nears the top. Resolved during render, so the first
  // frame of a conversation already holds only its window.
  const [windowState, setWindowState] = useState<WindowState>({viewKey: '', window: null, position: undefined, mountedAtOpen: INITIAL_WINDOW_SIZE, settle: false});
  let chatWindow = windowState;
  if (chatWindow.viewKey !== viewKey || (!chatWindow.window && visibleBlocks.length > 0)) {
    const position: ScrollPosition | undefined = chatWindow.viewKey === viewKey ? chatWindow.position
      : panelLaunch ? {mode: 'bottom'} : chatPositions.get(viewKey) ?? chatHotCut.restorePosition(viewKey) ?? undefined;
    // Rows that first arrive with a message just sent (a new conversation) follow the pinned turn instead.
    const sending = chatWindow.viewKey === viewKey && scrollState.mode === 'pinned';
    const window = visibleBlocks.length === 0 ? null : sending ? initialWindow(visibleBlocks, visibleBlocks.length)
      : windowForPosition(visibleBlocks, position);
    chatWindow = {viewKey, window, position, mountedAtOpen: Math.max(INITIAL_WINDOW_SIZE, window?.size ?? 0), settle: !!window && !sending};
    setWindowState(chatWindow);
  }
  const rows = useMemo(() => chatWindow.window ? windowedBlocks(visibleBlocks, chatWindow.window) : visibleBlocks, [visibleBlocks, chatWindow.window]);
  const olderRows = !!chatWindow.window && hasOlder(visibleBlocks, chatWindow.window);
  // Work this conversation handed to the owner's computers: each dispatch is its own card in the timeline, between the
  // messages (after the reply that dispatched it, else by time), never inside a reply, so a turn with no reply, one or
  // two still shows it once. TAKU's single chat and a project's conversation, while the computers' runs are read.
  const ownDelegations = useMemo(() => live.active || !stripPage ? []
    : conversationDelegations(remoteTasks.delegations, {sessionId, isMainChat, ...(activeProject ? {projectId: activeProject.id} : {})}),
  [live.active, stripPage, remoteTasks.delegations, sessionId, isMainChat, activeProject]);
  // Cards older than every loaded row lead the list only when nothing older can still appear: no earlier page to mount
  // and the runtime's history is whole. Otherwise they wait for their rows (All Tasks lists every run meanwhile).
  const historyComplete = !!props.session?.historyComplete;
  const placement = useMemo(() => placeDelegations(rows, ownDelegations, olderRows || !historyComplete),
    [rows, ownDelegations, olderRows, historyComplete]);
  const computerOf = useCallback((delegation: Delegation) => cardComputer(delegation, remoteTasks.roster), [remoteTasks.roster]);
  const reopenBrowsing = !panelLaunch && chatWindow.position?.mode === 'anchor';
  const hidden = chatWindow.settle;
  const loadOlder = () => {
    if (loadingOlder.current) return;
    loadingOlder.current = true;
    setWindowState(previous => previous.viewKey === viewKey && previous.window
      ? {...previous, window: extendWindow(visibleBlocks, previous.window)} : previous);
  };
  const reveal = useCallback((key: string) => {
    settling.current = null;
    setWindowState(previous => previous.viewKey === key && previous.settle ? {...previous, settle: false} : previous);
  }, []);
  /**
   * Puts the hidden list on its opening position in one step, then shows it: the newest message for
   * a conversation never left (or left at its end), else the anchor row back at its pixel offset from
   * the viewport top. Runs again on every layout until then, since rows above may still be measuring.
   */
  const trySettle = () => {
    const pending = settling.current;
    if (!pending || pending.viewKey !== viewKey) return;
    const {contentHeight, viewportHeight} = scrollMetrics.current;
    if (viewportHeight <= 0 || contentHeight <= 0) return;
    const position = pending.position;
    scrollIntent.current = createScrollIntent();
    if (position?.mode === 'anchor') {
      const anchor = rowFrames.frames.get(position.anchorId);
      if (!anchor) return;
      scroll.current?.scrollToOffset({offset: restoreOffset({anchor, anchorOffsetPx: position.anchorOffsetPx, contentHeight, viewportHeight}), animated: false});
    } else {
      // A window of short rows that does not fill the screen takes older rows first: it could not scroll to them.
      if (olderRows && contentHeight < viewportHeight) { loadOlder(); return; }
      scrollToEnd(false);
    }
    if (pending.revealing) return;
    // Shown once the native scroll has been applied: the next frames, never the one that moved.
    pending.revealing = true;
    requestAnimationFrame(() => requestAnimationFrame(() => { if (settling.current === pending) reveal(viewKey); }));
  };
  useLayoutEffect(() => { trySettleRef.current = trySettle; });
  useLayoutEffect(() => {
    if (!hidden) return;
    const pending = {viewKey, position: chatWindow.position, revealing: false};
    settling.current = pending;
    trySettleRef.current();
    // Never left hidden: an anchor row that does not lay out (or a list that never measures) shows as is.
    const timer = setTimeout(() => { if (settling.current === pending) reveal(viewKey); }, SETTLE_TIMEOUT_MS);
    return () => clearTimeout(timer);
  }, [hidden, viewKey, chatWindow.position, reveal]);
  useEffect(() => {
    if (panelLaunch) chatPositions.set(viewKey, {mode: 'bottom'});
    loadingOlder.current = false;
    scrollIntent.current = createScrollIntent();
    dispatchScroll({type: 'reset', browsing: reopenBrowsing});
    if (panelLaunch) requestAnimationFrame(() => { if (scrollStateRef.current.mode === 'following') scrollToEnd(false); });
    // reopenBrowsing is fixed once per conversation opening.
  }, [viewKey, panelLaunch, reopenBrowsing, dispatchScroll, scrollToEnd]);
  // A runtime turn error stays in the conversation's state until the next turn starts, so a
  // refresh reads it again; dismissing hides that error for that turn only. A later failure,
  // even with the same text, is a new turn and shows again (BUG-0056).
  const [dismissedError, setDismissedError] = useState('');
  const sessionError = props.session?.error || '';
  const errorKey = props.error ? '' : turnErrorKey(props.session?.id, props.session?.turnIds, sessionError);
  const error = props.error || (errorKey && errorKey === dismissedError ? '' : sessionError);
  // Refresh shares the controller's one action at a time: while one runs, it shows progress
  // instead of looking tappable and ignoring the tap.
  const refreshing = props.busy || props.loading;
  const draftReady = props.draftReady ?? true;
  // Hot cut: mirror the composer text into the native snapshot, and once the new runtime has restored a
  // conversation's draft, bring back the newest text typed before the reload (src/chat/chatHotCutKeeper.ts).
  const {draftSessionId: keptSessionId, draft: keptDraft, onDraftChange: applyKeptDraft} = props;
  useEffect(() => {
    if (!chatHotCut.enabled || !draftReady || !keptSessionId) return;
    if (chatHotCut.reconciled(keptSessionId)) { chatHotCut.draftChanged(keptSessionId, keptDraft); return; }
    const kept = chatHotCut.reconcile(keptSessionId, keptDraft);
    if (kept !== null) applyKeptDraft(kept);
  }, [draftReady, keptSessionId, keptDraft, applyKeptDraft]);
  // Live-OS state cells: composer focus and caret, pending attachment refs (src/state/useChatStateCells.ts).
  const focusMemory = useComposerFocusMemory(keptSessionId, draftReady, keptDraft, input, keyboardVisible);
  useAttachmentMemory(keptSessionId, props.attachments);
  // A runtime turn error is summarized and capped, its full text behind Show details; app errors
  // (props.error) are already localized and shown in full (BUG-0055).
  const banner = !error ? null : props.error ? {summary: props.error, detail: ''} : turnError(error, language === 'zh');
  const [errorExpanded, setErrorExpanded] = useState(false);
  const [errorHeight, setErrorHeight] = useState(0);
  const [previousError, setPreviousError] = useState(error);
  // Reset before rendering a different error, without an effect-driven second commit.
  if (previousError !== error) {
    setPreviousError(error);
    setErrorExpanded(false);
  }
  const taskFailure = props.session?.taskFailure;
  // No thread is open: a fresh device, or TAKU started afresh. Its first message creates the thread.
  const newConversation = props.session?.knownEmpty || (!props.session && !props.loading && !error && !props.draftSessionId);
  // The 2-1 greeting opens the conversation, unless it is still loading or its history is unknown.
  // Issue #32 C2: the greeting is the empty state of a new conversation, not a line above messages.
  const greeting = visibleBlocks.length === 0 && !!newConversation && !props.panelTarget;
  // The Task row belongs to TAKU's own page only. Tasks have no cards in the conversation: one at work
  // (or waiting on the user) is a capsule in the row, a finished one is in the drawer's list.
  const onMainPage = isMainChat && !live.active;
  // The Tasks of the conversation on screen, in the compact row under the title: TAKU's own (the computers' runs,
  // imported conversations, delegated work of no project) or the open project's. No Task, no row.
  const stripClock = useClock(visible, undefined, 60_000);
  // iMessage-style time: a quiet line above the first message, a new day, or a 5-minute gap; each message's own minute
  // shows only while the list is slid left. Both wrap rows from outside, so Message and its parts stay as they are.
  // "Today" and "Yesterday" follow the screen's minute clock, so they turn over at midnight.
  const rowTiming = useMemo(() => {
    const times = rowTimes(rows, stripClock);
    return {now: stripClock, separators: timeSeparators(rows, stripClock), times: new Map(rows.map((row, index) => [row.id, times[index]]))};
  }, [rows, stripClock]);
  const timeReveal = useTimeReveal();
  // Every Task of the page (the All Tasks sheet, newest first) and the open ones among them (the strip).
  const allTaskList: StripTask[] = (() => {
    if (live.active || !stripPage) return [];
    const now = stripClock;
    // Each page shows its own conversation's work only (model/projects ownedByScope): `remoteTasks.delegations` is the
    // device-wide feed, every Bot's runs and Single Chat's alike, so it is never shown unfiltered.
    if (!isMainChat) return activeProject && !activeProject.local
      ? stripTasks({project: projectTasks, delegations: remoteTasks.delegations, roster: remoteTasks.roster,
        owner: {kind: 'bot', projectId: activeProject.id, threadId: activeProject.conversationId || sessionId}}, now, 'all') : [];
    // Dispatched work only (model/projects isDispatchedTask): the phone's own conversations, and the turns of the one on
    // screen, are conversations, not Tasks, so a plain message ("现在怎么样了？") never becomes a capsule.
    const imported = pendingSessions(importedSessions.sessions, remoteTasks.delegations, importedSessions.adoptedHere);
    return stripTasks({...(projectsState.supported ? {project: projectTasks} : {}), delegations: remoteTasks.delegations, imported,
      roster: remoteTasks.roster, owner: {kind: 'main', threadId: sessionId || resolvedPrimaryId}}, now, 'all');
  })();
  // The strip shows open work only (running, queued, waiting on the owner); finished Tasks are in the All Tasks sheet.
  const stripList: StripTask[] = activeStripTasks(allTaskList).slice(0, STRIP_LIMIT);
  const stripShown = !bareChrome && stripList.length > 0;
  // A capsule pulls the Task's run up from the bottom; the conversation stays. The sheet belongs to the conversation it
  // was opened in, and its live status replaces the capsule's once read.
  const [openRun, setOpenRun] = useState<{task: StripTask; threadId: string} | null>(null);
  const runTask = openRun?.threadId === props.draftSessionId ? openRun.task : null;
  const run = useTaskRun(runTask, language);
  const sheetTask = runTask ? {...(allTaskList.find(task => task.id === runTask.id) ?? runTask), status: run.snapshot.status} : null;
  const closeRun = useCallback(() => setOpenRun(null), [setOpenRun]);
  const openDelegation = (delegation: Delegation) => {
    Keyboard.dismiss();
    setOpenRun({task: {...stripFromDelegation(delegation, remoteTasks.roster), prompt: delegation.prompt ?? ''}, threadId: props.draftSessionId});
  };
  // Back (edge swipe, Back key): registered before overlay listeners whenever the chat is focused,
  // so overlays always close first while sub-pages pushed onto the Stack keep their own Back handling.
  const chatBack = useRef<ChatBackControls>({listOpen: false, openList: () => {}, leave: () => {}});
  useEffect(() => {
    if (!isFocused) return;
    const back = addChatBack(BackHandler, () => chatBack.current);
    return () => back.remove();
  }, [isFocused]);
  useEffect(() => {
    if (!isFocused || !runTask) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { closeRun(); return true; });
    return () => back.remove();
  }, [isFocused, runTask, closeRun]);
  // The title row's trailing button: on Single Chat it pulls up every Task of the page; on a Bot's page it is an `ⓘ`
  // button that opens that Bot's settings sheet (which also embeds its All Tasks). A task row opens its run sheet over
  // either sheet, and Back closes the run sheet first before returning to the sheet underneath.
  const tasksButton = stripPage && !live.active;
  const isBotPage = !isMainChat && !!activeProject;
  const [allTasksFor, setAllTasksFor] = useState<string | null>(restoredPanels.allTasks);
  const allTasksOpen = tasksButton && !isBotPage && allTasksFor === props.draftSessionId;
  const closeAllTasks = useCallback(() => setAllTasksFor(null), []);
  useEffect(() => {
    if (!isFocused || !allTasksOpen) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { closeAllTasks(); return true; });
    return () => back.remove();
  }, [isFocused, allTasksOpen, closeAllTasks]);
  const [botSettingsFor, setBotSettingsFor] = useState<string | null>(restoredPanels.botSettings);
  const botSettingsOpen = tasksButton && isBotPage && botSettingsFor === props.draftSessionId;
  const closeBotSettings = useCallback(() => setBotSettingsFor(null), []);
  useEffect(() => {
    if (!isFocused || !botSettingsOpen) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { closeBotSettings(); return true; });
    return () => back.remove();
  }, [isFocused, botSettingsOpen, closeBotSettings]);
  usePanelMemory(host.viewScope, sidebarOpen, allTasksOpen ? allTasksFor : null, botSettingsOpen ? botSettingsFor : null);
  // Proposals show on the page of the conversation they would wake; TAKU's own page gathers them all.
  const proposals = useMemo(() => live.active ? [] : proposalsFor(proactive.board.views, {threadId: sessionId, main: isMainChat}),
    [live.active, proactive.board.views, sessionId, isMainChat]);
  // Their times ("Starts in 12 min", a fold's end) follow the clock while any is shown.
  const [proposalClock, setProposalClock] = useState(() => Date.now());
  const showsProposals = proposals.length > 0;
  useEffect(() => {
    if (!showsProposals) return;
    const timer = setInterval(() => setProposalClock(Date.now()), 30_000);
    return () => clearInterval(timer);
  }, [showsProposals]);
  // A quick start opens the composer with a line the user finishes; nothing is sent for them.
  const startWith = (prompt: string) => {
    props.onDraftChange(prompt);
    setInsertedCaret({threadId: props.draftSessionId, text: prompt, caret: prompt.length});
    input.current?.focus();
  };
  // Where the conversation starts: under the title row, and under the Task row when it shows.
  const contentTop = headerBottom + (stripShown ? TOP_STRIP_HEIGHT : 0);
  // TAKU's words speak the conversation's language, before the phone's: the full sentence in the sidebar, a word or
  // two beside its face in the title row (TakuHeaderFace), which takes no row of its own.
  const bubbleLanguage = avatarLanguage(blocks, language);
  const takuLine = avatarLineText(takuMood, bubbleLanguage);
  // The conversation starts under the banner at whatever height it has, never beneath it.
  const listTopPadding = contentTop + (banner ? Math.max(errorHeight, 56) : 0);
  // Never a zone of no length (src/chat/chatEdgeZones.ts): the bare −1 chat's was, and blanked its list on Android.
  const edgeZones = chatEdgeZones({contentTop, stripShown, bareChrome, insetTop: insets.top, composerTop, hostBottom: hostHeight - space.bottom});
  // The Task row or error banner appearing moves the conversation by its height, as older rows
  // joining the window do: the list's maintainVisibleContentPosition moves with it, so the line under
  // the reader's eyes stays put. (Following re-applies the end.)
  // The title row names where the user is: TAKU, or the open Task ("New task" until the runtime names it, side task 1725:5703).
  const pageTitle = live.active ? ct('liveTalk') : isMainChat ? chatTitle : activeProject ? activeProject.name
    : props.session?.title || props.threads.find(thread => thread.id === props.draftSessionId)?.title || ct('newTask');
  const composerHint = ct(isMainChat ? 'messageTaku' : 'replyInTask');
  const onScroll = (event: NativeSyntheticEvent<NativeScrollEvent>) => {
    const {contentOffset, contentSize, layoutMeasurement} = event.nativeEvent;
    scrollMetrics.current = {contentHeight: contentSize.height, viewportHeight: layoutMeasurement.height, offsetY: contentOffset.y};
    const dist = distanceFromBottom(contentSize.height, layoutMeasurement.height, contentOffset.y);
    dispatchScroll({type: 'scrolled', distance: dist, byUser: scrollIntent.current.byUser, spacerActive: false});
    // While hidden the list moves to where it was left; that is not a new place to remember.
    if (settling.current) return;
    const position = capturePosition({rows, frames: rowFrames.frames, offsetY: contentOffset.y, distanceFromBottom: dist, windowStartId: rows[0]?.id ?? ''});
    if (position) { chatPositions.set(viewKey, position); chatHotCut.rememberPosition(viewKey, position); }
    if (shouldLoadOlder({offsetY: contentOffset.y, viewportHeight: layoutMeasurement.height, hasOlder: olderRows, loading: loadingOlder.current})) loadOlder();
  };
  /** Scroll end: the reading position goes to the hot-cut snapshot now, not on the next throttle tick. */
  const keepPosition = () => {
    const position = chatPositions.get(viewKey);
    if (position) chatHotCut.rememberPosition(viewKey, position, true);
  };
  const sendAndFollow = () => {
    // Dismiss the keyboard and keep the newest turn comfortably above the composer with no giant bottom spacer.
    scrollIntent.current = createScrollIntent();
    chatPositions.set(viewKey, {mode: 'bottom'});
    Keyboard.dismiss();
    dispatchScroll({type: 'tappedToBottom'});
    props.onSend();
  };
  const scrollToLatest = () => {
    scrollIntent.current = createScrollIntent();
    chatPositions.set(viewKey, {mode: 'bottom'});
    dispatchScroll({type: 'tappedToBottom'});
  };
  const openSidebar = () => {
    live.stop();
    cancelDictation();
    stopReading();
    props.onOpenHistory?.();
    Keyboard.dismiss();
    setReplyMenu(null);
    setLayer({kind: 'sidebar', opens: externalOpens});
    Animated.timing(drawer, {toValue: 1, duration: chatMotion.drawerMs, easing: Easing.bezier(...chatMotion.drawerEase), useNativeDriver: true}).start();
  };
  const closeSidebar = () => slideSidebarOut(drawer, () => setLayer(null));
  const selectMainChat = () => {
    live.stop();
    if (props.onSelectMainChat) props.onSelectMainChat();
    else if (mainThread) props.onSelectThread(mainThread.id);
  };
  // BUG-0062: a Task opened from TAKU's own page (its pinned capsule) leads back to TAKU from
  // its title row; one opened from the Task list, or from outside the chat (island, Feed, a Panel),
  // keeps the menu, one tap back to that list. The mark names the Task and the outside open it
  // came after, so any other way in clears it.
  const [openedFromTaku, setOpenedFromTaku] = useState<{id: string; opens: number} | null>(null);
  const selectTaskThread = (id: string, fromTaku = false) => {
    live.stop();
    setOpenedFromTaku(fromTaku ? {id, opens: externalOpens} : null);
    props.onSelectThread(id);
  };
  // Outbound cross-session messages dispatched during an assistant turn: paperplane sheet + jump-and-highlight.
  const [outboundSheet, setOutboundSheet] = useState<{threadId: string; dispatches: readonly OutboundDispatch[]} | null>(null);
  const outboundSheetOpen = outboundSheet !== null && outboundSheet.threadId === props.draftSessionId;
  const closeOutboundSheet = useCallback(() => setOutboundSheet(null), []);
  useEffect(() => {
    if (!isFocused || !outboundSheetOpen) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { closeOutboundSheet(); return true; });
    return () => back.remove();
  }, [isFocused, outboundSheetOpen, closeOutboundSheet]);
  const [pendingJump, setPendingJump] = useState<{conversationId: string; dispatch: OutboundDispatch; requestedAt: number} | null>(null);
  const [highlightedBlockId, setHighlightedBlockId] = useState<string | null>(null);
  const jumpScrollTargetRef = useRef<number | null>(null);
  const outboundByBlock = useMemo(() => {
    const map = new Map<string, readonly OutboundDispatch[]>();
    for (const block of rows) {
      if (block.role !== 'assistant' || !block.activity.length) continue;
      const found = extractOutboundDispatches(block.activity, {
        currentConversationId: sessionId || undefined,
        currentProjectId: activeProject?.id || undefined,
        projects: projectsState.projects,
        threads: props.threads,
        sentAtMs: block.completedAtMs || block.startedAtMs,
      });
      if (found.length > 0) map.set(block.id, found);
    }
    return map;
  }, [rows, sessionId, activeProject?.id, projectsState.projects, props.threads]);
  const openOutboundDispatches = useCallback((dispatches: readonly OutboundDispatch[]) => {
    Keyboard.dismiss();
    setOutboundSheet({threadId: props.draftSessionId, dispatches});
  }, [props.draftSessionId]);
  const handleSelectOutboundDispatch = (dispatch: OutboundDispatch) => {
    setOutboundSheet(null);
    setPendingJump({conversationId: dispatch.targetConversationId, dispatch, requestedAt: Date.now()});
    if (dispatch.targetConversationId && dispatch.targetConversationId !== sessionId) {
      setPendingProject('');
      selectTaskThread(dispatch.targetConversationId, isMainChat);
    }
  };
  useEffect(() => {
    if (!pendingJump) return;
    const expireTimer = setTimeout(() => {
      setPendingJump(current => current === pendingJump ? null : current);
    }, 5000);
    return () => clearTimeout(expireTimer);
  }, [pendingJump]);
  const loadOlderRef = useRef(loadOlder);
  useLayoutEffect(() => { loadOlderRef.current = loadOlder; });
  useEffect(() => {
    if (!pendingJump || hidden) return;
    if (sessionId !== pendingJump.conversationId) return;
    const match = findTargetMessage(visibleBlocks, pendingJump.dispatch);
    if (!match) return;
    const rowIndex = rows.findIndex(item => item.id === match.blockId);
    if (rowIndex < 0) {
      if (olderRows) {
        const frame = requestAnimationFrame(() => loadOlderRef.current());
        return () => cancelAnimationFrame(frame);
      }
      return;
    }
    jumpScrollTargetRef.current = rowIndex;
    dispatchScroll({type: 'reset', browsing: true});
    const frame = requestAnimationFrame(() => {
      try {
        scroll.current?.scrollToIndex({index: rowIndex, viewPosition: 0.35, animated: true});
      } catch { /* Handled by onScrollToIndexFailed */ }
      setHighlightedBlockId(match.blockId);
      setPendingJump(null);
    });
    return () => cancelAnimationFrame(frame);
  }, [pendingJump, hidden, sessionId, visibleBlocks, rows, olderRows, dispatchScroll]);
  useEffect(() => {
    if (!highlightedBlockId) return;
    const timer = setTimeout(() => {
      setHighlightedBlockId(current => current === highlightedBlockId ? null : current);
      jumpScrollTargetRef.current = null;
    }, 1850);
    return () => clearTimeout(timer);
  }, [highlightedBlockId]);
  const backToTaku = !isMainChat && !!props.draftSessionId && openedFromTaku?.id === props.draftSessionId
    && openedFromTaku.opens === externalOpens;
  const createIndependentTask = () => {
    live.stop();
    (props.onCreateTaskThread ?? props.onCreateThread)();
  };
  const running = props.session?.running;
  const hasDraft = !!props.draft.trim() || props.attachments.length > 0;
  // The "+" menu (1-1) belongs to the conversation it was opened in.
  const [attachMenu, setAttachMenu] = useState<string | null>(null);
  // Where the open "+" card sits, so the conversation behind it frosts (Figma GLASS) instead of reading through.
  const [attachFrame, setAttachFrame] = useState<{x: number; y: number; width: number; height: number} | null>(null);
  const attachOpen = attachMenu === props.draftSessionId;
  const [inputFocused, setInputFocused] = useState(false);
  const [caretAt, setCaretAt] = useState<{threadId: string; caret: number} | null>(null);
  // A mention the user dismissed with Back stays closed until its `@` changes.
  const [dismissedMention, setDismissedMention] = useState<string | null>(null);
  // Only a send in flight or a queued task holds the send button back.
  const sendHeld = props.busy || props.loading || !!props.session?.queued;
  const [insertedCaret, setInsertedCaret] = useState<{threadId: string; text: string; caret: number} | null>(null);
  const selection = useRef<{threadId: string; range: DraftSelection} | null>(null);
  const voiceOwner = useRef<string | null>(null);
  const setVoiceOwner = useCallback((owner: string | null) => { voiceOwner.current = owner; }, []);
  const voiceEnabled = !props.loading && !layer;
  const {draftSessionId, draftRevision, draft} = props;
  const draftNow = useRef({threadId: draftSessionId, revision: draftRevision, text: draft});
  useEffect(() => { draftNow.current = {threadId: draftSessionId, revision: draftRevision, text: draft}; }, [draftSessionId, draftRevision, draft]);
  const onVoiceFailure = (reason: DictationFailure) => {
    if (reason === 'falKeyMissing') { promptFalKey(ct, 'voiceFalKeyMissing'); return; }
    const key = {disabled: 'voiceDisabled', busy: 'voiceBusy', unavailable: 'voiceUnavailable', draftChanged: 'dictationDraftChanged', draftFull: 'dictationDraftFull'} as const;
    if (Platform.OS === 'android') ToastAndroid.show(ct(key[reason]), ToastAndroid.SHORT);
  };
  const dictation = useDictation(props.draftSessionId, voiceOwner, () => {
    const {threadId, revision, text} = draftNow.current;
    if (!voiceEnabled || props.busy || live.active || revision === null) return null;
    const range = selection.current?.threadId === threadId ? selection.current.range : {start: text.length, end: text.length};
    return heard => {
      const current = draftNow.current;
      if (current.threadId !== threadId) return;
      if (current.revision !== revision || current.text !== text) { onVoiceFailure('draftChanged'); return; }
      const inserted = insertDictation(text, range, heard);
      if (inserted.text.length > 16_000) { onVoiceFailure('draftFull'); return; }
      void props.onDictationDraftChange(inserted.text, {threadId, revision, text}).then(applied => {
        if (draftNow.current.threadId !== threadId) return;
        if (applied) setInsertedCaret({threadId, ...inserted});
        else onVoiceFailure('draftChanged');
      }).catch(() => onVoiceFailure('draftChanged'));
    };
  }, onVoiceFailure);
  const dictating = dictation.phase !== 'idle';
  const {cancel: cancelDictation} = dictation;
  useVoiceChatFocus(props.draftSessionId, !layer && isFocused, setVoiceOwner, cancelDictation);
  const speech = useReplySpeechState();
  const speaking = speech?.threadId === props.draftSessionId && speech.phase !== 'failed' ? speech : null;
  useEffect(() => {
    if (speech?.threadId === props.draftSessionId && speech.phase === 'failed' && Platform.OS === 'android')
      ToastAndroid.show(chatText(language)('replySpeechUnavailable'), ToastAndroid.SHORT);
  }, [speech, props.draftSessionId, language]);
  const stopReading = () => { if (speaking) void stopReplySpeech(speaking.threadId, speaking.replyId).catch(() => {}); };
  const voice = live.active ? live.state : null;
  const liveLevel = voice?.capturing ? voice.levels.at(-1) ?? 0 : 0;
  const liveFalKeyMissing = voice?.setup === 'fal';
  const liveGeminiKeyMissing = voice?.setup === 'gemini';
  const liveStatus = liveFalKeyMissing ? 'liveFalKeyMissing'
    : liveGeminiKeyMissing ? 'liveGeminiKeyMissing'
    : voice?.lifecycle === 'connecting' ? 'liveConnecting'
    : voice?.lifecycle === 'disconnected' ? 'liveDisconnected'
    : voice?.lifecycle === 'failed' ? 'liveFailed'
    : voice?.muted ? 'liveMicPaused' : voice?.playback.state === 'speaking' ? 'liveSpeaking'
    : voice?.capturing ? 'listening' : 'liveReady';
  const liveDisconnected = voice?.lifecycle === 'disconnected' || voice?.lifecycle === 'failed';
  const openAudioSettings = () => host.navigate(AUDIO_SETTINGS_ROUTE);
  const beginLiveTalk = () => { void live.start().catch(error => onVoiceFailure(failureOf(error?.code))); };
  // The call button opens a video call: the back camera first, flip / screen / voice only in the sheet.
  const beginLiveCall = () => { void live.start(DEFAULT_CALL_VISION).catch(error => onVoiceFailure(failureOf(error?.code))); };
  // Live Talk learns of a missing key only after it tried to connect: prompt once per failed attempt.
  const falPrompted = useRef<string | null>(null);
  const falAttempt = liveFalKeyMissing && voice ? `${voice.sessionId}:${voice.generation}` : null;
  // Live Talk is one call per app: only the chat that owns the window prompts, never a second copy on the -1 page.
  useEffect(() => {
    if (!ownsWindow || !falAttempt || falPrompted.current === falAttempt) return;
    falPrompted.current = falAttempt;
    promptFalKey(chatText(language), 'liveFalKeyMissing');
  }, [ownsWindow, falAttempt, language]);
  const geminiPrompted = useRef<string | null>(null);
  const geminiAttempt = liveGeminiKeyMissing && voice ? `${voice.sessionId}:${voice.generation}` : null;
  useEffect(() => {
    if (!ownsWindow || !geminiAttempt || geminiPrompted.current === geminiAttempt) return;
    geminiPrompted.current = geminiAttempt;
    promptGeminiLiveKey(chatText(language), () => {
      void openVoiceSettings().catch(() => {
        if (Platform.OS === 'android') ToastAndroid.show(chatText(language)('voiceUnavailable'), ToastAndroid.SHORT);
      });
    });
  }, [ownsWindow, geminiAttempt, language]);
  const caret = insertedCaret?.threadId === props.draftSessionId && insertedCaret.text === props.draft ? insertedCaret.caret : null;
  // Figma 1-2: an `@` at a word start in the focused composer opens the plugin suggestions.
  const caretNow = caretAt?.threadId === props.draftSessionId ? Math.min(caretAt.caret, props.draft.length) : props.draft.length;
  const typedMention = inputFocused && !dictating && !voice && !props.loading && !props.busy ? mentionAt(props.draft, caretNow) : null;
  const mentionKey = typedMention ? `${props.draftSessionId}/${typedMention.start}` : null;
  const mention = typedMention && mentionKey !== dismissedMention ? typedMention : null;
  const placeCaret = (text: string, at: number) => {
    setInsertedCaret({threadId: props.draftSessionId, text, caret: at});
    setCaretAt({threadId: props.draftSessionId, caret: at});
  };
  // Picking a plugin replaces the typed `@query` with the plugin's chip (Figma 1-3).
  const pickPlugin = (pluginId: string) => {
    if (mention) {
      const next = removeMention(props.draft, mention);
      props.onDraftChange(next.text);
      placeCaret(next.text, next.caret);
    }
    props.onAddPlugin(pluginId);
    // Picking keeps the user writing: the composer stays focused with its keyboard (issue #52 item 2).
    input.current?.focus();
  };
  const chooseAttachment = (choice: AttachChoice) => {
    setAttachMenu(null);
    // Pickers open in place in both hosts (src/chat/chatHost.ts attachmentPicker); never via the app.
    const action = attachmentAction(host, choice);
    if (action === 'openConversation') { host.openConversation(); return; }
    if (action === 'pick' && choice !== 'plugins') { props.onPickAttachment(choice); return; }
    // Plugins types the `@` itself, so the suggestions open where the user was writing.
    const next = insertMentionTrigger(props.draft, caretNow);
    props.onDraftChange(next.text);
    placeCaret(next.text, next.caret);
    setDismissedMention(null);
    input.current?.focus();
  };
  useEffect(() => {
    if (!isFocused || !dictating) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { cancelDictation(); return true; });
    return () => back.remove();
  }, [isFocused, dictating, cancelDictation]);
  useEffect(() => {
    if (!isFocused || !live.active) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { live.stop(); return true; });
    return () => back.remove();
  }, [isFocused, live]);
  useEffect(() => {
    if (!isFocused || (!attachMenu && !mentionKey)) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => {
      if (attachMenu) setAttachMenu(null);
      else if (mentionKey && mentionKey !== dismissedMention) setDismissedMention(mentionKey);
      else return false;
      return true;
    });
    return () => back.remove();
  }, [isFocused, attachMenu, mentionKey, dismissedMention]);
  const [replyMenu, setReplyMenu] = useState<ReplyMenuTarget | null>(null);
  // Long press on a message or a reply (a generated card among them): Quote / Copy / Select.
  const openItemMenu = (item: Omit<ReplyMenuTarget, 'x' | 'y' | 'width' | 'height' | 'threadId'>, view: ViewHandle) => {
    void Haptics.performAndroidHapticsAsync(Haptics.AndroidHaptics.Long_Press).catch(() => {});
    view.measureInWindow((x, y, width, height) => setReplyMenu({...item, threadId: props.draftSessionId, x, y, width, height}));
  };
  const openReplyMenu = (block: ChatMessageBlock, view: ViewHandle) => {
    if (block.role === 'user') { openItemMenu({id: block.id, text: block.text, kind: 'message'}, view); return; }
    const card = block.parts.find(part => part.card && !part.superseded)?.card;
    // Pin to Panels: a panel reply's card that is not pinned yet (cardPanelActions), offered only here.
    const id = card && sessionId ? cardId(sessionId, presentationRequest(card).key) : '';
    const pinnable = id ? cardPanelActions(id)?.pinned === false : false;
    openItemMenu({id: block.id, text: block.text, kind: card ? 'card' : 'reply', ...(pinnable ? {pinCardId: id} : {})}, view);
  };
  const pinToPanels = (id: string) => {
    void pinCardToPanels(id).then(() => { if (Platform.OS === 'android') ToastAndroid.show(ct('pinned'), ToastAndroid.SHORT); },
      () => { if (Platform.OS === 'android') ToastAndroid.show(ct('panelActionFailed'), ToastAndroid.SHORT); });
  };
  const quoteItem = (target: ReplyMenuTarget) => {
    // Quote ids are the item's own id in the runtime's id alphabet.
    const id = target.id.replace(/[^A-Za-z0-9_.:/@-]/g, '_').slice(0, 200) || 'item';
    props.onQuote?.({id, kind: target.kind, text: target.text, ...(target.title ? {title: target.title} : {})});
    requestAnimationFrame(() => input.current?.focus());
  };
  const closeReplyMenu = useCallback(() => setReplyMenu(null), []);
  useLayoutEffect(() => { chatBack.current = {listOpen: Boolean(layer), openList: openSidebar, leave: props.onClose}; });
  // Figma 1-2 / 1-3: with an `@` open or a plugin attached, the composer stacks its entry row over its actions.
  const panelTarget = props.panelTarget ?? null;
  const panelTitle = usePanelTitle(panelTarget?.panelId);
  const composerExpanded = !dictating && (!!mention || props.plugins.length > 0 || !!panelTarget || !!props.quote);
  // A message that wraps stacks the composer too (Figma 1-5 1754:2606): its text full width on top,
  // the actions below, one 32 dp rounded rectangle growing upward over the conversation.
  const composerStacked = composerExpanded || (stackedAt !== null && !dictating && props.draft.trim() !== '');
  // The composer is glass as well: the messages it covers show only blurred under it (1-5), as under
  // the "+" menu, which takes the backdrop while it is open.
  const composerGlass = stackFrame && composerFrame ? {x: stackFrame.x + composerFrame.x, y: stackFrame.y + composerFrame.y,
    width: composerFrame.width, height: composerFrame.height, radius: !composerStacked && multilineComposer ? 24 : 32, sigma: chatBlur.glassSigma} : null;
  // A suggestion starts the request in the composer; the user still sends it.
  const suggestEdit = (text: string) => {
    props.onDraftChange(text);
    placeCaret(text, text.length);
    input.current?.focus();
  };
  const plusButton = <Pressable testID="composer-tools" accessibilityRole="button" accessibilityLabel={ct('attachMenu')}
    accessibilityState={{expanded: attachMenu === props.draftSessionId, disabled: props.busy || props.loading}}
    disabled={props.busy || props.loading} onPress={() => setAttachMenu(attachMenu === props.draftSessionId ? null : props.draftSessionId)}
    style={({pressed}) => [styles.composerAction, pressed && styles.pressed]}>
    <ChromeIcon name="plus" size={18}/>
  </Pressable>;
  const messageInput = <TextInput key={props.draftSessionId} ref={input} testID="message-input" accessibilityLabel={running ? t('addRequirement') : composerHint}
    placeholder={props.plugins.length ? '' : running ? t('addRequirement') : composerHint}
    placeholderTextColor={chatColors.placeholder} value={props.draft} onChangeText={props.onDraftChange} multiline textAlignVertical={multilineComposer || composerStacked ? 'top' : 'center'}
    selection={caret === null ? undefined : {start: caret, end: caret}}
    onSelectionChange={event => {
      const range = event.nativeEvent.selection;
      selection.current = {threadId: props.draftSessionId, range};
      focusMemory.selection(range.start, range.end);
      setCaretAt({threadId: props.draftSessionId, caret: range.end});
      if (caret !== null && range.start === caret && range.end === caret) setInsertedCaret(null);
    }}
    // Backspace at the very start of the entry removes the last attached plugin, as with a chip.
    onKeyPress={event => {
      const range = selection.current?.threadId === props.draftSessionId ? selection.current.range : null;
      const last = props.plugins.at(-1);
      if (event.nativeEvent.key === 'Backspace' && last && range?.start === 0 && range.end === 0) props.onRemovePlugin(last.id);
    }}
    editable={!props.loading && !props.busy && draftReady} onFocus={() => { setInputFocused(true); focusMemory.focus(true); if (!hostIme) void showKeyboard().catch(() => {}); }}
    onBlur={() => { setInputFocused(false); focusMemory.focus(false); }}
    onContentSizeChange={event => {
      const height = Math.max(40, Math.min(144, Math.ceil(event.nativeEvent.contentSize.height)));
      setComposerHeight(height);
      const wraps = props.draft.includes('\n') || height > oneLineHeight;
      // Stack when the pill's line wraps; go back once the text is gone or would fit the pill again
      // (the stacked line is about 1.4 times the pill's, so the text must lose more than that).
      setStackedAt(at => at === null ? (wraps && !composerExpanded ? props.draft.length : null)
        : !props.draft.trim() || !wraps && props.draft.length < at * 0.7 ? null : at);
    }}
    style={[chatType.bodyLg(language === 'zh' || containsChinese(props.draft)), styles.input, composerStacked && styles.inputExpanded,
      {height: Math.min(composerHeight, composerMaximum)}]} maxLength={16000}/>;
  const trailingActions = <>
    {(running || props.session?.queued) && <Pressable testID="stop-turn" accessibilityRole="button" accessibilityLabel={t(props.session?.queued ? 'cancelQueued' : 'stop')}
      accessibilityState={{disabled: props.busy}} disabled={props.busy} onPress={props.onStop}
      style={({pressed}) => [styles.composerAction, styles.stop, props.busy && styles.sendDisabled, pressed && styles.stopPressed]}><View style={styles.stopGlyph}/></Pressable>}
    {speaking && <Pressable testID="stop-reply-speech" accessibilityRole="button" accessibilityLabel={ct('replySpeechStop')}
      onPress={stopReading} style={({pressed}) => [styles.composerAction, styles.stop, pressed && styles.stopPressed]}><View style={styles.stopGlyph}/></Pressable>}
    <Pressable testID="voice-input" accessibilityRole="button" accessibilityLabel={ct('voice')} accessibilityHint={ct('voiceSettingsHint')}
      accessibilityState={{disabled: sendHeld || props.draftRevision === null || !voiceEnabled}} disabled={sendHeld || props.draftRevision === null || !voiceEnabled}
      onLongPress={openAudioSettings}
      // Dictation needs the conversation Activity's voice focus; elsewhere the mic opens the conversation.
      onPress={host.activityFeatures ? dictation.start : host.openConversation} style={({pressed}) => [styles.composerAction, pressed && styles.pressed]}><ChromeIcon name="mic" size={18}/></Pressable>
    {hasDraft && <Pressable testID="send-message" accessibilityRole="button" accessibilityLabel={t('send')} accessibilityState={{busy: props.busy}}
      onPress={() => { if (!sendHeld) sendAndFollow(); }} style={({pressed}) => [styles.composerAction, styles.send, pressed && {opacity: 0.8}]}>
      {/* Figma 1-3 send (node 1:3663): #1B1B1B arrow on Main/Brand (issue #32 C3). */}
      {props.busy ? <ActivityIndicator size="small" color={homeColors.icon}/> : <ChatIcon name="arrowUp" color={homeColors.icon} size={18}/>}
    </Pressable>}
    {!hasDraft && <Pressable testID="live-talk-start" accessibilityRole="button" accessibilityLabel={ct('liveTalk')}
      disabled={!voiceEnabled} onPress={() => {
        Keyboard.dismiss();
        if (!host.activityFeatures) { host.openConversation(); return; }
        beginLiveCall();
      }} style={styles.composerAction}><PhoneHandsetIcon size={18}/></Pressable>}
  </>;
  const documentPreviewRef = useRef<DocumentPreviewContextValue | null>(null);
  const loadMainArtifacts = useCallback(async () => {
    const request = buildMainArtifactsRequest(sessionId, resolvedPrimaryId);
    if (!request) return [];
    const result = await listArtifacts(request);
    return result.artifacts;
  }, [sessionId, resolvedPrimaryId]);
  const activeProjectId = activeProject?.id;
  const activeProjectConversationId = activeProject?.conversationId;
  const artifactConversationId = activeProjectId
    ? (sessionId || activeProjectConversationId || undefined)
    : (sessionId || resolvedPrimaryId || undefined);
  const artifactScopeKey = buildArtifactScopeKey({
    projectId: activeProjectId,
    conversationId: artifactConversationId,
  });
  const loadBotArtifacts = useCallback(async () => {
    if (!activeProjectId) return [];
    const result = await listArtifacts({projectId: activeProjectId});
    if (result.artifacts.length > 0 || !activeProjectConversationId) return result.artifacts;
    const fallback = await listArtifacts({conversationId: activeProjectConversationId});
    return fallback.artifacts;
  }, [activeProjectId, activeProjectConversationId]);
  const [scopedArtifacts, setScopedArtifacts] = useState<{key: string; rows: readonly ArtifactSummary[]}>({key: '', rows: []});
  const conversationArtifacts = selectScopedArtifacts(scopedArtifacts, artifactScopeKey);
  const lastBlock = blocks[blocks.length - 1];
  const artifactRefreshKey = `${artifactScopeKey}|${blocks.length}|${lastBlock?.id || ''}|${lastBlock?.status || ''}|${running ? '1' : '0'}`;
  useEffect(() => {
    if (!artifactScopeKey) return;
    let cancelled = false;
    const scopeKey = artifactScopeKey;
    const loader = activeProjectId ? loadBotArtifacts : loadMainArtifacts;
    void loader()
      .then(items => { if (!cancelled) setScopedArtifacts({key: scopeKey, rows: items}); })
      .catch(() => {});
    return () => { cancelled = true; };
  }, [activeProjectId, artifactScopeKey, loadBotArtifacts, loadMainArtifacts, artifactRefreshKey]);
  const openInfoArtifact = useCallback((artifact: Parameters<DocumentPreviewContextValue['openArtifact']>[0]) => {
    documentPreviewRef.current?.openArtifact(artifact);
  }, []);
  const hasFooter = Boolean(
    props.workspaceError || workspaces.length || proposals.length || props.session?.questions.length ||
    props.session?.nativeOnlyRequests || taskFailure || props.recovery.length ||
    (panelTarget && !running && !props.session?.queued && !pendingSubmission) || pendingSubmission,
  );
  return <DocumentPreviewProvider language={language} defaultNodeId={activeProject?.defaultNodeId} defaultCwd={activeProject?.defaultCwd} defaultPaths={activeProject?.paths} controllerRef={documentPreviewRef}>
    <KeyboardAvoidingView style={styles.flex} behavior="padding" enabled={!nativeIme && keyboardVisible}
    onLayout={event => {if (nativeIme) setMeasuredHostHeight(event.nativeEvent.layout.height);}}>
    {ownsWindow && <StatusBar style={getChatAppearance() === 'dark' ? 'light' : 'dark'}/>}
    <View style={[styles.host, nativeIme && {paddingBottom: space.bottom}]}
      onLayout={event => {if (!nativeIme) setMeasuredHostHeight(event.nativeEvent.layout.height);}}>
    <View style={StyleSheet.absoluteFill} pointerEvents={layer ? 'none' : 'box-none'} importantForAccessibility={layer ? 'no-hide-descendants' : 'auto'}>
    <Animated.View style={[StyleSheet.absoluteFill, {transform: [{translateX: drawer.interpolate({inputRange: [0, 1], outputRange: [0, dimensions.width]})}]}]} pointerEvents="box-none">
    <BotBackdropTint bot={activeProject}/>
    {shouldShowLiveLight(live.active) && <VoiceEffect kind="light" target="live" level={liveLevel}
      style={liveLightStyle(dimensions.width)}/>}
    {/* The conversation runs under the title row and the composer; both edges blur and fade. Under
        the Task row it is gone by its lower edge, so a message never shows through it.
        Both backgrounds use the same bands: the light one's (full only at the screen's very top,
        σ 12) left text legible under the title (it read as no blur at all). */}
    <EdgeBlur style={StyleSheet.absoluteFill} {...edgeZones}
      sigma={chatBlur.chromeSigma} fade uniformSigma={replyMenu ? chatBlur.menuSigma : 0}
      glass={voice ? null : attachOpen && attachFrame ? {...attachFrame, radius: ATTACH_MENU_RADIUS, sigma: chatBlur.glassSigma}
        : composerGlass}>
    <RowFramesContext.Provider value={rowFrames}>
    <StandaloneTaskIds.Provider value={placement.placed}>
    <TimeRevealProvider offset={timeReveal.offset}>
    <View style={styles.flex} {...timeReveal.panHandlers}>
    <FlatList key={viewKey} ref={scroll} data={rows} keyExtractor={block => block.id} style={[styles.flex, hidden && styles.settling]}
      contentContainerStyle={[styles.messages,
        {paddingTop: listTopPadding, paddingBottom: hostHeight - composerTop + 20}]}
      // The whole opening window is laid out at once (it is small), so a remembered anchor row has its frame.
      initialNumToRender={chatWindow.mountedAtOpen} maxToRenderPerBatch={8} windowSize={7} removeClippedSubviews={false}
      CellRendererComponent={ChatRowCell}
      // Older rows joining at the top, and rows above re-measuring, keep the first visible row in place.
      maintainVisibleContentPosition={{minIndexForVisible: 0}}
      onScroll={onScroll} scrollEventThrottle={32}
      // The list's own height (first layout, host or IME resize) re-applies the current mode, as content changes do.
      onLayout={event => {
        const height = event.nativeEvent.layout.height;
        if (Math.abs(height - scrollMetrics.current.viewportHeight) < 1) return;
        scrollMetrics.current.viewportHeight = height;
        if (settling.current) { trySettle(); return; }
        const {contentHeight, offsetY} = scrollMetrics.current;
        dispatchScroll({type: 'contentResized', withinPinSettle: false,
          distance: contentHeight > 0 ? distanceFromBottom(contentHeight, height, offsetY) : undefined, spacerActive: false});
      }}
      // An unmeasured row during an outbound jump scrolls to its estimated offset and retries once;
      // otherwise an unmeasured pinned row falls back to the content end.
      onScrollToIndexFailed={info => {
        if (jumpScrollTargetRef.current === info.index) {
          scroll.current?.scrollToOffset({offset: Math.max(0, info.averageItemLength * info.index), animated: false});
          requestAnimationFrame(() => {
            try { scroll.current?.scrollToIndex({index: info.index, viewPosition: 0.35, animated: true}); } catch { /* ignore */ }
          });
          return;
        }
        scrollIntent.current = createScrollIntent();
        scrollToEnd(true);
      }}
      // A vertical drag and a sideways slide never coexist: starting one puts the rows back at rest.
      onScrollBeginDrag={() => {timeReveal.reset(); markScroll('dragBegin');}}
      onScrollEndDrag={event => {onScroll(event); markScroll('dragEnd'); keepPosition();}}
      onMomentumScrollBegin={() => markScroll('momentumBegin')}
      onMomentumScrollEnd={event => {onScroll(event); markScroll('momentumEnd'); keepPosition();}}
      extraData={[demandBand, placement, rowTiming, outboundByBlock, highlightedBlockId, conversationArtifacts]} onViewableItemsChanged={viewability.onViewableItemsChanged}
      viewabilityConfig={viewability.viewabilityConfig}
      keyboardShouldPersistTaps="handled" keyboardDismissMode="on-drag" onContentSizeChange={(_w, height) => {
        scrollMetrics.current.contentHeight = height;
        loadingOlder.current = false;
        if (settling.current) { trySettle(); return; }
        const {viewportHeight, offsetY} = scrollMetrics.current;
        // Rows too short to scroll would never reach the top that loads more: fill the screen first.
        if (olderRows && viewportHeight > 0 && height < viewportHeight) loadOlder();
        const dist = viewportHeight > 0 ? distanceFromBottom(height, viewportHeight, offsetY) : undefined;
        dispatchScroll({type: 'contentResized', withinPinSettle: false, distance: dist, spacerActive: false});
      }}
      ListEmptyComponent={taskFailure || newConversation ? undefined : props.loading ? <View style={styles.empty}><ActivityIndicator color={colors.secondary}/><Label role="meta" style={styles.secondary}>{t('loading')}</Label></View> : <View style={styles.empty}>
        <Icon name="tako" size={40}/><Label role="context" style={styles.center}>{t('historyUnknown')}</Label>
        <Label role="meta" style={[styles.secondary, styles.center]}>{t('historyIncomplete')}</Label>
        <Pressable accessibilityRole="button" onPress={props.onRefresh} style={styles.emptyRefresh}><Label role="meta">{t('refresh')}</Label></Pressable>
        {/* TAKU's own conversation cannot be read: the user is never left without a main conversation. */}
        {isMainChat && !!props.draftSessionId && onStartMainAfresh && <Pressable testID="continue-afresh" accessibilityRole="button"
          onPress={() => onStartMainAfresh()} style={styles.emptyRefresh}><Label role="meta">{ct('continueAfresh')}</Label></Pressable>}
      </View>}
      ListHeaderComponent={<View style={styles.stack}>
      {greeting && <AssistantBubble><Text style={[chatType.bodyLg(language === 'zh'), styles.replyText]}>{ct(isMainChat ? 'greeting' : 'taskGreeting')}</Text></AssistantBubble>}
      {greeting && onMainPage && !props.draft && !props.loading && <QuickStarts language={language} onStart={startWith}/>}
      {!props.session?.historyComplete && blocks.length > 0 && !olderRows && <Label role="caption" style={[styles.secondary, styles.historyHint]}>{t('historyIncomplete')}</Label>}
      <StandaloneDelegationList delegations={placement.leading} computerOf={computerOf} language={language} onOpen={openDelegation}/>
      </View>}
      renderItem={({item: block, index}) => {
        // One renderer for every conversation: TAKU's single chat and a Task's replies both carry the process trace
        // (live steps while the turn runs, folded to one line once it ends); the owner's rows stay bubbles.
        const rowNode = turnPresentation(block) === 'reply'
          ? <ReplyMessage block={block} language={language} renderMarkdown={props.renderMarkdown} renderCard={props.renderCard}
            demand={rowDemand(demandBand, index)} onLongPressReply={openReplyMenu}
            outboundDispatches={outboundByBlock.get(block.id)} onOpenOutbound={openOutboundDispatches}
            conversationArtifacts={conversationArtifacts}
            conversationId={artifactConversationId}
            projectId={activeProjectId}/>
          : <UserMessage block={block} language={language} onLongPressReply={openReplyMenu}/>;
        // A message sent while Taku works: one quiet line under it (guiding, or queued and why), no card, no error.
        const note = steerNote(block);
        const queuedNode = note ? <View>{rowNode}<SteerNote id={block.id} note={note} language={language}/></View> : rowNode;
        const row = <TimeRevealRow atMs={rowTiming.times.get(block.id)} testID={`message-time-${block.id}`}>
          <JumpHighlightRow highlighted={highlightedBlockId === block.id} testID={`jump-highlight-${block.id}`}>{queuedNode}</JumpHighlightRow>
        </TimeRevealRow>;
        const separator = rowTiming.separators.get(block.id);
        const timedRow = separator ? <View><MessageTimeSeparator atMs={separator.atMs} nowMs={rowTiming.now} withDay={separator.withDay}
          language={language} testID={`time-separator-${block.id}`}/>{row}</View> : row;
        // The dispatches that follow this message in time: their own cards, beside the message, not inside it.
        const cards = placement.after.get(block.id);
        return cards ? <View style={styles.withCards}>{timedRow}
          <StandaloneDelegationList delegations={cards} computerOf={computerOf} language={language} onOpen={openDelegation}/></View> : timedRow;
      }}
      ListFooterComponent={hasFooter ? <View style={styles.stack}>
      {!!props.workspaceError && <Label role="meta" style={styles.secondary}>{props.workspaceError}</Label>}
      {workspaces.map(workspace => <WorkspaceCard key={`${workspace.screenKey}/${workspace.generation}`} workspace={workspace} language={language}
        onPress={() => setMirrorTarget({
          threadId: workspace.threadId,
          screenKey: workspace.screenKey,
          generation: workspace.generation,
          packageName: workspace.packageName,
          label: workspace.title,
          status: workspace.status,
          controlOwner: workspace.controlOwner,
        })}/>)}
      {proposals.map(view => {
        const own = view.threadId === sessionId;
        const thread = own ? undefined : props.threads.find(item => item.id === view.threadId);
        return <ProposalCard key={view.taskId} language={language} view={view} now={Math.max(proposalClock, view.createdAt)}
          conversation={own ? '' : view.threadId === resolvedPrimaryId ? chatTitle : thread?.title || ct('task')}
          onConfirm={() => proactive.confirm(view.taskId)} onDismiss={() => proactive.decline(view.taskId)}
          onLater={() => { const folded = proactive.snooze(view.taskId); if (folded) setProposalClock(Date.now()); return folded; }}
          onShow={() => proactive.show(view.taskId)} onClear={() => proactive.dismiss(view.taskId)}
          onView={own || !thread ? undefined : () => selectTaskThread(view.threadId)}
          onManage={() => host.navigate('/proactive-events')}/>;
      })}
      {props.session?.questions.map(question => <PendingCard key={question.key} question={question} language={language} busy={props.busy} onAnswer={props.onAnswer} onOpenRequest={() => openRequests(question.key)}/>)}
      {!!props.session?.nativeOnlyRequests && <View style={styles.question}><Label role="label">{t('needsYou')}</Label><Pressable accessibilityRole="button" onPress={() => openRequests()} style={styles.answerButton}><Label role="meta">{language === 'zh' ? '查看待处理请求' : 'Review pending requests'}</Label></Pressable></View>}
      {taskFailure && <FailedTaskCard key={taskFailure.taskId} failure={taskFailure} language={language} busy={props.busy || props.loading} draftReady={draftReady} onRestore={props.onRestoreFailedTask}
        afresh={isMainChat && sessionId && onStartMainAfresh ? {label: ct('continueAfresh'), hint: ct('continueAfreshHint'), run: () => onStartMainAfresh(taskFailure.prompt, taskFailure.taskId)} : undefined}/>}
      {props.recovery.map(entry => <View key={entry.id} style={styles.pendingSubmission}>
        {!!entry.text && <OriginalRequestPreview text={entry.text} language={language}/>}
        {entry.attachments.map(item => <Label key={item.id} role="caption">{item.name}</Label>)}
        <Pressable testID="restore-saved-draft" accessibilityRole="button" accessibilityState={{disabled: props.busy || props.loading || !draftReady}}
          disabled={props.busy || props.loading || !draftReady} style={[styles.pendingRetry, !draftReady && styles.sendDisabled]}
          onPress={() => props.onRestoreSavedDraft(entry.id)}><Label role="meta">{language === 'zh' ? '恢复已保存草稿' : 'Restore saved draft'}</Label></Pressable>
      </View>)}
      {panelTarget && !running && !props.session?.queued && !pendingSubmission && <PanelEditPrompt language={language} onSuggest={suggestEdit}/>}
      {pendingSubmission && <PendingSubmissionCard key={`${pendingSubmission.threadId}/${pendingSubmission.requestId}`} text={pendingSubmission.text} language={language}
        checking={props.busy} compact={visibleBlocks.some(block => block.id === `optimistic/${pendingSubmission.requestId}/user`)} onRetry={props.onRetrySubmission} onContinue={props.onContinueWithoutResending}/>}
      </View> : undefined}/>
    </View>
    </TimeRevealProvider>
    </StandaloneTaskIds.Provider>
    </RowFramesContext.Provider>
    </EdgeBlur>
    {/* Glass title row ("Single Chat Flow" 1-0 / side task 1725:5516): the sidebar menu on the left, centred title, and the All Tasks button on the right (1:1 symmetry). */}
    {!bareChrome && <View style={[styles.header, {top: insets.top}]} pointerEvents="box-none">
      {/* On TAKU the title is Taku Bot's face (1725:3040) at the 40 dp of the title row's buttons, without
          a status disc or corner ornament; its eyes carry restrained intrinsic motion while TAKU thinks or works,
          and a concise status line floats beside it, left or right, in the gap before the buttons (no row of
          its own; hidden under an error banner). A Task and Live Talk keep their words. */}
      {isMainChat && !live.active
        ? <View testID="chat-title" accessible accessibilityRole="header" accessibilityLabel={pageTitle} style={styles.titleAvatar} pointerEvents="none">
          <TakuHeaderFace state={mainBotState} mood={banner ? {expression: takuMood.expression} : takuMood} language={bubbleLanguage}
            screenWidth={dimensions.width} side={chatMetrics.side} rightButtons={tasksButton ? 1 : 0} fontScale={dimensions.fontScale}/>
        </View>
        : <Text testID="chat-title" accessibilityRole="header" numberOfLines={1}
          style={[chatType.bodyXlMedium(containsChinese(pageTitle)), styles.title]}>{pageTitle}</Text>}
      <Pressable testID={backToTaku ? 'return-main-chat' : 'open-history'} accessibilityRole="button"
        accessibilityLabel={ct(backToTaku ? 'backToTaku' : 'openMenu')} accessibilityState={backToTaku ? undefined : {expanded: sidebarOpen}}
        onPress={backToTaku ? () => { setOpenedFromTaku(null); selectMainChat(); } : openSidebar} hitSlop={4}
        style={({pressed}) => [styles.headerButton, pressed && styles.headerButtonPressed]}>
        <GlassRim radius={20}/><ChromeIcon name={backToTaku ? 'chevron' : 'burgerTitle'} size={18}/>
      </Pressable>
      <View style={styles.headerTrailing} pointerEvents="box-none">
        {/* Both Bot pages and Single Chat use `ⓘ` for visual consistency; a breathing dot shows while work runs. */}
        {tasksButton && (isBotPage
          ? <Pressable testID="open-bot-settings" accessibilityRole="button" accessibilityLabel={projectsTextFor(language).botSettings}
            accessibilityState={{expanded: botSettingsOpen}} hitSlop={4}
            onPress={() => { Keyboard.dismiss(); setBotSettingsFor(props.draftSessionId); }}
            style={({pressed}) => [styles.headerButton, pressed && styles.headerButtonPressed]}>
            <GlassRim radius={20}/><BotInfoGlyph running={stripShown}/>
          </Pressable>
          : <Pressable testID="open-all-tasks" accessibilityRole="button"
            accessibilityLabel={isMainChat ? projectsTextFor(language).personalAgentInfo : projectsTextFor(language).allTasks}
            accessibilityState={{expanded: allTasksOpen}} hitSlop={4}
            onPress={() => { Keyboard.dismiss(); setAllTasksFor(props.draftSessionId); }}
            style={({pressed}) => [styles.headerButton, pressed && styles.headerButtonPressed]}>
            <GlassRim radius={20}/><BotInfoGlyph running={stripShown}/>
          </Pressable>)}
      </View>
    </View>}
    {/* A capsule enters its Task's conversation in one tap; the chevron leads back to TAKU. */}
    {stripShown && <TopTaskStrip language={language} top={headerBottom} tasks={stripList}
      onOpen={task => { Keyboard.dismiss(); setOpenRun({task, threadId: props.draftSessionId}); }}/>}
    {!!banner && <View style={[styles.errorBar, {top: contentTop}]} onLayout={event => setErrorHeight(event.nativeEvent.layout.height)}>
      <View style={styles.error}>
        <Label role="meta" accessibilityLiveRegion="polite" numberOfLines={banner.detail && !errorExpanded ? 2 : undefined} style={styles.errorText}>{banner.summary}</Label>
        {!!banner.detail && <Pressable accessibilityRole="button" accessibilityState={{expanded: errorExpanded}} accessibilityLabel={t(errorExpanded ? 'hideDetails' : 'showDetails')}
          onPress={() => setErrorExpanded(!errorExpanded)} hitSlop={8} style={styles.errorToggle}>
          <Icon name={errorExpanded ? 'chevron_down' : 'chevron_right'} size={18} color={colors.error}/>
        </Pressable>}
        {refreshing
          ? <View style={styles.errorAction} accessible accessibilityRole="progressbar" accessibilityLabel={t('loading')}><ActivityIndicator size="small" color={chatColors.icon}/></View>
          : <IconButton name="refresh" label={t('refresh')} color={chatColors.icon} onPress={props.onRefresh}/>}
        {!!errorKey && <IconButton testID="dismiss-error" name="close" label={t('dismissError')} color={chatColors.icon} onPress={() => setDismissedError(errorKey)}/>}
      </View>
      {errorExpanded && !!banner.detail && <ScrollView style={styles.errorDetail} contentContainerStyle={styles.errorDetailContent} nestedScrollEnabled>
        <Label selectable role="caption" style={styles.errorText}>{banner.detail}</Label>
      </ScrollView>}
    </View>}
    {scrollState.showToBottom && rows.length > 0 && (
      <Pressable testID="scroll-to-bottom" accessibilityRole="button"
        accessibilityLabel={language === 'zh' ? '回到底部' : 'Scroll to bottom'}
        onPress={scrollToLatest}
        style={({pressed}) => [styles.scrollToBottom, {bottom: composerBottom + composerBox + 12}, pressed && styles.pressed]}>
        <Icon name="chevron_down" size={18} color={chatColors.icon}/>
      </Pressable>
    )}
    <View style={[styles.composerStack, {bottom: composerBottom}]}
      onLayout={event => { const {x, y, height} = event.nativeEvent.layout; setComposerBox(Math.round(height)); setStackFrame({x, y}); }}>
    {!dictating && props.attachments.length > 0 && <ScrollView horizontal style={styles.attachmentStrip} keyboardShouldPersistTaps="handled">
      {props.attachments.map(item => <Pressable key={item.id} accessibilityRole="button" disabled={props.busy || props.loading}
        accessibilityLabel={`${language === 'zh' ? '移除附件' : 'Remove attachment'} ${item.name}`} onPress={() => props.onRemoveAttachment(item.id)} style={styles.attachmentChip}>
        {item.mime.startsWith('image/') && <Image source={{uri: attachmentPreviewUri(sessionId, item.id)}} resizeMode="cover" style={styles.attachmentThumb}/>}
        <Label role="meta" numberOfLines={1} style={styles.attachmentLabel}>{item.name}</Label><Icon name="close" size={16} color={chatColors.icon}/>
      </Pressable>)}
    </ScrollView>}
    {/* One tree for both layouts: the input keeps its place, so an `@` never remounts it or drops the keyboard. */}
    <View style={[styles.composer, composerStacked ? styles.composerExpanded : multilineComposer && !dictating && styles.composerMultiline]}
      onLayout={event => setComposerFrame(event.nativeEvent.layout)}>
      <ComposerGlassRim multiline={!composerStacked && multilineComposer && !dictating}/>
      {composerExpanded && panelTarget && <PanelContextChip title={panelTitle} language={language} disabled={props.busy || props.loading}
        onRemove={props.onDetachPanel}/>}
      {composerExpanded && props.quote && <QuoteChip quote={props.quote} language={language} disabled={props.busy || props.loading}
        onRemove={() => props.onClearQuote?.()}/>}
      <View style={composerStacked ? styles.composerEntry : [styles.composerRow, {alignItems: multilineComposer && !dictating ? 'flex-end' : 'center'}]}>
        {!composerStacked && !dictating && plusButton}
        {/* Chips get their own row; the text then uses the composer's full width below them (issue #52 item 4). */}
        {composerExpanded && props.plugins.length > 0 && <View style={styles.chipRow}>
          {props.plugins.map(plugin => <PluginChip key={plugin.id} plugin={plugin} language={language} disabled={props.busy || props.loading}
            onRemove={() => props.onRemovePlugin(plugin.id)}/>)}
        </View>}
        {dictating ? <DictationBar transcript={dictation.transcript} placeholder={ct('listening')} levels={dictation.levels}
          finishing={dictation.phase === 'finishing'} stopLabel={ct('stopVoice')} onStop={dictation.stop}/> : messageInput}
        {!composerStacked && !dictating && trailingActions}
      </View>
      {composerStacked && <View style={styles.composerActions}>{plusButton}<View style={styles.composerTrailing}>{trailingActions}</View></View>}
    </View>
    </View>
    {mention && attachMenu !== props.draftSessionId && <PluginSuggestions language={language} query={mention.query}
      bottom={composerBottom + composerBox + 8} exclude={props.plugins.map(plugin => plugin.id)} repository={props.pluginRepository}
      onPick={plugin => pickPlugin(plugin.id)}/>}
    {attachMenu === props.draftSessionId && <AttachMenu language={language} bottom={composerBottom + composerBox + 8}
      attachmentLimit={props.attachments.length >= 8} onChoose={chooseAttachment} onClose={() => setAttachMenu(null)} onFrame={setAttachFrame}/>}
    <LiveVisionCallSheet open={Boolean(voice)} voice={voice} vision={live.vision} language={language === 'zh' ? 'zh' : 'en'} level={liveLevel}
      statusLabel={ct(liveStatus)} disconnected={liveDisconnected}
      onToggleMic={() => { void live.toggleMic().catch(error => onVoiceFailure(failureOf(error?.code))); }}
      onHangUp={live.stop}
      onVisionMode={mode => { void live.setVisionMode(mode).catch(() => {}); }}
      onFlip={() => { void live.flipCamera().catch(() => {}); }}
      onOpenAudioSettings={openAudioSettings}>
        {liveFalKeyMissing && <Label role="meta" style={[styles.center, styles.liveModalHint]}>{ct('liveFalKeyMissing')}</Label>}
        {liveFalKeyMissing &&
          <Pressable testID="live-talk-add-fal-key" accessibilityRole="button" onPress={() => { openAiSetup('fal'); }} style={styles.liveModalAction}>
            <Label role="label" style={styles.liveModalActionText}>{ct('addFalKey')}</Label>
          </Pressable>}
        {liveGeminiKeyMissing && <Label role="meta" style={[styles.center, styles.liveModalHint]}>{ct('liveGeminiKeyMissing')}</Label>}
        {liveGeminiKeyMissing &&
          <Pressable testID="live-talk-open-audio-settings" accessibilityRole="button" onPress={openAudioSettings} style={styles.liveModalAction}>
            <Label role="label" style={styles.liveModalActionText}>{ct('openTakuAudioSettings')}</Label>
          </Pressable>}
        {liveDisconnected &&
          <Pressable testID="live-talk-reconnect" accessibilityRole="button" onPress={beginLiveTalk} style={styles.liveModalAction}>
            <Label role="label" style={styles.liveModalActionText}>{ct('liveReconnect')}</Label>
          </Pressable>}
    </LiveVisionCallSheet>
    {replyMenu?.threadId === props.draftSessionId && <ReplyMenu target={replyMenu} language={language} top={contentTop} bottom={composerTop} screenWidth={dimensions.width}
      renderMarkdown={props.renderMarkdown} onClose={closeReplyMenu} onQuote={quoteItem} onPin={pinToPanels}/>}
    </Animated.View>
    </View>
    {/* A row opens its run sheet in the list's place; closing the run (or Back) returns to the sheet. */}
    {allTasksOpen && !sheetTask && <AllTasksSheet tasks={allTaskList} language={language} hostHeight={hostHeight}
      bottomInset={keyboardVisible ? space.bottom : insets.bottom} personalAgent={isMainChat}
      loadArtifacts={isMainChat ? loadMainArtifacts : undefined}
      onOpenArtifact={isMainChat ? openInfoArtifact : undefined}
      onOpenAiSettings={isMainChat ? () => { closeAllTasks(); host.navigate('/system-ai'); } : undefined}
      onOpenVoiceSettings={isMainChat ? () => { closeAllTasks(); openAudioSettings(); } : undefined}
      onOpenConnect={isMainChat ? () => { closeAllTasks(); host.navigate('/connect'); } : undefined}
      onClose={closeAllTasks}
      onOpen={task => { Keyboard.dismiss(); setOpenRun({task, threadId: props.draftSessionId}); }}/>}
    {outboundSheetOpen && outboundSheet && <OutboundDispatchesSheet dispatches={outboundSheet.dispatches} language={language}
      hostHeight={hostHeight} bottomInset={keyboardVisible ? space.bottom : insets.bottom}
      onSelect={handleSelectOutboundDispatch} onClose={closeOutboundSheet}/>}
    {botSettingsOpen && activeProject && !sheetTask && <BotSettingsSheet project={activeProject} computers={remoteTasks.roster}
      tasks={allTaskList} language={language} hostHeight={hostHeight}
      bottomInset={keyboardVisible ? space.bottom : insets.bottom}
      loadArtifacts={loadBotArtifacts}
      onOpenArtifact={openInfoArtifact}
      onSave={draft => projectsStore().update(activeProject.id, draft)}
      onSetPinned={pinned => projectsStore().setPinned(activeProject.id, pinned)}
      onOpenTask={task => { Keyboard.dismiss(); setOpenRun({task, threadId: props.draftSessionId}); }}
      onClose={closeBotSettings}/>}
    {sheetTask && <TaskRunSheet task={sheetTask} view={run.snapshot.view} language={language} hostHeight={hostHeight}
      bottomInset={keyboardVisible ? space.bottom : insets.bottom} loading={run.snapshot.loading} failed={run.snapshot.failed} canSteer={run.snapshot.canSteer}
      onSteer={text => run.feed ? run.feed.steer(text) : Promise.reject(Object.assign(new Error('STEER_UNSUPPORTED'), {code: 'STEER_UNSUPPORTED'}))}
      onStop={sheetTask.taskId || sheetTask.threadId ? () => run.feed?.stop() ?? Promise.resolve() : undefined} onClose={closeRun}/>}
    {layer?.kind === 'sidebar' && <Animated.View style={[StyleSheet.absoluteFill, {transform: [{translateX: drawer.interpolate({inputRange: [0, 1], outputRange: [-dimensions.width, 0]})}]}]}>
      {/* The original sidebar (title row, Taku Bot, Panels and Plugins, search) with the Projects in the Tasks' place. */}
      <ChatSidebar language={language} threads={props.threads} threadId={sessionId} primaryThreadId={resolvedPrimaryId} isMainChat={isMainChat}
        mainState={mainBotState} mainMood={takuMood} mainLine={takuLine} taskStates={tasks.board.states} historyError={props.historyError} insets={insets}
        imeBottom={keyboardVisible ? space.bottom : insets.bottom}
        projects={{list: projectsState.projects, supported: projectsState.supported, computers: remoteTasks.roster, currentProjectId: activeProject?.id ?? '',
          currentBotMood: activeProject ? activeBotMood : null}}
        actions={{
          // The chosen conversation starts loading at once and slides in with the sidebar's exit.
          openMainChat: () => { live.stop(); setPendingProject(''); setOpenedFromTaku(null); if (!isMainChat) selectMainChat(); closeSidebar(); },
          openProject: project => {
            live.stop();
            if (project.conversationId) { setPendingProject(''); selectTaskThread(project.conversationId); }
            else { setPendingProject(project.id); createIndependentTask(); }
            closeSidebar();
          },
          createProject: draft => projectsStore().create(draft),
          // The list moves at once; a refusal puts the row back where it was (the store rolls back).
          togglePinProject: project => { void projectsStore().setPinned(project.id, !project.pinned).catch(() => {}); },
          archiveProject: project => { void projectsStore().archive(project.id).catch(() => {}); },
          openSettings: () => { setLayer(null); host.navigate('/system-ai'); },
          openPanels: () => { setLayer(null); host.navigate('/panels'); },
          openPlugins: () => { setLayer(null); host.navigate('/plugin-market'); },
          openScreens: () => { setLayer(null); host.navigate('/workspaces'); },
          openConnect: () => { setLayer(null); host.navigate('/connect'); },
          close: closeSidebar,
        }}/>
    </Animated.View>}
    <WorkspaceMirrorModal
      target={mirrorTarget}
      language={language}
      dark={getChatAppearance() === 'dark'}
      onClose={() => setMirrorTarget(null)}
    />
    </View>
  </KeyboardAvoidingView>
  </DocumentPreviewProvider>;
}

/** Slides the sidebar out to the left and the conversation back, then calls [done]. */
function slideSidebarOut(drawer: Animated.Value, done: () => void) {
  Keyboard.dismiss();
  Animated.timing(drawer, {toValue: 0, duration: chatMotion.drawerCloseMs, easing: Easing.bezier(...chatMotion.drawerEase), useNativeDriver: true})
    .start(({finished}) => { if (finished) done(); });
}

const styles = themedStyles(() => StyleSheet.create({
  host: {flex: 1},
  root: {flex: 1, backgroundColor: colors.page}, flex: {flex: 1}, center: {textAlign: 'center'}, secondary: {color: colors.secondary},
  // Figma 2-1: 64 dp title row (16 dp padding around 32 dp buttons), title centred.
  header: {position: 'absolute', left: 0, right: 0, height: chatMetrics.header, paddingHorizontal: chatMetrics.side, flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between'},
  // Single Chat Flow 1-0 / side task: 40 dp glass circles around 18 dp icons; Body/Medium/xl title centred in Surface/900.
  headerButton: {width: 40, height: 40, borderRadius: 20, alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.glass},
  headerButtonPressed: {opacity: 0.7}, pressed: {backgroundColor: chatColors.fillControl},
  title: {position: 'absolute', left: 64, right: 64, textAlign: 'center', color: chatColors.textPrimary},
  headerTrailing: {flexDirection: 'row', alignItems: 'center', gap: 8},
  // Two 7.5 × 15 dp Main/Surface/Default pills, 5 dp apart, centred in the row.
  titleAvatar: {position: 'absolute', left: 0, right: 0, alignItems: 'center'},
  modalHeader: {minHeight: 56, paddingLeft: layout.gutter, paddingRight: 4, flexDirection: 'row', alignItems: 'center', borderBottomWidth: StyleSheet.hairlineWidth, borderBottomColor: colors.border},
  withCards: {gap: chatMetrics.itemGap},
  headerTitle: {flex: 1, minWidth: 0, marginRight: 8}, messages: {paddingHorizontal: chatMetrics.side, gap: chatMetrics.itemGap}, stack: {gap: layout.gap},
  userText: {color: chatColors.userText},
  replyText: {color: chatColors.textSecondary}, errorBar: {position: 'absolute', left: 0, right: 0, backgroundColor: colors.errorSurface},
  empty: {alignItems: 'center', justifyContent: 'center', paddingHorizontal: 24, paddingVertical: 64, gap: 16}, emptyRefresh: {minHeight: 48, justifyContent: 'center', paddingHorizontal: 16},
  // Figma 2-1 bubble: 8 dp padding, 16 dp corners but the bottom-right, Content/100. A short message
  // shrinks to its text as in the frame; a long one uses the width up to a 48 dp left margin
  // instead of the frame's 129 dp column (issue #32 C4).
  userWrap: {alignItems: 'flex-end', paddingLeft: chatMetrics.bubbleMinInset}, userNote: {marginTop: 4, paddingRight: 4, textAlign: 'right'}, userBubble: {backgroundColor: chatColors.bubble, padding: 8, borderRadius: 16, borderBottomRightRadius: 4, gap: 8},
  attachment: {color: chatColors.userText},
  // Figma 297:462: the 32 × 24 badge starts 8 dp above the bubble's bottom edge.
  userWrapReacted: {paddingBottom: 16},
  reaction: {position: 'absolute', right: 8, bottom: 0, width: 32, height: 24, borderRadius: 12,
    alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.backdropFallback, overflow: 'hidden'},
  reactionTint: {...StyleSheet.absoluteFill, borderRadius: 12, borderWidth: 2,
    borderColor: chatColors.reactionRing, backgroundColor: chatColors.reactionFill},
  reactionText: {...chatType.bodyLg(), color: '#FFFFFF'}, assistant: {gap: chatMetrics.replyGap}, messageParts: {gap: chatMetrics.replyGap},
  replyBodyRow: {flexDirection: 'row', alignItems: 'flex-end', gap: 6},
  replyBodyShrink: {flexShrink: 1, minWidth: 0},
  // Live work status (BUG-0061): the 16dp nine-dot loader, then one line of what Taku is doing.
  workStatus: {flexDirection: 'row', alignItems: 'center', gap: 10, minHeight: 28, alignSelf: 'flex-start', maxWidth: '100%'},
  workStatusText: {flexShrink: 1, lineHeight: 20},
  statusDot: {width: 6, height: 6, borderRadius: 3, flexShrink: 0},
  stateRow: {flexDirection: 'row', alignItems: 'center', gap: 8, minHeight: 28}, historyHint: {color: colors.muted},
  workspace: {backgroundColor: chatColors.surfaceRaised, borderRadius: 16, padding: 8, gap: 8}, workspaceHeading: {minHeight: 28, flexDirection: 'row', alignItems: 'center', gap: 8, paddingHorizontal: 4},
  // 1-1 1725:2765: an opened Task's screen, 200 dp, Rounded/2xl; and the scrim behind the card.
  workspaceTitle: {color: colors.white, flex: 1}, preview: {width: '100%', aspectRatio: 1.6, maxHeight: 244, backgroundColor: '#252525', overflow: 'hidden', borderRadius: 12},
  previewPlaceholder: {flex: 1, alignItems: 'center', justifyContent: 'center', gap: 12}, previewPlaceholderText: {color: '#CCCCCC'},
  question: {padding: 16, backgroundColor: colors.surface, borderRadius: 16, borderWidth: 1, borderColor: colors.border, gap: 8},
  questionEyebrow: {flexDirection: 'row', gap: 8, alignItems: 'center', marginBottom: 4}, questionDescription: {color: colors.secondary, marginBottom: 4},
  fact: {gap: 4, paddingVertical: 8, borderBottomColor: colors.border, borderBottomWidth: StyleSheet.hairlineWidth},
  notice: {paddingHorizontal: 10, backgroundColor: colors.subtle, borderRadius: 8}, selectedOption: {borderColor: colors.brand, backgroundColor: colors.subtle},
  answerButton: {minHeight: 48, paddingHorizontal: 16, paddingVertical: 12, justifyContent: 'center', alignItems: 'center', borderRadius: 6, backgroundColor: colors.control, marginTop: 4},
  primaryButton: {backgroundColor: chatColors.inverse}, questionInput: {gap: 8, marginTop: 8}, option: {minHeight: 48, justifyContent: 'center', borderColor: colors.border, borderWidth: 1, borderRadius: 8, padding: 12, gap: 4},
  answerInput: {color: chatColors.textPrimary, minHeight: 48, paddingHorizontal: 12, paddingVertical: 10, borderWidth: 1, borderColor: colors.border, borderRadius: 6},
  error: {flexDirection: 'row', minHeight: 56, paddingLeft: 16, alignItems: 'center'}, errorText: {flex: 1, color: colors.error},
  errorToggle: {width: 32, height: 48, alignItems: 'center', justifyContent: 'center'},
  errorAction: {width: 48, height: 48, alignItems: 'center', justifyContent: 'center'},
  // Details scroll inside a bounded box so a long diagnostic never covers the conversation.
  errorDetail: {maxHeight: 160}, errorDetailContent: {paddingHorizontal: 16, paddingBottom: 12},
  // Figma 2-1 field: Surface/900 pill, 12 dp padding, 48 dp ambient shadow, 16 dp from the sides.
  composerStack: {position: 'absolute', left: chatMetrics.side, right: chatMetrics.side, gap: 8},
  // Hidden for the frame or two in which a conversation moves to its opening position.
  settling: {opacity: 0},
  scrollToBottom: {position: 'absolute', alignSelf: 'center', width: 36, height: 36, borderRadius: 18,
    alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.composer,
    borderWidth: 1, borderColor: chatColors.hairline, boxShadow: `0px 3px 12px 0px ${chatColors.shadow}`},
  attachmentStrip: {flexGrow: 0},
  attachmentChip: {flexDirection: 'row', alignItems: 'center', gap: 8, minHeight: 44, paddingHorizontal: 12, marginRight: 8, borderRadius: 16, backgroundColor: chatColors.surfaceRaised},
  attachmentLabel: {maxWidth: 180},
  attachmentThumb: {width: 36, height: 36, borderRadius: 8, marginLeft: -4, backgroundColor: chatColors.fillControl},
  composer: {minHeight: 64, flexDirection: 'row', backgroundColor: chatColors.composer,
    borderRadius: 32, padding: 12, gap: 0},
  input: {flex: 1, minWidth: 0, paddingHorizontal: 0, paddingVertical: 8, margin: 0},
  composerAction: {width: 40, height: 40, borderRadius: 20, alignItems: 'center', justifyContent: 'center', flexShrink: 0},
  // Several lines: a rounded rectangle (Rounded/3xl) instead of the one-line pill.
  composerMultiline: {borderRadius: 24},
  // Figma 1-2 / 1-3 (1482:1184, 1482:1241): 32 dp corners, 12 dp padding, entry row over a 40 dp action row.
  composerExpanded: {flexDirection: 'column', alignItems: 'stretch', borderRadius: 32, gap: 12},
  composerEntry: {flexDirection: 'column', alignItems: 'stretch', gap: 8, minHeight: 40},
  chipRow: {flexDirection: 'row', flexWrap: 'wrap', alignItems: 'center', gap: 8},
  composerRow: {flex: 1, flexDirection: 'row', alignSelf: 'stretch', minWidth: 0},
  // 1-5: the stacked text keeps 8 dp from the composer's padding on each side.
  inputExpanded: {flex: 0, alignSelf: 'stretch', paddingHorizontal: 8},
  composerActions: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', height: 40},
  composerTrailing: {flexDirection: 'row', alignItems: 'center'},
  // Figma 1-3 send: Main/Brand circle with the white arrow.
  send: {backgroundColor: chatColors.send},
  sendDisabled: {opacity: 0.35},
  // The stop control (as Figma 1-5's stop): a solid 40 dp disc with a 12 dp rounded square.
  stop: {backgroundColor: chatColors.stopFill}, stopPressed: {opacity: 0.8},
  stopGlyph: {width: 12, height: 12, borderRadius: 4, backgroundColor: chatColors.stopGlyph},
  historyList: {padding: 16, gap: 8}, historyItem: {padding: 16, borderRadius: 12, gap: 4, minHeight: 64}, historySelected: {backgroundColor: colors.surface},
  advancedControls: {minHeight: 48, marginHorizontal: 16, marginTop: 8, paddingHorizontal: 12, paddingVertical: 8, flexDirection: 'row', alignItems: 'center', gap: 12, borderRadius: 8, backgroundColor: colors.surface},
  pendingSubmission: {padding: 16, gap: 8, borderRadius: 16, borderColor: colors.border, borderWidth: 1, backgroundColor: colors.surface},
  pendingInline: {flexDirection: 'row', alignItems: 'center', justifyContent: 'flex-end', gap: 12, paddingRight: 4},
  pendingPreviewToggle: {minHeight: 48, flexDirection: 'row', alignItems: 'center', gap: 8}, pendingPreviewExpanded: {maxHeight: 96},
  pendingRetry: {minHeight: 48, flexDirection: 'row', alignItems: 'center', justifyContent: 'flex-start', gap: 8, paddingHorizontal: 8, borderRadius: 6, backgroundColor: colors.control},
  liveModalHint: {color: 'rgba(255,255,255,0.72)'},
  liveModalAction: {paddingHorizontal: 18, paddingVertical: 10, borderRadius: 20, backgroundColor: 'rgba(255,255,255,0.14)', borderWidth: StyleSheet.hairlineWidth, borderColor: 'rgba(255,255,255,0.22)'},
  liveModalActionText: {color: '#FFFFFF'},
}));
