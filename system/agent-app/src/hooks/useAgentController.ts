import {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {AppState} from 'react-native';
import AsyncStorage from '@react-native-async-storage/async-storage';
import {useLocales} from 'expo-localization';
import {getPanel} from '../panels/client';
import {callAgent, closeAgent, consumePanelLaunch, isPanelLaunchConsumed, launchPanelTarget, launchThreadId, newRequestId, onOpenThread, selectConversation, setHandoffCandidate, subscribeSession, watchConversationVisible, AgentGatewayError, type PanelTarget} from '../native/agent';
import {bindAgentSurface, type AgentSurface} from './agentSurface';
import {handoffCandidate, sendInFlight} from '../model/islandHandoff';
import {onComposerAttachment, pickComposerAttachment, type ComposerPickerKind} from '../native/composerPicker';
import {continuedSessionRoot, projectSession, projectThreads, projectWorkspaces, record, string, type Json, type SessionView, type ThreadSummary, type WorkspaceView} from '../model/session';
import {cachedConversationRows, createRecentConversations, rememberConversation} from './recentConversations';
import {isAcceptedReceipt, isNotSentReceipt, pendingKey, preserveAndReleaseUnconfirmed, unconfirmedArchivePrefix, type PendingSubmission} from './submission';
import {ComposerDraft, isDraftRevisionConflict, parseComposerSnapshot, type ComposerQuote, type ComposerSnapshot, type ComposerSubmission} from './composerDraft';
import {readCurrent, restoreConversation} from './readLifecycle';
import {createRecoveryTracker, failurePlacement, recoveryPlan, RECOVERY_ATTEMPTS, RECOVERY_RETRY_MS, UNCONFIRMED_DELIVERY} from './gatewayRecovery';
import {sessionReadOptions} from './sessionRead';
import {emptySessionStream, reduceSessionBatch, retainSessionBlocks, streamCursor, streamSessionRoot, sessionRootForDisplay, reconcileStreamHistory} from '../model/sessionStream';
import {acceptOptimisticReceipt, beginOptimisticSubmission, reconcileOptimisticSubmission, recoverQueuedSubmission, waitingInQueue, FIRST_RESPONSE_TIMEOUT_MS, type OptimisticSubmission} from '../model/optimisticChat';
import {isMainConversation, resolveSingleChatStartup, shouldClaimPrimaryThread} from '../model/singleChat';
import {NO_PRIMARY_THREAD, PRIMARY_THREAD} from './primaryThread';
import {stateHandles} from '../state/stateHandles';
import {streamRegressed} from '../state/restoreContract';

const SELECTED = 'taku.agent.selected.v1';

/** The assistant's record of TAKU's conversation: an ID, '' for none yet, null when unset, undefined when unreadable. */
async function readMainThread(): Promise<string | null | undefined> {
  try {
    const result = await callAgent('readMainThread');
    return result.threadId === null ? null : typeof result.threadId === 'string' ? result.threadId : undefined;
  } catch {
    return undefined;
  }
}
/** A continue publishes one new task: optimistic correlation treats it as a fresh message. */
type ChatSubmission = {threadId: string; requestId: string; text: string; action: 'sendMessage' | 'steer'; expectedTurnId?: string};
const asChatSubmission = (pending: PendingSubmission): ChatSubmission => ({
  threadId: pending.threadId, requestId: pending.requestId, text: pending.text,
  action: pending.action === 'continue' ? 'sendMessage' : pending.action, expectedTurnId: pending.expectedTurnId});
const submissionTarget = (pending: ComposerSubmission) => ({
  action: pending.action,
  ...(pending.expectedTurnId ? {expectedTurnId: pending.expectedTurnId} : {}),
  ...(pending.action === 'continue' ? {panelId: pending.panel?.panelId, expectedSourceVersion: pending.panel?.expectedSourceVersion} : {}),
});
const unconfirmedArchiveKey = (threadId: string, requestId: string) => `${unconfirmedArchivePrefix(threadId)}${requestId}`;

/** The gateway's durable answer for this send was "not sent": its pending request is gone, its draft back. */
class RequestNotSubmitted extends AgentGatewayError {}
/** A send whose fate is unknown. Its request stays pending, and the pending-send card alone reports it. */
class DeliveryUnconfirmed extends AgentGatewayError {
  readonly reason: unknown;
  constructor(reason: unknown) { super('Unconfirmed delivery', UNCONFIRMED_DELIVERY); this.reason = reason; }
}

/** Gateway failures after which a submission may still be in flight (as HomeComposer.deliveryCouldBeUnknown). */
const deliveryMayBeUnknown = ['GATEWAY_UNAVAILABLE', 'NATIVE_UNAVAILABLE', 'INVALID_RESPONSE', 'RUNTIME_UNAVAILABLE',
  'RESULT_EXPIRED', 'RESULT_TOO_LARGE', 'RESPONSE_TOO_LARGE', 'DRAFT_SAVE_FAILED'];
const lookupPending = (pending: ComposerSubmission) => callAgent('composer/receipt', {
  threadId: pending.threadId, requestId: pending.requestId,
  ...(pending.attachmentIds ? {} : {text: pending.text, ...submissionTarget(pending)}),
});

/**
 * The Panel's current source version once its last update has settled; an edit bound to an older
 * version would be refused as stale. Waits up to ~10 s for an update still being applied.
 */
async function settledSourceVersion(panelId: string): Promise<number> {
  for (let attempt = 0; attempt < 20; attempt++) {
    const detail = await getPanel(panelId);
    if (detail.updateReceipt?.outcome !== 'pending') return detail.panel.sourceVersion;
    await new Promise(resolve => setTimeout(resolve, 500));
  }
  throw new AgentGatewayError('The last Panel change is still being applied', 'PANEL_UPDATE_PENDING');
}

/** Shared across the controller's lifetimes, so a remount still opens recent conversations at once. */
const recentConversations = createRecentConversations();

export interface AgentControllerOptions {
  /** Which window shows this controller's conversation (src/hooks/agentSurface.ts); fixed for its lifetime. */
  surface?: AgentSurface;
}

export function useAgentController({surface = 'conversation'}: AgentControllerOptions = {}) {
  // The native singletons this controller may touch; bound once, as the surface never changes.
  const [host] = useState(() => bindAgentSurface(surface, {selectConversation, closeAgent, setHandoffCandidate, launchThreadId,
    launchPanelTarget, onOpenThread, watchConversationVisible, appState: AppState}));
  const [session, setSession] = useState<SessionView | null>(null);
  const [threads, setThreads] = useState<ThreadSummary[]>([]);
  const [workspaces, setWorkspaces] = useState<WorkspaceView[]>([]);
  const [selected, setSelected] = useState('');
  const [primaryThreadId, setPrimaryThreadId] = useState('');
  const [conversationKey, setConversationKey] = useState('new');
  const [optimisticSubmissions, setOptimisticSubmissions] = useState<OptimisticSubmission[]>([]);
  const visibleOptimisticSubmissions = useMemo(() => optimisticSubmissions.filter(request => request.threadId === selected), [optimisticSubmissions, selected]);
  const [draft, setDraft] = useState('');
  const [draftSnapshot, setDraftSnapshot] = useState<ComposerSnapshot>();
  const [loading, setLoading] = useState(true);
  const [restoring, setRestoring] = useState(true);
  const [pendingSubmission, setPendingSubmission] = useState<ComposerSubmission | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [draftError, setDraftError] = useState('');
  const [readError, setReadError] = useState('');
  const [selectionError, setSelectionError] = useState('');
  const [historyError, setHistoryError] = useState('');
  const [workspaceError, setWorkspaceError] = useState('');
  const [refreshRevision, setRefreshRevision] = useState(0);
  const [visible, setVisible] = useState(false);
  // Counts conversations opened from outside the chat (island, Feed, Panels), the current one
  // included, so the screen can leave Taku Home for the conversation it was asked to show.
  const [externalOpens, setExternalOpens] = useState(0);
  const locale = useLocales()[0]?.languageCode;
  const zh = locale === 'zh';
  const mounted = useRef(true), generation = useRef(0), actionRunning = useRef(false);
  const selectedRef = useRef(''), primaryThreadRef = useRef(''), draftRef = useRef(''), sessionRef = useRef<SessionView | null>(null), taskRef = useRef<Json>({});
  const streamRef = useRef({state: emptySessionStream(''), healthy: false, failed: false});
  const sidebandRef = useRef<Json>({});
  const [drafts] = useState(() => new Map<string, ComposerDraft>());
  const navigationWrites = useRef(Promise.resolve());
  const selectionWrites = useRef(Promise.resolve());
  const historyRevision = useRef(0);
  /** A conversation to open once the running action ends: a thread id, '' for a new one, null for none. */
  const pendingOpen = useRef<string | null>(null);
  const pendingTaskCreation = useRef<(() => void) | null>(null);
  const launchFailure = useRef<unknown>(null);
  /** Navigation context only: the panel whose original conversation this send continues. */
  const panelTarget = useRef<PanelTarget | null>(null);
  // The chat shows the attached panel (Figma 4-1); the ref stays the source the send path reads.
  const [attachedPanel, setAttachedPanel] = useState<PanelTarget | null>(null);
  const assignPanelTarget = useCallback((target: PanelTarget | null) => { panelTarget.current = target; setAttachedPanel(target); }, []);
  // Launches this screen has already continued: editing stays on that Panel, each further edit bound
  // to its current source version, until the user removes the chip or leaves the conversation.
  const continuedLaunches = useRef(new Set<string>());
  const [continuedLaunch, setContinuedLaunch] = useState('');
  const draftReady = useRef(false);
  // The screen's copy of draftReady, and whether the last restore failed rather than still running.
  const [draftAvailable, setDraftAvailable] = useState(false);
  const draftFailed = useRef(false);
  /**
   * Notices the gateway coming back (see gatewayRecovery): conversation reads succeeding again, the
   * session stream back after closing, a new broker epoch. Reads and the stream are tracked apart, so
   * one failing while the other works never looks like an outage ending over and over.
   */
  const recovery = useRef({reads: createRecoveryTracker(), stream: createRecoveryTracker()});
  const recoverRef = useRef<() => void>(() => {});
  const lastRecovery = useRef(0);
  const optimisticRef = useRef<OptimisticSubmission[]>([]);
  sessionRef.current = session;

  const updateOptimistic = useCallback((update: (requests: OptimisticSubmission[]) => OptimisticSubmission[]) => {
    const next = update(optimisticRef.current);
    if (next.length === optimisticRef.current.length && next.every((request, index) => request === optimisticRef.current[index])) return;
    optimisticRef.current = next;
    if (mounted.current) setOptimisticSubmissions(next);
  }, []);

  const reconcileOptimistic = useCallback((view: SessionView) => {
    updateOptimistic(requests => {
      const next = requests.map(request => request.threadId === view.id ? reconcileOptimisticSubmission(request, view) : request);
      const recovered = recoverQueuedSubmission(view, next);
      return recovered ? [...next, recovered] : next;
    });
  }, [updateOptimistic]);

  useEffect(() => {
    const waiting = optimisticSubmissions.filter(request => request.state === 'sending' || request.state === 'accepted');
    if (!waiting.length) return;
    const deadline = Math.min(...waiting.map(request => request.startedAt + FIRST_RESPONSE_TIMEOUT_MS));
    const timer = setTimeout(() => updateOptimistic(requests => requests.map(request =>
      reconcileOptimisticSubmission(request, sessionRef.current?.id === request.threadId ? sessionRef.current : null))), Math.max(0, deadline - Date.now()));
    return () => clearTimeout(timer);
  }, [optimisticSubmissions, updateOptimistic]);

  const message = useCallback((problem: unknown) => {
    const code = problem instanceof AgentGatewayError ? problem.code : '';
    const messages: Record<string, [string, string]> = {
      THREAD_UNAVAILABLE: ['This conversation is unavailable. Choose another conversation or try refreshing.', '此会话暂不可用，请刷新或选择其他会话。'],
      TURN_CHANGED: ['The turn has changed. Refresh before sending this requirement.', '当前轮次已变化，请刷新后再发送补充要求。'],
      THREAD_QUEUED: ['This conversation already has a queued task. Wait for it to start.', '此会话已有排队中的任务，请稍候。'],
      THREAD_BUSY: ['This conversation is already working. Refresh to add a requirement to its active turn.', '此会话正在执行，请刷新后向当前轮次补充要求。'],
      TURN_STARTED: ['The queued task has started. Refresh to stop the active turn.', '排队任务已开始执行，请刷新后停止当前轮次。'],
      BUSY: ['Agent is busy. Please try again.', 'Agent 正忙，请稍后重试。'],
      RUNTIME_UNAVAILABLE: ['The Agent service is unavailable. Open Settings to check the connection.', 'Agent 服务暂不可用，请打开设置检查连接。'],
      HISTORY_UNAVAILABLE: ['Conversation history could not refresh. Please try again.', '会话列表暂未刷新，请稍后重试。'],
      WORKSPACE_UNAVAILABLE: ['Workspace preview is temporarily unavailable.', '工作区预览暂不可用。'],
      DRAFT_RESTORE_UNAVAILABLE: ['Your saved draft could not be restored. Refresh before sending.', '暂时无法恢复已保存的草稿，请刷新后再发送。'],
      DRAFT_SAVE_UNAVAILABLE: ['Your draft could not be saved. Please try again.', '草稿暂时无法保存，请重试。'],
      DRAFT_REVISION_CONFLICT: ['The saved draft changed elsewhere. Your edits are still here. Review the other draft before sending.', '已保存的草稿在其他界面发生变化。此处的编辑仍保留，请核对另一份草稿后再发送。'],
      SCREENSHOT_UNAVAILABLE: ['The system did not supply a screen from before invocation. Reopen the assistant or disable screenshots in Composer tools. Your draft is preserved.', '系统未提供唤起前的屏幕。请重新唤起助手，或在输入工具中关闭截图。草稿已保留。'],
      DELIVERY_INTERRUPTED: ['The Agent restarted before this message was sent. Your draft is back; send it again.', 'Agent 在发送前重启，这条消息未送达。草稿已恢复，请重新发送。'],
      UNKNOWN_DELIVERY: ['Delivery is not confirmed. Your draft is saved; do not submit it as a new request.', '发送状态尚未确认。草稿已保存，请勿作为新请求重复提交。'],
      PENDING_DIFFERENT: ['A previous message still needs confirmation. Use “Retry original request”; your new draft will be retained.', '上一条消息尚未确认，请使用“重试原请求”。新的草稿会保留。'],
      QUEUED: ['Your message is queued. You can add a requirement once execution starts.', '消息正在排队，开始执行后可补充要求。'],
      NO_TURN: ['There is no active turn to stop.', '当前没有正在执行的轮次。'],
      TASK_FAILURE_CHANGED: ['The task has changed. Refresh before restoring its request.', '任务状态已变化，请刷新后再恢复原请求。'],
      DRAFT_NOT_EMPTY: ['Your newer draft has been kept. Save or clear it before restoring this request.', '已保留你正在编辑的新草稿，请先保存或清空，再恢复原请求。'],
      NO_FAILED_PROMPT: ['The original request is unavailable. Its failure record is still shown.', '原请求内容暂不可用，失败记录仍会保留显示。'],
      SOURCE_THREAD_NOT_FOUND: ['The panel\u2019s original conversation is unavailable. Open the panel from its list to check its source.', '该面板的原对话已不可用，请从面板列表检查其来源。'],
      SOURCE_CHANGED: ['The panel source changed before this request was sent. Open the panel again for its current source.', '发送前面板来源已变化，请重新打开面板以使用当前来源。'],
      SOURCE_UNAVAILABLE: ['The panel source is unavailable right now. Your text is kept.', '面板来源暂时不可用，内容已保留。'],
      PANEL_NOT_FOUND: ['This panel no longer exists. Reopen it from the Panels list.', '该面板已不存在，请从面板列表重新打开。'],
      PANEL_CONTRACT_MISMATCH: ['Update the Assistant to continue editing this panel.', '请更新 Assistant 后继续修改此面板。'],
      VERSION_CONFLICT: ['The panel changed on another surface. Review it before sending again.', '面板在另一个界面已变化，请核对后再发送。'],
      IDEMPOTENCY_CONFLICT: ['A different request already used this request ID. Start a new message.', '另一个请求已使用此请求 ID，请重新发送。'],
      ATTACHMENT_TOO_LARGE: ['Attachments must be at most 20 MB. Larger files were not added.', '附件不能超过 20 MB，过大的文件未添加。'],
      ATTACHMENT_LIMIT: ['A message can carry up to 8 attachments. The rest were not added.', '每条消息最多 8 个附件，其余未添加。'],
      CAMERA_PERMISSION_DENIED: ['Camera access is off. Allow it for Taku Agent in system settings to take a photo.', '相机权限已关闭。请在系统设置中允许 Taku Agent 使用相机后再拍照。'],
      ATTACHMENT_UNREADABLE: ['That file could not be read. Choose another file.', '无法读取该文件，请选择其他文件。'],
      ATTACHMENT_UNAVAILABLE: ['That attachment is no longer available. Add it again.', '该附件已不可用，请重新添加。'],
      PLUGIN_UNAVAILABLE: ['That plugin is not installed and enabled. Check it in Plugin Market.', '该插件未安装或未启用，请在插件市场中检查。'],
      PLUGIN_LIMIT: ['A message can use up to 4 plugins.', '每条消息最多使用 4 个插件。'],
      PANEL_UPDATE_PENDING: ['The last Panel change is still being applied. Send again in a moment.', '上一次面板修改仍在应用中，请稍后再发送。'],
      ATTACHMENT_ACCESS_DENIED: ['Taku could not get access to that file. Choose it again.', 'Taku 无法访问该文件，请重新选择。'],
      PICKER_UNAVAILABLE: ['The attachment picker could not open. Please try again.', '无法打开附件选择器，请重试。'],
      PICKER_BUSY: ['An attachment picker is already open.', '附件选择器已经打开。'],
    };
    return messages[code]?.[zh ? 1 : 0] || (zh ? '暂时无法连接 Agent。内容已保留，请重试。' : 'Could not reach Agent. Your content is retained; please try again.');
  }, [zh]);
  const messageRef = useRef(message);
  messageRef.current = message;

  const composer = useCallback((id: string) => {
    let slot = drafts.get(id);
    if (!slot) { slot = new ComposerDraft(id); drafts.set(id, slot); }
    return slot;
  }, [drafts]);

  const showDraft = useCallback((text: string) => {
    draftRef.current = text;
    setDraft(text);
  }, []);

  const saveDraft = useCallback(async (id: string, value: string) => {
    const slot = composer(id), ticket = generation.current;
    slot.setText(value);
    showDraft(value);
    try {
      const snapshot = await slot.flush();
      if (mounted.current && generation.current === ticket) {
        setDraftSnapshot(snapshot);
        setDraftError('');
      }
    } catch (problem) {
      if (mounted.current && generation.current === ticket) {
        if (isDraftRevisionConflict(problem)) { setDraftSnapshot(slot.snapshot); showDraft(slot.text); }
        const code = isDraftRevisionConflict(problem) ? 'DRAFT_REVISION_CONFLICT' : 'DRAFT_SAVE_UNAVAILABLE';
        setDraftError(messageRef.current(new AgentGatewayError('Draft save failed', code)));
      }
      throw problem;
    }
  }, [composer, showDraft]);

  const draftSelection = generation.current;
  const updateDraft = useCallback((value: string) => {
    if (!draftReady.current || actionRunning.current || generation.current !== draftSelection || selectedRef.current !== selected) return false;
    void saveDraft(selected, value).catch(() => {});
    return true;
  }, [draftSelection, saveDraft, selected]);

  const applyDictation = useCallback(async (value: string, expected: {threadId: string; revision: string; text: string}) => {
    if (!draftReady.current || actionRunning.current || generation.current !== draftSelection ||
        selectedRef.current !== expected.threadId || draftRef.current !== expected.text) return false;
    const slot = composer(expected.threadId);
    const applied = await slot.applyDictation(value, expected);
    if (mounted.current && generation.current === draftSelection) {
      setDraftSnapshot(slot.snapshot);
      showDraft(slot.text);
    }
    return applied;
  }, [composer, draftSelection, showDraft]);

  // The conversation Activity and the -1 page each keep their own copy of the native draft (src/hooks/agentSurface.ts):
  // coming back on screen, take the other surface's latest text instead of editing over a stale one (composerDraft refresh).
  useEffect(() => {
    if (!visible || !selected || !draftReady.current) return;
    const id = selected, ticket = generation.current, slot = composer(id);
    void slot.refresh().then(changed => {
      if (!changed || !mounted.current || generation.current !== ticket || selectedRef.current !== id) return;
      setDraftSnapshot(slot.snapshot);
      if (slot.text !== draftRef.current) showDraft(slot.text);
    }).catch(() => { /* The next save reads it again; a failed refresh changes nothing. */ });
  }, [visible, selected, composer, showDraft]);

  const syncNativeSelection = useCallback((id: string, ticket: number) => {
    const resume = navigationWrites.current.catch(() => {}).then(async () => {
      if (id && mounted.current && generation.current === ticket) await callAgent('resumeThread', {threadId: id});
    });
    navigationWrites.current = resume;
    return resume;
  }, []);

  const select = useCallback(async (id: string, preserveConversationKey = false) => {
    if (!mounted.current) return;
    if (panelTarget.current && panelTarget.current.originThreadId !== id) assignPanelTarget(null);
    if (Boolean(id) && id === selectedRef.current && sessionRef.current?.id === id && draftReady.current && !draftFailed.current && !panelTarget.current) {
      setError('');
      setRefreshRevision(value => value + 1);
      return;
    }
    const ticket = ++generation.current;
    const slot = composer(id);
    draftReady.current = false; draftFailed.current = false; setDraftAvailable(false); setRestoring(true); setPendingSubmission(null);
    selectedRef.current = id;
    // Live-OS state cell session/current (src/state/restoreContract.ts): a restart comes back to this conversation.
    stateHandles.place()?.conversationSelected(id, host.remembersSelection);
    if (!preserveConversationKey) setConversationKey(id || 'new');
    streamRef.current = {state: emptySessionStream(id), healthy: false, failed: false};
    sidebandRef.current = {};
    setSelected(id); setSession(null); sessionRef.current = null; taskRef.current = {};
    // Reopening the already-selected thread also invalidates the previous polling ticket.
    setRefreshRevision(value => value + 1);
    setWorkspaces([]); setWorkspaceError(''); setError(''); setReadError(''); setSelectionError(''); setLoading(Boolean(id));
    setDraftError('');
    showDraft(slot.text);
    setDraftSnapshot(undefined);
    // Native settings and the frontend keep the same selected conversation.
    // A slow earlier resume must finish before a later selection writes the preference.
    void syncNativeSelection(id, ticket).catch(e => {
      if (mounted.current && generation.current === ticket) setSelectionError(messageRef.current(e));
    });
    const isCurrent = () => mounted.current && generation.current === ticket;
    await readCurrent({
      isCurrent,
      read: async () => {
        selectionWrites.current = selectionWrites.current.catch(() => {}).then(async () => {
          if (isCurrent() && host.remembersSelection) await AsyncStorage.setItem(SELECTED, id);
        });
        await selectionWrites.current;
        const [restored, stored] = await Promise.all([slot.restore(), id ? AsyncStorage.getItem(pendingKey(id)) : Promise.resolve(null)]);
        const pendingValue = stored ?? (slot.snapshot?.pending ? JSON.stringify(slot.snapshot.pending) : null);
        if (!pendingValue) return [restored, null] as const;
        try {
          const pending = JSON.parse(pendingValue) as ComposerSubmission;
          if (pending.threadId !== id) return [restored, stored] as const;
          const receipt = await lookupPending(pending);
          const remove = async () => {
            if (await AsyncStorage.getItem(pendingKey(id)) === stored) await AsyncStorage.removeItem(pendingKey(id));
          };
          if (pending.attachmentIds && (isAcceptedReceipt(pending, receipt) || isNotSentReceipt(pending, receipt)))
            await callAgent('composer/settle', {threadId: id, requestId: pending.requestId});
          if (isAcceptedReceipt(pending, receipt)) {
            if (pending.panel?.launchId) await consumePanelLaunch(pending.panel.launchId);
            if (pending.attachmentIds) { await slot.restore(); await remove(); }
            else await slot.retireAccepted(pending, remove);
            return [restored, null] as const;
          }
          if (isNotSentReceipt(pending, receipt)) {
            await remove();
            if (!pending.attachmentIds) await slot.restore();
            return [restored, null] as const;
          }
        } catch { /* Preserve the pending content until its receipt can be read. */ }
        return [restored, pendingValue] as const;
      },
      accept: ([restoredDraft, pendingValue]) => {
        if (pendingValue) {
          try {
            const pending = JSON.parse(pendingValue) as ComposerSubmission;
            if (pending.threadId === id && typeof pending.text === 'string' && typeof pending.requestId === 'string') {
              const gatewayPending = slot.snapshot?.pending;
              if (gatewayPending?.requestId === pending.requestId) pending.text = gatewayPending.text;
              setPendingSubmission(pending);
              updateOptimistic(requests => requests.some(request => request.requestId === pending.requestId) ? requests
                : [...requests, {...beginOptimisticSubmission(asChatSubmission(pending), null), startedAt: pending.startedAt || Date.now(),
                  baselineBlockIds: pending.baselineBlockIds || [], baselineTurnIds: pending.baselineTurnIds || [],
                  correlationPending: !pending.baselineBlockIds, state: 'failed', errorKey: 'replyFailed', deliveryUnconfirmed: true,
                  error: messageRef.current(new AgentGatewayError('Unconfirmed delivery', 'UNKNOWN_DELIVERY'))}]);
              // The pending-send card is where this is said (once), with Check delivery beside it.
            }
          } catch { setError(messageRef.current(new AgentGatewayError('Unconfirmed delivery', 'UNKNOWN_DELIVERY'))); }
        }
        // A pending send already shows as its message: the composer does not hold a second copy of it.
        const pendingText = (() => { try { return pendingValue ? string(JSON.parse(pendingValue).text).trim() : ''; } catch { return ''; } })();
        showDraft(pendingText && slot.text.trim() === pendingText ? '' : slot.text);
        setDraftSnapshot(slot.snapshot);
        if (restoredDraft.saveError) setDraftError(messageRef.current(restoredDraft.saveError));
        draftReady.current = true;
        setDraftAvailable(true);
      },
      // A missing receipt read must never enable a new request ID. Release the spinner, keep Send guarded.
      reject: () => {
        draftFailed.current = true;
        setError(messageRef.current(new AgentGatewayError('Draft restore failed', 'DRAFT_RESTORE_UNAVAILABLE')));
      },
      settled: () => setRestoring(false),
    });
  }, [assignPanelTarget, composer, host, showDraft, syncNativeSelection, updateOptimistic]);

  /**
   * Records TAKU's own thread. '' is recorded too (as NO_PRIMARY_THREAD): it says TAKU was started
   * afresh and has no thread until its next first message creates one, which a restart must not
   * mistake for a device that never had a main conversation.
   */
  const persistPrimaryThread = useCallback((id: string) => {
    primaryThreadRef.current = id;
    if (mounted.current) setPrimaryThreadId(id);
    void AsyncStorage.setItem(PRIMARY_THREAD, id || NO_PRIMARY_THREAD).catch(() => {});
    // The assistant's record is the one Home's bottom entry and the side-key overlay follow (BUG-0063).
    void callAgent('setMainThread', {threadId: id}).catch(() => {});
  }, []);

  /**
   * TAKU's conversation as Home or an agent may have set it since (the bottom entry claims TAKU's
   * new conversation when it has none): followed here without writing it back.
   */
  const followMainThread = useCallback((listed: readonly ThreadSummary[]) => {
    void readMainThread().then(main => {
      if (typeof main !== 'string' || !mounted.current || main === primaryThreadRef.current) return;
      if (main && !listed.some(thread => thread.id === main)) return;
      primaryThreadRef.current = main;
      setPrimaryThreadId(main);
      void AsyncStorage.setItem(PRIMARY_THREAD, main || NO_PRIMARY_THREAD).catch(() => {});
    });
  }, []);

  const loadThreads = useCallback(async () => {
    const ticket = ++historyRevision.current;
    try {
      const result = projectThreads(await callAgent('listThreads'));
      if (mounted.current && historyRevision.current === ticket) { setThreads(result); setHistoryError(''); followMainThread(result); }
      return result;
    } catch (problem) {
      if (mounted.current && historyRevision.current === ticket)
        setHistoryError(messageRef.current(new AgentGatewayError('History list unavailable', 'HISTORY_UNAVAILABLE')));
      throw problem;
    }
  }, [followMainThread]);

  /** Reads the conversation list again; stable, so a view may call it from an effect. */
  const refreshThreads = useCallback(() => { void loadThreads().catch(() => {}); }, [loadThreads]);

  /**
   * The open conversation is read once the user has it on screen with no turn running: on opening
   * it, and again each time a reply finishes while they watch. The broker keeps the mark
   * (`markThreadRead`), so the sidebar's unread dot and an agent's `threads/list` agree.
   */
  const readMark = useRef('');
  const readThread = session && session.id === selected && session.ready && !session.running ? selected : '';
  const readTurn = session?.turnIds.at(-1) ?? '';
  useEffect(() => {
    if (!visible || !readThread) return;
    const key = `${readThread}/${readTurn}`;
    if (readMark.current === key) return;
    readMark.current = key;
    setThreads(rows => rows.some(row => row.id === readThread && row.unread)
      ? rows.map(row => row.id === readThread ? {...row, unread: false} : row) : rows);
    void callAgent('markThreadRead', {threadId: readThread}).catch(() => { if (readMark.current === key) readMark.current = ''; });
  }, [visible, readThread, readTurn]);

  // Back is owned by the conversation screen (chat/chatBack.ts); this is its last step, from the list.
  const hide = useCallback(() => {
    const saved = draftReady.current ? composer(selectedRef.current).flush() : Promise.resolve();
    void saved.catch(() => {}).then(() => host.closeAgent()).catch(e => {
      if (mounted.current) setError(messageRef.current(e));
    });
  }, [composer, host]);

  // Native reads this when the chat stops: a running turn goes to the island (BUG-0027).
  // The chat's own message row exists from the tap, so leaving right after Send still hands off.
  // Remember each conversation's latest rows (the read and the stream refresh them in the background).
  useEffect(() => { rememberConversation(recentConversations, selected, session); }, [session, selected]);

  const candidate = handoffCandidate(selected, session, pendingSubmission?.threadId ?? null, optimisticSubmissions);
  const handoffThread = candidate?.threadId ?? '', handoffTurn = candidate?.turnId ?? '', handoffTask = candidate?.taskId ?? '';
  const handoffKnown = candidate?.knownTurnIds ? JSON.stringify(candidate.knownTurnIds) : '';
  const handoffSending = sendInFlight(selected, optimisticSubmissions);
  useEffect(() => {
    host.setHandoffCandidate({threadId: handoffThread, turnId: handoffTurn, taskId: handoffTask, knownTurnIds: handoffKnown, sending: handoffSending});
  }, [host, handoffThread, handoffTurn, handoffTask, handoffKnown, handoffSending]);
  useEffect(() => () => host.setHandoffCandidate({threadId: '', turnId: '', taskId: '', knownTurnIds: '', sending: false}), [host]);

  useEffect(() => {
    mounted.current = true;
    const visibility = host.watchVisible(setVisible);
    const openListener = host.onOpenThread((id, target, problem) => {
      setExternalOpens(count => count + 1);
      if (problem) {
        launchFailure.current = problem;
        setError(messageRef.current(problem));
        return;
      }
      launchFailure.current = null;
      const sameLoadedThread = Boolean(id) && id === selectedRef.current && sessionRef.current?.id === id && draftReady.current && !draftFailed.current;
      assignPanelTarget(target);
      if (sameLoadedThread && !target) {
        setError('');
        setRefreshRevision(value => value + 1);
        return;
      }
      if (actionRunning.current) pendingOpen.current = id;
      else void select(id).catch(e => { if (mounted.current && selectedRef.current === id) setError(messageRef.current(e)); });
    });
    const initialGeneration = generation.current;
    void (async () => {
      try {
        const target = await host.launchPanelTarget();
        if (!mounted.current || generation.current !== initialGeneration) return;
        assignPanelTarget(target);
        const explicitRoute = panelTarget.current?.originThreadId || host.launchThreadId();
        const [recordedPrimary, legacySelected, sharedPrimary] = await Promise.all([
          AsyncStorage.getItem(PRIMARY_THREAD),
          AsyncStorage.getItem(SELECTED),
          readMainThread(),
        ]);
        // null: never recorded (an upgrade). '': TAKU was started afresh and has no thread yet.
        // The assistant's record (shared with Home and the side key) wins; this app's own copy
        // only carries an older install's TAKU over, and is written there once resolved.
        const localPrimary = recordedPrimary === NO_PRIMARY_THREAD ? '' : recordedPrimary;
        const storedPrimary = typeof sharedPrimary === 'string' ? sharedPrimary : localPrimary;
        if (sharedPrimary === null && localPrimary !== null) void callAgent('setMainThread', {threadId: localPrimary}).catch(() => {});
        if (!mounted.current || generation.current !== initialGeneration) return;
        if (storedPrimary) {
          primaryThreadRef.current = storedPrimary;
          setPrimaryThreadId(storedPrimary);
        }
        // After a reload or a process death the conversation that was open wins over the stored main one.
        const preferred = explicitRoute || stateHandles.place()?.restoredConversation(host.remembersSelection) || storedPrimary || '';
        if (preferred) {
          await restoreConversation({
            preferred,
            list: async () => {
              const items = await loadThreads();
              if (mounted.current && !primaryThreadRef.current && items.length) {
                const decision = resolveSingleChatStartup({
                  explicitRouteId: explicitRoute,
                  storedPrimaryId: storedPrimary,
                  legacySelectedId: legacySelected,
                  threads: items,
                });
                if (decision.primaryThreadId) persistPrimaryThread(decision.primaryThreadId);
              }
              return items;
            },
            select,
            isCurrent: () => mounted.current && generation.current === initialGeneration,
            onListError: () => { /* The history index owns its separate error state. */ },
          });
          return;
        }
        let items: ThreadSummary[] = [];
        try { items = await loadThreads(); } catch { /* The history index owns its separate error state. */ }
        if (!mounted.current || generation.current !== initialGeneration) return;
        const decision = resolveSingleChatStartup({
          explicitRouteId: explicitRoute,
          storedPrimaryId: storedPrimary,
          legacySelectedId: legacySelected,
          threads: items,
        });
        if (decision.primaryThreadId) persistPrimaryThread(decision.primaryThreadId);
        await select(decision.targetThreadId);
      } catch (problem) {
        if (mounted.current && generation.current === initialGeneration) {
          setError(messageRef.current(problem));
          launchFailure.current = problem;
          setLoading(false); setRestoring(false);
        }
      }
    })();
    return () => {
      mounted.current = false;
      // This is a request-generation counter, not a rendered node reference.
      // eslint-disable-next-line react-hooks/exhaustive-deps
      ++generation.current;
      visibility.remove(); openListener.remove();
    };
    // Locale changes do not recreate the session or discard a draft.
  }, [assignPanelTarget, host, loadThreads, persistPrimaryThread, select]);

  useEffect(() => {
    if (!selected || !visible) return;
    let cancelled = false, retry: ReturnType<typeof setTimeout> | undefined;
    let subscription: {remove(): void} | undefined, failures = 0, cursorChecked = false;
    const ticket = generation.current;
    const isCurrent = () => !cancelled && mounted.current && generation.current === ticket;
    const reconnect = (lost = true) => {
      subscription?.remove(); subscription = undefined;
      streamRef.current.healthy = false;
      // A closed or failed stream counts as an outage; a resync the broker asked for does not.
      if (lost) recovery.current.stream.read(false);
      streamRef.current.failed = failures >= 3 && Boolean(streamRef.current.state.brokerEpoch);
      if (streamRef.current.failed) setReadError(messageRef.current(new AgentGatewayError('Session stream unavailable', 'RUNTIME_UNAVAILABLE')));
      if (isCurrent()) retry = setTimeout(connect, Math.min(5000, 250 * 2 ** Math.min(failures++, 4)));
    };
    const connect = () => {
      if (!isCurrent()) return;
      try {
        subscription = subscribeSession(selected, streamCursor(streamRef.current.state), batch => {
          if (!isCurrent()) return;
          const before = streamRef.current.state;
          const next = batch.requiresResync ? {...before, needsResync: true, ready: false}
            : reduceSessionBatch(before, batch.events);
          sidebandRef.current = reconcileStreamHistory(before, next, sidebandRef.current);
          streamRef.current = {state: next, healthy: next.ready && !next.needsResync && !batch.closed, failed: false};
          if (next.needsResync) { reconnect(false); return; }
          // Live-OS state cell stream/<session>: a first snapshot behind what the previous generation showed recovers.
          if (next.ready) {
            if (!cursorChecked) {
              cursorChecked = true;
              if (streamRegressed(stateHandles.keeper()?.takeStream(selected) ?? null, next.brokerEpoch, next.seq)) recoverRef.current();
            }
            stateHandles.keeper()?.streamApplied(selected, next.brokerEpoch, next.seq);
          }
          // A new broker epoch (the broker restarted) or a stream back after failing: recover.
          if (next.ready && (recovery.current.stream.epoch(next.brokerEpoch) || streamRef.current.healthy && recovery.current.stream.read(true))) recoverRef.current();
          if (next.ready && next.revision !== before.revision) {
            const view = retainSessionBlocks(projectSession(streamSessionRoot(next, sidebandRef.current)), sessionRef.current);
            reconcileOptimistic(view);
            sessionRef.current = view; setSession(view); setLoading(false);
          }
          if (next.ready && batch.events.length) {
            failures = 0;
            if (record(sidebandRef.current.native).ready === true) setReadError('');
          }
          if (batch.closed) reconnect();
        });
      } catch { reconnect(); }
    };
    connect();
    return () => {
      cancelled = true;
      if (retry) clearTimeout(retry);
      subscription?.remove();
      streamRef.current.healthy = false;
    };
  }, [selected, visible, refreshRevision, reconcileOptimistic]);

  useEffect(() => {
    if (!selected || !visible) return;
    let cancelled = false, timer: ReturnType<typeof setTimeout> | undefined;
    let cacheFirst = true, hydrate = true, failures = 0;
    const ticket = generation.current;
    const isCurrent = () => !cancelled && mounted.current && generation.current === ticket;
    const poll = async () => {
      const first = cacheFirst;
      await readCurrent({
        isCurrent,
        read: async () => {
          const readOptions = sessionReadOptions({attached: Boolean(streamRef.current.state.brokerEpoch),
            streamFailed: streamRef.current.failed, sideband: sidebandRef.current, cacheFirst,
            hydrate: hydrate || !(sessionRef.current?.historyComplete || sessionRef.current?.knownEmpty),
            ready: sessionRef.current?.ready === true, running: sessionRef.current?.running === true});
          const streamBeforeRead = streamRef.current.state;
          const result = await callAgent('readSession', {threadId: selected, ...readOptions});
          if (record(result.thread).id !== selected) throw new AgentGatewayError('Session identity changed', 'THREAD_UNAVAILABLE');
          return {result, streamBeforeRead};
        },
        accept: ({result, streamBeforeRead}) => {
          cacheFirst = false;
          failures = 0;
          if (recovery.current.reads.read(true)) recoverRef.current();
          // A status-only response never replaces history, even if the pipe closed in flight.
          const previous = sidebandRef.current;
          sidebandRef.current = result.statusOnly === true ? {...previous, task: result.task, request: result.request, runtime: result.runtime, ...result, thread: previous.thread} : result;
          taskRef.current = record(result.task);
          const stream = streamRef.current;
          // A full read that began before a broker restart cannot reintroduce the old
          // generation's completeness proof after the new empty snapshot arrived.
          sidebandRef.current = reconcileStreamHistory(streamBeforeRead, stream.state, sidebandRef.current);
          const root = sessionRootForDisplay(stream.state, sidebandRef.current);
          const next = retainSessionBlocks(projectSession(root), sessionRef.current);
          reconcileOptimistic(next);
          hydrate = !(next.historyComplete || next.knownEmpty);
          sessionRef.current = next;
          setSession(next);
          if (next.ready) setSelectionError('');
          setReadError(next.ready && !stream.failed ? '' : messageRef.current(new AgentGatewayError('Runtime unavailable', 'RUNTIME_UNAVAILABLE')));
        },
        reject: problem => {
          ++failures;
          // A full gateway (BUSY) is not an outage; anything else (provider gone, runtime down) is.
          if (!(problem instanceof AgentGatewayError && problem.code === 'BUSY')) recovery.current.reads.read(false);
          setReadError(messageRef.current(problem));
        },
        settled: () => setLoading(false),
      });
      if (isCurrent()) timer = setTimeout(poll, failures ? Math.min(15000, 2500 * failures)
        : first && !cacheFirst && hydrate && sessionRef.current?.ready ? 0 : sessionRef.current?.running ? 1000 : 3500);
    };
    void poll();
    return () => { cancelled = true; if (timer) clearTimeout(timer); };
  }, [selected, visible, refreshRevision, reconcileOptimistic]);

  useEffect(() => {
    if (!selected || !visible) return;
    let cancelled = false, timer: ReturnType<typeof setTimeout> | undefined, failures = 0;
    const ticket = generation.current;
    const isCurrent = () => !cancelled && mounted.current && generation.current === ticket;
    const poll = async () => {
      await readCurrent({
        isCurrent,
        read: async () => projectWorkspaces(await callAgent('getWorkspaces', {threadId: selected})),
        accept: screens => {
          failures = 0;
          setWorkspaces(screens.filter(screen => screen.threadId === selected));
          setWorkspaceError('');
        },
        reject: () => {
          ++failures;
          setWorkspaces([]);
          setWorkspaceError(messageRef.current(new AgentGatewayError('Workspace unavailable', 'WORKSPACE_UNAVAILABLE')));
        },
      });
      // One catalog read at a time. Chat/history latency cannot delay the five-second preview lease.
      if (isCurrent()) timer = setTimeout(poll, failures ? Math.min(15000, 2500 * failures) : 1000);
    };
    void poll();
    return () => { cancelled = true; if (timer) clearTimeout(timer); };
  }, [selected, visible, refreshRevision]);

  /**
   * One user action at a time. [quiet] runs (recovery checks nobody tapped) leave the error banner
   * alone. An unconfirmed send is reported by its pending-send card, never also by the banner.
   */
  const run = useCallback(async (operation: () => Promise<void>, quiet = false) => {
    if (actionRunning.current) return;
    actionRunning.current = true; setBusy(true); if (!quiet) setError('');
    try { await operation(); }
    catch (e) {
      if (mounted.current) {
        if (!quiet && !(e instanceof DeliveryUnconfirmed)) setError(message(e));
        if (e instanceof AgentGatewayError && ['TURN_STARTED', 'THREAD_BUSY', 'THREAD_QUEUED'].includes(e.code)) setRefreshRevision(v => v + 1);
      }
    }
    finally {
      actionRunning.current = false;
      if (mounted.current) {
        setBusy(false);
        const id = pendingOpen.current; pendingOpen.current = null;
        const createTask = pendingTaskCreation.current; pendingTaskCreation.current = null;
        if (id === '') host.selectConversation(null);
        if (id !== null) void select(id).catch(e => { if (selectedRef.current === id) setError(messageRef.current(e)); });
        else createTask?.();
      }
    }
  }, [host, message, select]);

  /**
   * Draft actions need the restored draft. Without it they stop before run(), which clears the
   * error: a failed restore keeps its message instead of vanishing while nothing happens, which
   * also uncovered the older error under it (BUG-0058).
   */
  const draftBlocked = useCallback(() => {
    if (draftReady.current) return false;
    if (draftFailed.current && mounted.current) setError(messageRef.current(new AgentGatewayError('Draft restore failed', 'DRAFT_RESTORE_UNAVAILABLE')));
    return true;
  }, []);

  const changeAttachments = useCallback((operation: (draft: ComposerSnapshot) => Promise<ComposerSnapshot | null>) => draftBlocked() ? Promise.resolve() : run(async () => {
    if (!draftReady.current) return;
    const id = selectedRef.current, ticket = generation.current, slot = composer(id);
    try { await slot.mutate(operation); }
    catch (problem) {
      if (isDraftRevisionConflict(problem)) await slot.restore();
      throw problem;
    } finally {
      if (mounted.current && generation.current === ticket) { setDraftSnapshot(slot.snapshot); showDraft(slot.text); }
    }
  }), [composer, draftBlocked, run, showDraft]);

  const pickAttachment = useCallback(async (kind: ComposerPickerKind) => {
    let refused = '';
    await changeAttachments(async snapshot => {
      const result = await pickComposerAttachment(kind, snapshot.threadId, snapshot.revision);
      if (result === null) return null;
      if (!result.ok) throw new AgentGatewayError(result.message || result.code, result.code);
      refused = result.partial ?? '';
      return parseComposerSnapshot(result.result, snapshot.threadId);
    });
    // Some of a multiple selection was attached; say why the rest was not.
    if (refused && mounted.current) setError(messageRef.current(new AgentGatewayError(refused, refused)));
  }, [changeAttachments]);

  useEffect(() => {
    // The picker outlived the screen that opened it; show the draft the selection went into.
    const subscription = onComposerAttachment(threadId => {
      if (threadId !== selectedRef.current || !draftReady.current) return;
      const ticket = generation.current, slot = composer(threadId);
      void slot.restore().then(() => {
        if (mounted.current && generation.current === ticket) { setDraftSnapshot(slot.snapshot); showDraft(slot.text); }
      }, () => {});
    });
    return () => subscription.remove();
  }, [composer, showDraft]);

  const removeAttachment = useCallback((attachmentId: string) => changeAttachments(async ({threadId, revision}) =>
    parseComposerSnapshot(await callAgent('composer/removeAttachment', {threadId, expectedRevision: revision, attachmentId}), threadId)), [changeAttachments]);
  // Plugins picked with `@` live in the native draft beside its attachments, so an agent reads
  // and changes the same selection the chip shows.
  // A plugin chip changes while the user types: it goes through the draft's own queue, never the
  // busy action lock, so the input stays editable and keeps the keyboard (issue #52 item 2).
  const changePlugins = useCallback(async (operation: (draft: ComposerSnapshot) => Promise<ComposerSnapshot | null>) => {
    if (!draftReady.current || actionRunning.current) return;
    const id = selectedRef.current, ticket = generation.current, slot = composer(id);
    try { await slot.mutate(operation); }
    catch (problem) {
      if (isDraftRevisionConflict(problem)) await slot.restore().catch(() => {});
      if (mounted.current) setError(messageRef.current(problem));
    } finally {
      if (mounted.current && generation.current === ticket) { setDraftSnapshot(slot.snapshot); showDraft(slot.text); }
    }
  }, [composer, showDraft]);
  const addPlugin = useCallback((pluginId: string) => changePlugins(async ({threadId, revision}) =>
    parseComposerSnapshot(await callAgent('composer/plugin/add', {threadId, expectedRevision: revision, pluginId}), threadId)), [changePlugins]);
  const removePlugin = useCallback((pluginId: string) => changePlugins(async ({threadId, revision}) =>
    parseComposerSnapshot(await callAgent('composer/plugin/remove', {threadId, expectedRevision: revision, pluginId}), threadId)), [changePlugins]);
  // A quote (long press → Quote) is draft state like a plugin chip, through the same queue.
  const setQuote = useCallback((quote: ComposerQuote) => changePlugins(async ({threadId, revision}) =>
    parseComposerSnapshot(await callAgent('composer/quote/set', {threadId, expectedRevision: revision, quote}), threadId)), [changePlugins]);
  const clearQuote = useCallback(() => changePlugins(async ({threadId, revision, quote}) => quote
    ? parseComposerSnapshot(await callAgent('composer/quote/clear', {threadId, expectedRevision: revision}), threadId) : null), [changePlugins]);

  const create = useCallback(async (move?: {revision: string; requestId: string}, asIndependentTask = false) => {
    const result = await callAgent('createThread');
    const id = string(record(result.thread).id);
    if (!id) throw new AgentGatewayError('Missing session ID');
    if (shouldClaimPrimaryThread(primaryThreadRef.current, asIndependentTask)) {
      persistPrimaryThread(id);
    }
    const draft = move ? await composer('').move(move.revision, id) : null;
    if (move) updateOptimistic(requests => requests.map(request => request.requestId === move.requestId ? {...request, threadId: id} : request));
    await select(id, Boolean(move));
    // Native follows the created conversation (intent, launch route, island reclaim), as for any selection.
    if (selectedRef.current === id) host.selectConversation(id);
    void loadThreads().catch(() => {});
    return {id, draft};
  }, [composer, host, loadThreads, persistPrimaryThread, select, updateOptimistic]);

  const deliver = useCallback(async (pending: ComposerSubmission, lookupOnly = false) => {
    const id = pending.threadId, ticket = generation.current;
    const isCurrent = () => mounted.current && generation.current === ticket && selectedRef.current === id;
    const params = {threadId: id, requestId: pending.requestId};
    const submitOnce = async (): Promise<Json> => {
      try {
        return await callAgent('composer/submit', {...params, ...submissionTarget(pending), revision: pending.draftRevision, attachmentIds: pending.attachmentIds,
          ...(pending.pluginIds?.length ? {pluginIds: pending.pluginIds} : {}), ...(pending.quoteId ? {quoteId: pending.quoteId} : {})});
      } catch (failure) {
        const receipt = await lookupPending(pending);
        // The gateway answered with a refusal and holds no reservation: whatever the reason
        // (busy, a stale draft or panel, an unavailable model), the request was not sent. A
        // transport failure proves nothing, since the submission may still be reserved after the
        // lookup; it stays unconfirmed, and retrying resubmits it under the same request ID.
        if (receipt.state === 'missing' && failure instanceof AgentGatewayError && /^[A-Z][A-Z_]{2,80}$/.test(failure.code)
            && !deliveryMayBeUnknown.includes(failure.code))
          return {...params, state: 'notSent', code: failure.code};
        return receipt;
      }
    };
    let receipt = lookupOnly ? await lookupPending(pending) : await submitOnce();
    // The gateway never reserved this composer request. Its request ID makes the submission
    // idempotent, so sending it again settles it instead of leaving it unconfirmed forever.
    if (lookupOnly && receipt.state === 'missing' && pending.attachmentIds) receipt = await submitOnce();
    if (isNotSentReceipt(pending, receipt)) {
      updateOptimistic(requests => requests.map(request => request.requestId === pending.requestId
        ? {...request, state: 'failed', nonDeliverable: true, errorKey: 'replyFailed', errorCode: undefined,
          error: messageRef.current(new AgentGatewayError('Request was not submitted', string(receipt.code)))} : request));
      if (pending.attachmentIds) {
        try { await callAgent('composer/settle', params); }
        catch (error) { if (!(error instanceof AgentGatewayError) || error.code !== 'REQUEST_UNAVAILABLE') throw error; }
      }
      await AsyncStorage.removeItem(pendingKey(id));
      if (!pending.attachmentIds) {
        const slot = composer(id);
        await slot.restore();
        if (isCurrent()) { showDraft(slot.text); setDraftSnapshot(slot.snapshot); }
      }
      if (isCurrent()) setPendingSubmission(null);
      throw new RequestNotSubmitted('Request was not submitted', string(receipt.code));
    }
    if (!isAcceptedReceipt(pending, receipt)) throw new AgentGatewayError('Unknown delivery', 'UNKNOWN_DELIVERY');
    if (pending.action === 'continue') {
      const continuation = string(receipt.taskId);
      if (isCurrent() && continuation && sessionRef.current?.taskFailure && sessionRef.current.taskId !== continuation) {
        sidebandRef.current = continuedSessionRoot(sidebandRef.current, continuation);
        taskRef.current = record(sidebandRef.current.task);
        const next = retainSessionBlocks(projectSession(sessionRootForDisplay(streamRef.current.state, sidebandRef.current)), sessionRef.current);
        sessionRef.current = next;
        setSession(next);
      }
      const launchId = pending.panel!.launchId;
      await consumePanelLaunch(launchId);
      continuedLaunches.current.add(launchId);
      setContinuedLaunch(launchId);
    }
    updateOptimistic(requests => requests.map(request => request.requestId === pending.requestId
      ? reconcileOptimisticSubmission(acceptOptimisticReceipt(request, receipt), sessionRef.current) : request));
    const slot = composer(id);
    if (pending.attachmentIds) {
      await callAgent('composer/settle', params);
      await slot.restore();
      await AsyncStorage.removeItem(pendingKey(id));
    } else await slot.retireAccepted(pending, () => AsyncStorage.removeItem(pendingKey(id)));
    if (isCurrent()) {
      setPendingSubmission(null);
      showDraft(slot.text);
      setDraftSnapshot(slot.snapshot);
    }
    setRefreshRevision(v => v + 1);
    void loadThreads().catch(() => {});
  }, [composer, loadThreads, showDraft, updateOptimistic]);

  const submit = useCallback(async (text: string) => {
    if (launchFailure.current) throw launchFailure.current;
    if (!draftReady.current) return;
    if ((!text && !composer(selectedRef.current).snapshot?.attachments.length) || text.length > 16000) return;
    let id = selectedRef.current;
    const current = sessionRef.current;
    const existingPending = pendingSubmission?.threadId === id ? pendingSubmission : null;
    if (existingPending && existingPending.text !== text) throw new AgentGatewayError('Pending message differs', 'PENDING_DIFFERENT');
    if (!existingPending && ['queued', 'running'].includes(string(taskRef.current.state)) && !current?.activeTurnId)
      throw new AgentGatewayError('Task is queued', 'QUEUED');
    if (!existingPending && !current?.activeTurnId && optimisticRef.current.some(request => request.threadId === id
      && (request.state === 'sending' || request.state === 'accepted' || request.state === 'timedOut')))
      throw new AgentGatewayError('Task is queued', 'QUEUED');
    // A message accepted into the conversation's queue (waiting for the running turn) does not hold the next one back.
    if (!existingPending && optimisticRef.current.some(request => request.threadId === id && !request.userBlockId
      && !request.nonDeliverable && !['failed', 'stopped'].includes(request.state) && !(waitingInQueue(request) && request.taskId)))
      throw new AgentGatewayError('Previous message is awaiting its native record', 'QUEUED');
    if (panelTarget.current && isPanelLaunchConsumed(panelTarget.current.launchId) && !continuedLaunches.current.has(panelTarget.current.launchId))
      assignPanelTarget(null);
    const target = panelTarget.current;
    const continuing = !!target && !!id && target.originThreadId === id && !existingPending;
    let pending: ComposerSubmission = existingPending || {threadId: id, text, requestId: newRequestId(),
      action: continuing ? 'continue' : current?.activeTurnId ? 'steer' : 'sendMessage',
      ...(continuing && target ? {panel: {panelId: target.panelId, expectedSourceVersion: target.sourceVersion, launchId: target.launchId}} : {}),
      ...(!continuing && current?.activeTurnId ? {expectedTurnId: current.activeTurnId} : {})};
    const requestId = pending.requestId;
    // The quote the composer shows now is the one this send carries (its id is fixed after the flush).
    const draftQuote = composer(id).snapshot?.quote;
    const sendingQuote = !existingPending && draftQuote ? {kind: draftQuote.kind, id: draftQuote.id, text: draftQuote.text, ...(draftQuote.title ? {title: draftQuote.title} : {})} : undefined;
    if (!existingPending) {
      const optimistic = beginOptimisticSubmission(asChatSubmission(pending), current);
      pending = {...pending, startedAt: optimistic.startedAt, baselineBlockIds: optimistic.baselineBlockIds, baselineTurnIds: optimistic.baselineTurnIds};
    }
    // Publish both chat rows before the first storage, thread-creation or gateway await.
    updateOptimistic(requests => {
      const previous = requests.find(request => request.requestId === requestId);
      return previous ? requests.map(request => request === previous
        ? {...request, state: 'sending', startedAt: Date.now(), error: undefined, errorCode: undefined, errorKey: undefined} : request)
        : [...requests, {...beginOptimisticSubmission(asChatSubmission(pending), current), ...(sendingQuote ? {quote: sendingQuote} : {})}];
    });
    let deliveryAttempted = false, cleared = false;
    try {
      let sentDraft: ComposerSnapshot | null = await composer(id).flush();
      setDraftError('');
      if (!id) ({id, draft: sentDraft} = await create({revision: sentDraft.revision, requestId}));
      pending = {...pending, threadId: id};
      if (!existingPending) {
        if (!sentDraft || sentDraft.text.trim() !== text) throw new AgentGatewayError('Draft changed before submission', 'DRAFT_REVISION_CONFLICT');
        pending.draftRevision = sentDraft.revision;
        pending.attachmentIds = sentDraft.attachments.map(item => item.id);
        pending.pluginIds = sentDraft.plugins.map(item => item.id);
        if (sentDraft.quote) pending.quoteId = sentDraft.quote.id;
        // A further edit of a Panel this screen already updated binds to the Panel's current version.
        if (pending.panel && continuedLaunches.current.has(pending.panel.launchId))
          pending.panel = {...pending.panel, expectedSourceVersion: await settledSourceVersion(pending.panel.panelId)};
      }
      const existing = await AsyncStorage.getItem(pendingKey(id));
      if (existing) {
        const stored = JSON.parse(existing) as ComposerSubmission;
        if (stored.threadId !== id || stored.text !== text || stored.requestId !== pending.requestId)
          throw new AgentGatewayError('Pending message differs', 'PENDING_DIFFERENT');
        pending = stored;
      } else {
        // Persist BEFORE crossing IPC; an interrupted UI can only retry the same request ID.
        await AsyncStorage.setItem(pendingKey(id), JSON.stringify(pending));
      }
      setPendingSubmission(pending);
      deliveryAttempted = true;
      // The message is in the conversation now (its bubble): the composer empties at once instead of
      // holding a second copy until the receipt. A refusal brings the text back; the native draft and the
      // stored pending request keep it meanwhile.
      if (selectedRef.current === id && draftRef.current.trim() === text) { showDraft(''); cleared = true; }
      await deliver(pending, Boolean(existingPending || existing));
    } catch (problem) {
      const placement = failurePlacement({deliveryAttempted, notSubmitted: problem instanceof RequestNotSubmitted});
      // Not sent: the text goes back where the user typed it. An unconfirmed send keeps it in its bubble.
      if (cleared && placement === 'banner' && mounted.current && selectedRef.current === id && !draftRef.current) {
        const slot = composer(id);
        showDraft(slot.text || text);
        setDraftSnapshot(slot.snapshot);
      }
      updateOptimistic(requests => requests.map(request => request.requestId === requestId
        ? reconcileOptimisticSubmission({...request, state: 'failed', nonDeliverable: request.nonDeliverable || !deliveryAttempted,
          error: message(problem), errorCode: undefined, errorKey: 'replyFailed', ...(placement === 'pendingCard' ? {deliveryUnconfirmed: true} : {})}, sessionRef.current) : request));
      throw placement === 'pendingCard' ? new DeliveryUnconfirmed(problem) : problem;
    }
  }, [assignPanelTarget, composer, create, deliver, message, pendingSubmission, showDraft, updateOptimistic]);

  const send = useCallback(() => draftBlocked() ? Promise.resolve() : run(() => submit(draftRef.current.trim())), [draftBlocked, run, submit]);

  /**
   * An inline `prompt:` micro-button in a reply: sends its instruction to this conversation through
   * the same composer submission as a typed message (same idempotent request ID, steer while a turn
   * runs). It never overwrites what the user is typing: with other text or attachments in the
   * composer it refuses and says why. Resolves true only when the gateway accepted the message.
   */
  const sendPrompt = useCallback(async (prompt: string): Promise<boolean> => {
    const text = prompt.trim();
    if (!text || text.length > 16000 || draftBlocked() || actionRunning.current) return false;
    const typed = draftRef.current.trim();
    if ((typed && typed !== text) || composer(selectedRef.current).snapshot?.attachments.length) {
      setError(zh ? '输入框里还有未发送的内容，请先发送或清空后再点按钮。' : 'The composer has unsent content. Send or clear it, then tap the button again.');
      return false;
    }
    let accepted = false;
    await run(async () => {
      const slot = composer(selectedRef.current);
      slot.setText(text);
      showDraft(text);
      await submit(text);
      accepted = true;
    });
    return accepted;
  }, [composer, draftBlocked, run, showDraft, submit, zh]);

  /**
   * Asks the gateway, by the original request ID, what became of the pending send: delivered (the
   * chat syncs and the card goes), not sent (the draft comes back for a resend), or still unknown (the
   * card stays). Check delivery runs it; so does the gateway coming back after an Assistant or broker
   * restart, quietly.
   */
  const recheckPending = useCallback(async () => {
    if (!draftReady.current) return;
    const id = selectedRef.current;
    const stored = await AsyncStorage.getItem(pendingKey(id));
    const pending = stored ? JSON.parse(stored) as ComposerSubmission : pendingSubmission;
    if (!pending) { setPendingSubmission(null); return; }
    if (pending.threadId !== id) throw new AgentGatewayError('Pending message differs', 'PENDING_DIFFERENT');
    updateOptimistic(requests => requests.map(request => request.requestId === pending.requestId
      ? {...request, state: 'sending', startedAt: Date.now(), error: undefined, errorCode: undefined, errorKey: undefined, deliveryUnconfirmed: undefined} : request));
    try { await deliver(pending, true); }
    catch (problem) {
      const unconfirmed = failurePlacement({deliveryAttempted: true, notSubmitted: problem instanceof RequestNotSubmitted}) === 'pendingCard';
      updateOptimistic(requests => requests.map(request => request.requestId === pending.requestId
        ? reconcileOptimisticSubmission({...request, state: 'failed', error: message(problem), errorCode: undefined, errorKey: 'replyFailed',
          ...(unconfirmed ? {deliveryUnconfirmed: true} : {})}, sessionRef.current) : request));
      throw unconfirmed ? new DeliveryUnconfirmed(problem) : problem;
    }
  }, [deliver, message, pendingSubmission, updateOptimistic]);

  const retrySubmission = useCallback(() => draftBlocked() ? Promise.resolve() : run(recheckPending), [draftBlocked, recheckPending, run]);

  // The gateway came back (Assistant updated or restarted, broker restarted): read the conversation
  // again and settle what the outage left open, without waiting for the user to find a control.
  useEffect(() => {
    recoverRef.current = () => {
      const now = Date.now();
      if (!mounted.current || now - lastRecovery.current < 2000) return;
      lastRecovery.current = now;
      const id = selectedRef.current;
      const plan = recoveryPlan({pendingRequestId: pendingSubmission?.threadId === id ? pendingSubmission.requestId : null, draftFailed: draftFailed.current});
      setRefreshRevision(v => v + 1);
      if (!plan.reopen && !plan.recheckDelivery) return;
      let attempts = 0;
      const attempt = () => {
        if (!mounted.current || selectedRef.current !== id) return;
        // Another action (the user's own) goes first; this check waits for it.
        if (actionRunning.current) { if (++attempts < RECOVERY_ATTEMPTS) setTimeout(attempt, RECOVERY_RETRY_MS); return; }
        void run(plan.reopen ? () => select(id) : recheckPending, true);
      };
      attempt();
    };
  }, [pendingSubmission, recheckPending, run, select]);

  const continueWithoutResending = useCallback(() => draftBlocked() ? Promise.resolve() : run(async () => {
    if (!draftReady.current) return;
    const id = selectedRef.current;
    const stored = await AsyncStorage.getItem(pendingKey(id));
    const pending = stored ? JSON.parse(stored) as ComposerSubmission : pendingSubmission;
    if (!pending) { setPendingSubmission(null); return; }
    if (pending.threadId !== id || !pending.requestId || pending.requestId !== pendingSubmission?.requestId)
      throw new AgentGatewayError('Pending message changed', 'PENDING_DIFFERENT');
    if (pending.attachmentIds) {
      const slot = composer(id);
      try { await callAgent('composer/release', {threadId: id, requestId: pending.requestId}); }
      catch (error) { if (!(error instanceof AgentGatewayError) || error.code !== 'REQUEST_UNAVAILABLE') throw error; }
      await slot.restore();
      if (selectedRef.current === id) { showDraft(slot.text); setDraftSnapshot(slot.snapshot); }
      if (stored && await AsyncStorage.getItem(pendingKey(id)) === stored) await AsyncStorage.removeItem(pendingKey(id));
    }
    const archive = unconfirmedArchiveKey(id, pending.requestId);
    if (stored && !pending.attachmentIds) {
      await preserveAndReleaseUnconfirmed(stored, {
        readPending: () => AsyncStorage.getItem(pendingKey(id)),
        readArchive: () => AsyncStorage.getItem(archive),
        writeArchive: value => AsyncStorage.setItem(archive, value),
        removePending: () => AsyncStorage.removeItem(pendingKey(id)),
      });
      const slot = composer(id);
      await slot.restore();
      if (selectedRef.current === id) { showDraft(slot.text); setDraftSnapshot(slot.snapshot); }
    }
    updateOptimistic(requests => requests.filter(request => request.requestId !== pending.requestId));
    if (selectedRef.current === id) { setPendingSubmission(null); setError(''); }
  }), [composer, draftBlocked, pendingSubmission, run, showDraft, updateOptimistic]);

  const restoreFailedTask = useCallback((taskId: string) => changeAttachments(async ({threadId, revision}) => {
    if (sessionRef.current?.id !== threadId || sessionRef.current.taskFailure?.taskId !== taskId)
      throw new AgentGatewayError('Task changed', 'TASK_FAILURE_CHANGED');
    return parseComposerSnapshot(await callAgent('composer/restoreTask', {threadId, expectedRevision: revision, taskId}), threadId);
  }), [changeAttachments]);

  const restoreSavedDraft = useCallback((recoveryId: string) => changeAttachments(async ({threadId, revision}) =>
    parseComposerSnapshot(await callAgent('composer/restore', {threadId, expectedRevision: revision, recoveryId}), threadId)), [changeAttachments]);

  const stop = useCallback(() => run(async () => {
    const current = sessionRef.current, task = taskRef.current;
    if (current?.activeTurnId) await callAgent('interrupt', {threadId: current.id, turnId: current.activeTurnId});
    else if (task.id && ['queued', 'running'].includes(string(task.state))) await callAgent('cancelQueued', {threadId: selectedRef.current, taskId: task.id});
    else throw new AgentGatewayError('No active turn', 'NO_TURN');
    setRefreshRevision(v => v + 1);
  }), [run]);

  const refresh = useCallback(() => run(async () => {
    const ticket = generation.current;
    if (launchFailure.current) {
      try {
        const target = await host.launchPanelTarget(true);
        if (!mounted.current || generation.current !== ticket) return;
        assignPanelTarget(target);
        launchFailure.current = null;
        const id = target?.originThreadId || host.launchThreadId() || selectedRef.current;
        await select(id);
        if (pendingOpen.current === id) pendingOpen.current = null;
      } catch (problem) {
        launchFailure.current = problem;
        throw problem;
      }
      return;
    }
    if (!mounted.current || generation.current !== ticket) return;
    void loadThreads().catch(() => {});
    await select(selectedRef.current);
  }), [assignPanelTarget, host, loadThreads, run, select]);

  const createTaskThread = useCallback(() => {
    const openTask = () => {
      void run(async () => {
        assignPanelTarget(null);
        launchFailure.current = null;
        await create(undefined, true);
      });
    };
    if (actionRunning.current) pendingTaskCreation.current = openTask;
    else openTask();
  }, [assignPanelTarget, create, run]);

  const selectMainChat = useCallback(() => {
    if (actionRunning.current) return;
    // TAKU's own thread, or the empty conversation while it has none. A Task is never promoted.
    const target = primaryThreadRef.current;
    host.selectConversation(target || null);
    assignPanelTarget(null);
    launchFailure.current = null;
    void select(target).catch(e => { if (selectedRef.current === target) setError(message(e)); });
  }, [assignPanelTarget, host, message, select]);

  /**
   * TAKU continues in a new conversation: the way out when its own thread can no longer answer
   * (a request there failed, or the runtime no longer has that thread). Nothing is removed: the
   * conversation it leaves stays in the list as a Task, and TAKU's next first message creates and
   * claims its new thread. [carry] is the request that failed there; it comes along as a draft
   * unless one is already waiting in the new conversation.
   */
  const startMainAfresh = useCallback((carry = '', taskId?: string) => {
    void run(async () => {
      const source = selectedRef.current, session = sessionRef.current;
      if (taskId !== undefined && (session?.id !== source || session.taskFailure?.taskId !== taskId))
        throw new AgentGatewayError('Task changed', 'TASK_FAILURE_CHANGED');
      const restoreAttachments = session?.taskFailure?.hasAttachments && taskId !== undefined;
      const fresh = composer('');
      await fresh.restore();
      const freshEmpty = !fresh.text.trim() && !fresh.snapshot?.attachments.length && !fresh.snapshot?.plugins.length && !fresh.snapshot?.quote;
      const freshRevision = fresh.snapshot?.revision;
      if (restoreAttachments && freshEmpty) {
        await fresh.mutate(async ({revision}) => parseComposerSnapshot(
          await callAgent('composer/restoreTask', {threadId: source, expectedRevision: revision, taskId, afresh: true}), ''));
      }
      persistPrimaryThread('');
      host.selectConversation(null);
      assignPanelTarget(null);
      launchFailure.current = null;
      pendingOpen.current = '';
      await select('');
      if (!restoreAttachments && carry.trim() && freshEmpty && selectedRef.current === '' &&
          fresh.snapshot?.revision === freshRevision && !fresh.text.trim()) await saveDraft('', carry);
    });
  }, [assignPanelTarget, composer, host, persistPrimaryThread, run, saveDraft, select]);

  return {
    session, cachedBlocks: cachedConversationRows(recentConversations, {selected, session, loading: loading || restoring, failed: Boolean(readError || selectionError || error)}),
    threads, workspaces, loading: loading || restoring, busy, draftReady: draftAvailable, error: draftError || error || selectionError || readError, draft,
    historyError, workspaceError, visible,
    primaryThreadId, isMainChat: isMainConversation(selected, primaryThreadId),
    draftSessionId: selected, pendingSubmission, conversationKey, externalOpens,
    optimisticSubmissions: visibleOptimisticSubmissions,
    onRetrySubmission: () => { void retrySubmission(); },
    onContinueWithoutResending: () => { void continueWithoutResending(); },
    onRestoreFailedTask: (taskId: string) => { void restoreFailedTask(taskId); },
    onDraftChange: updateDraft,
    draftRevision: draftSnapshot?.revision ?? null,
    attachments: draftSnapshot?.attachments ?? [],
    plugins: draftSnapshot?.plugins ?? [],
    quote: draftSnapshot?.quote ?? null,
    recovery: draftSnapshot?.recovery ?? [],
    onRestoreSavedDraft: restoreSavedDraft,
    onPickAttachment: pickAttachment,
    onRemoveAttachment: removeAttachment,
    /** The panel the next send edits (Edit with Taku), when it belongs to the open conversation. */
    panelTarget: attachedPanel && attachedPanel.originThreadId === selected
      && (continuedLaunch === attachedPanel.launchId || !isPanelLaunchConsumed(attachedPanel.launchId)) ? attachedPanel : null,
    /** Removing the panel chip: the launch is spent, so later sends are ordinary messages. */
    onDetachPanel: () => {
      const target = panelTarget.current;
      if (!target) return;
      assignPanelTarget(null);
      void consumePanelLaunch(target.launchId).catch(() => {});
    },
    onAddPlugin: (pluginId: string) => { void addPlugin(pluginId); },
    onRemovePlugin: (pluginId: string) => { void removePlugin(pluginId); },
    onQuote: (quote: ComposerQuote) => { void setQuote(quote); },
    onClearQuote: () => { void clearQuote(); },
    onDictationDraftChange: applyDictation,
    onSend: () => { void send(); }, onStop: () => { void stop(); },
    onSendPrompt: sendPrompt,
    onSelectThread: (id: string) => {
      if (actionRunning.current) return;
      host.selectConversation(id);
      assignPanelTarget(null);
      launchFailure.current = null;
      void select(id).catch(e => { if (selectedRef.current === id) setError(message(e)); });
    },
    onSelectMainChat: selectMainChat,
    onStartMainAfresh: startMainAfresh,
    onCreateTaskThread: createTaskThread,
    onCreateThread: createTaskThread,
    onRefresh: () => { void refresh(); },
    onOpenHistory: refreshThreads,
    onAnswer: (key: string, response: Json) => { void run(async () => { await callAgent('answer', {threadId: selectedRef.current, key, response}); setRefreshRevision(v => v + 1); }); },
    onOpenWorkspace: (screen: WorkspaceView) => { void run(async () => { await callAgent('openWorkspace', {threadId: screen.threadId, screenKey: screen.screenKey, generation: screen.generation}); }); },
    onClose: hide,
  };
}
