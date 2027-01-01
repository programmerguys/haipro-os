/**
 * Inspired by pingdotgg/t3code (MIT License): a computer's Task shown as a turn, live steps while it runs and one
 * folded line above its report once it ends.
 *
 * The page a computer's delegated run opens to, from the sidebar or from the island (`/remote-task?taskId=dg_…`):
 * under the agent's name, which computer it runs on (the legend's glyph and number, `🖥① Mac mini`), the model and its
 * state with a live stopwatch; then the whole run as a conversation (model/runConversation): the request, what the
 * agent said and its steps between, live from the run's record (hooks/taskRunFeed). Without a readable record it shows
 * what the phone knows itself, the newest progress and the report. A task that Taku Live is still handing over has no
 * ID: `?title=…&since=…` waits for its run. Stop is two taps, as on the chat's delegation cards. Starting or
 * continuing work on a computer stays with TAKU in the main chat.
 */
import React, {useCallback, useEffect, useMemo, useReducer, useRef, useState} from 'react';
import {AppState, Pressable, ScrollView, StyleSheet, Text, View, type NativeScrollEvent, type NativeSyntheticEvent} from 'react-native';
import {useLocalSearchParams, useRouter} from 'expo-router';
import {useLocales} from 'expo-localization';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {GlassBackdropHost} from '../chat/GlassBackdrop';
import {AssistantBubble} from '../chat/ChatSurfaces';
import {PageHeader, PillButton} from '../chat/ChatOverlays';
import {chatBlur, chatColors, chatType, themedStyles, useChatAppearance} from '../chat/chatTheme';
import {useChatBackdrop} from '../chat/useChatBackdrop';
import {PulseDot, OutcomeGlyph} from '../chat/DelegationCard';
import {UserBubble} from '../chat/ImportedSession';
import {DeviceBadge} from '../chat/TaskGlyphs';
import {TraceView} from '../chat/TaskTrace';
import {remoteStatus, remoteStatusWord} from '../chat/TaskDevices';
import {useRemoteTasks} from '../hooks/useRemoteTasks';
import {useExternalSessions} from '../hooks/useExternalSessions';
import {useTaskRun} from '../hooks/useTaskRun';
import {extendRoster} from '../model/taskListView';
import {languageFor, type Language} from '../i18n';
import {projectsTextFor} from '../i18n/projects';
import {fill, taskTraceTextFor} from '../i18n/taskTrace';
import {parseRemoteList, type Computer} from '../model/computers';
import {STOP_CONFIRM_MS, formatElapsed, isOpen, pressStop, providerName, type StopPhase} from '../model/delegation';
import type {StripTask} from '../model/projects';
import {parseRemoteStatus, remoteCounts, remoteDuration, remoteItemStatus, remoteModel, remoteSteps, type RemoteRead} from '../model/remoteTask';
import {runConversation, spokenRequest} from '../model/runConversation';
import {promptLooksLong, type TaskRunView} from '../model/taskRun';
import {LIVE_TAIL} from '../model/taskTrace';
import {AgentGatewayError, callAgent} from '../native/agent';
import {retryWhileBusy} from '../native/gatewayLoad';
import {AgentMarkdown} from '../native/Markdown';
import {containsChinese} from '../theme';
import {useTakuFonts} from '../theme/useTakuFonts';

export const REMOTE_STATUS_MS = 4000;
const TASK_ID = /^dg_[0-9a-f]{8,32}$/;
const REQUEST_LINES = 8;
const HAND_OVER_POLL_MS = 2000;
/** Taku Live gives up on a computer after three minutes. */
const HAND_OVER_MS = 200_000;
/** This close to the end counts as reading along. */
const FOLLOW_DP = 80;

/** The line under the title: device glyph and number, computer, model, state and time. */
export function RemoteTaskHeader({read, computer, language, now}: {read: RemoteRead; computer: Computer | null; language: Language; now: number}) {
  const {delegation} = read;
  const t = taskTraceTextFor(language);
  const status = remoteStatus(delegation, now, language);
  const open = isOpen(delegation.status);
  const duration = remoteDuration(delegation, read.live, now);
  const name = computer?.label || delegation.nodeLabel || delegation.nodeId;
  const model = remoteModel(delegation);
  return <View testID="remote-task-header" style={styles.meta} accessible
    accessibilityLabel={[computer ? fill(t.computer, {n: computer.number}) : '', name, model, status.text, read.unreachable ? t.offline : ''].filter(Boolean).join(', ')}>
    <DeviceBadge testID="remote-task-device" kind={computer?.kind ?? 'desktop'} number={computer?.number} size={15} color={chatColors.textSecondary}/>
    <Text numberOfLines={1} style={[chatType.bodySmMedium(containsChinese(name)), styles.metaName]}>{name}</Text>
    {!!model && <Text numberOfLines={1} style={[chatType.bodySm(false), styles.metaText]}>{`· ${model}`}</Text>}
    <View style={styles.grow}/>
    {open ? <PulseDot color={read.unreachable ? chatColors.textPlaceholder : chatColors.statusProgress}/>
      : <OutcomeGlyph status={delegation.status}/>}
    <Text numberOfLines={1} style={[chatType.bodySm(language === 'zh'), {color: open || delegation.status === 'failed' ? status.color : chatColors.textTertiary}]}>{open && read.unreachable ? t.offline : remoteStatusWord(delegation, language)}</Text>
    {duration !== null && <Text style={[chatType.bodySm(false), styles.time]}>{formatElapsed(duration)}</Text>}
  </View>;
}

/** What the owner asked for; a long instruction folds, so the work under it is in view at once. */
function Request({text, language}: {text: string; language: Language}) {
  const t = projectsTextFor(language);
  const [whole, setWhole] = useState(false);
  const long = promptLooksLong(text, REQUEST_LINES);
  return <View testID="remote-task-request" style={styles.request}>
    <Text selectable numberOfLines={long && !whole ? REQUEST_LINES : undefined} style={[chatType.bodyLg(containsChinese(text)), styles.requestText]}>{text}</Text>
    {long && <Pressable accessibilityRole="button" accessibilityState={{expanded: whole}} hitSlop={8} onPress={() => setWhole(value => !value)}>
      <Text style={[chatType.bodySm(language === 'zh'), styles.requestMore]}>{whole ? t.promptCollapse : t.promptExpand}</Text>
    </Pressable>}
  </View>;
}

/** The run without its record: what the phone itself knows of it, its newest progress lines and its report. */
export function RemoteTaskBody({read, computer, language, now}: {read: RemoteRead; computer: Computer | null; language: Language; now: number}) {
  const t = taskTraceTextFor(language);
  const {delegation, live} = read;
  const steps = remoteSteps(delegation, live, computer, t);
  const open = isOpen(delegation.status);
  const request = spokenRequest(delegation.prompt ?? '') || delegation.title;
  return <View style={styles.turn}>
    {!!request && <Request text={request} language={language}/>}
    <TraceView id={delegation.taskId} steps={steps} counts={remoteCounts(steps)} active={open} status={remoteItemStatus(delegation)}
      durationMs={remoteDuration(delegation, live, now)} language={language}/>
    {!open && <AssistantBubble>
      <Text testID="remote-task-report" selectable style={[chatType.bodyLg(containsChinese(delegation.summary)), styles.report]}>{delegation.summary || t.noReport}</Text>
    </AssistantBubble>}
  </View>;
}

const plainText = (text: string) => <Text selectable style={[chatType.bodyLg(containsChinese(text)), styles.report]}>{text}</Text>;

/** The whole run as a conversation: the request, the agent's messages, and its steps between them. */
export function RemoteTaskConversation({read, view, language, now, renderText = plainText}: {
  read: RemoteRead; view: TaskRunView; language: Language; now: number;
  /** The agent's prose; the page passes Markdown. */
  renderText?: (text: string, active: boolean, id: string) => React.ReactNode;
}) {
  const {delegation, live} = read;
  const t = taskTraceTextFor(language);
  const open = isOpen(delegation.status) && !read.unreachable;
  const {request, parts} = useMemo(() => runConversation(view, open, t, delegation.summary), [view, open, t, delegation.summary]);
  const asked = request || spokenRequest(delegation.prompt ?? '') || delegation.title;
  return <View testID="remote-task-conversation" style={styles.turn}>
    {!!asked && <Request text={asked} language={language}/>}
    {parts.map((part, index) => part.kind === 'asked' ? <UserBubble key={part.id} testID={`remote-asked-${part.id}`} text={part.text} pending={part.pending}/>
      : part.kind === 'said' ? <AssistantBubble key={part.id}>
        {part.failed ? <Text selectable style={[chatType.bodyLg(containsChinese(part.text)), styles.failed]}>{part.text}</Text> : renderText(part.text, part.live, part.id)}
      </AssistantBubble>
        : <TraceView key={`${part.id}${part.live ? '/live' : ''}`} id={part.id} steps={part.steps} counts={part.counts} active={part.live} whole
          status={index === parts.length - 1 ? remoteItemStatus(delegation) : 'completed'} durationMs={part.live ? remoteDuration(delegation, live, now) : null}
          language={language} defaultOpen={!part.live && part.steps.length <= LIVE_TAIL ? true : undefined}/>)}
  </View>;
}

/** A task that is on its way to a computer: the owner's words, and that nobody has it yet. */
export function PendingTask({title, waited, language}: {title: string; waited: boolean; language: Language}) {
  const t = taskTraceTextFor(language);
  return <View testID="remote-task-pending" style={styles.turn}>
    <Request text={title} language={language}/>
    {waited ? <Text accessibilityLiveRegion="polite" style={[chatType.bodyMd(language === 'zh'), styles.tertiary]}>{t.notHanded}</Text>
      : <TraceView id="pending" steps={[{id: 'pending', kind: 'agent', label: t.handing, detail: '', status: 'running'}]} counts={{steps: 1, commands: 0, files: 0, searches: 0}}
        active status="running" durationMs={null} language={language}/>}
  </View>;
}

type Load = {kind: 'loading'} | {kind: 'ready'; read: RemoteRead} | {kind: 'missing'} | {kind: 'failed'};
interface Pending {title: string; since: number}

/**
 * Finds the run that a task handed over [pending] became: the phone lists it as soon as the computer has answered. The
 * phone names the run after the request (TakuLiveCodex.title), and nothing older than the request can be it.
 */
function useHandedOver(pending: Pending | null): {taskId: string; waited: boolean} {
  const title = pending?.title ?? '', since = pending?.since ?? 0;
  // Kept with the task they were found for: the same page may be opened again for the next one.
  const key = `${since} ${title}`;
  const [found, setFound] = useState({key: '', taskId: ''});
  const [late, setLate] = useState('');
  const taskId = found.key === key ? found.taskId : '';
  useEffect(() => {
    if (!title || taskId) return;
    let live = true;
    const look = async () => {
      if (AppState.currentState !== 'active') return;
      try {
        const {delegations} = parseRemoteList(await retryWhileBusy(() => callAgent('delegates', {operation: 'list', args: {limit: 10}})));
        const run = delegations.find(item => item.title === title && item.startedAtMs >= since);
        if (live && run) setFound({key, taskId: run.taskId});
      } catch { /* The next look may get through. */ }
      if (live && Date.now() - since > HAND_OVER_MS) setLate(key);
    };
    void look();
    const timer = setInterval(() => { void look(); }, HAND_OVER_POLL_MS);
    return () => { live = false; clearInterval(timer); };
  }, [title, since, key, taskId]);
  return {taskId, waited: late === key};
}

const word = (value: unknown): string => typeof value === 'string' ? value : '';

export function RemoteTaskScreen() {
  const params = useLocalSearchParams<{taskId?: string; title?: string; since?: string}>();
  const taskId = TASK_ID.test(word(params.taskId)) ? word(params.taskId) : '';
  const title = taskId ? '' : word(params.title), since = Number(word(params.since));
  const pending = useMemo(() => title && since > 0 ? {title, since} : null, [title, since]);
  const handed = useHandedOver(pending);
  const run = taskId || handed.taskId;
  // Another run opened from outside starts this page anew.
  return <RunPage key={run || `pending-${since}`} taskId={run} pending={run ? null : pending} waited={handed.waited}/>;
}

function RunPage({taskId, pending, waited}: {taskId: string; pending: Pending | null; waited: boolean}) {
  useChatAppearance();
  useChatBackdrop();
  const router = useRouter();
  const language = languageFor(useLocales()[0]?.languageTag);
  const t = taskTraceTextFor(language);
  const insets = useSafeAreaInsets();
  const [fonts, fontError] = useTakuFonts();
  const remote = useRemoteTasks(true);
  // Numbers match the sidebar's, which also counts computers known only by their imported conversations.
  const {sessions} = useExternalSessions(false);
  const [load, setLoad] = useState<Load>(taskId ? {kind: 'loading'} : {kind: 'missing'});
  const [now, setNow] = useState(() => Date.now());
  const [stop, dispatchStop] = useReducer((phase: StopPhase, next: StopPhase) => next, 'idle');
  const prior = useRef<RemoteRead | null>(null);
  // The record says itself how far the run is.
  const [task] = useState<StripTask | null>(() => taskId ? {id: taskId, origin: 'remote', title: '', prompt: '', status: 'running', startedAtMs: 0, endedAtMs: 0, taskId} : null);
  const run = useTaskRun(task, language).snapshot;
  const read = useCallback(async () => {
    if (!taskId) return;
    try {
      const answer = await retryWhileBusy(() => callAgent('delegates', {operation: 'status', args: {taskId, refresh: true}}));
      const next = parseRemoteStatus(answer, prior.current?.delegation ?? null);
      if (!next) { setLoad({kind: 'missing'}); return; }
      prior.current = next;
      setLoad({kind: 'ready', read: next});
    } catch (problem) {
      const code = problem instanceof AgentGatewayError ? problem.code : '';
      setLoad(current => code === 'DELEGATE_NOT_FOUND' ? {kind: 'missing'} : current.kind === 'ready' ? current : {kind: 'failed'});
    }
  }, [taskId]);
  const ready = load.kind === 'ready' ? load.read : null;
  const open = !!ready && isOpen(ready.delegation.status);
  // Reads the run from the task service (external system) once on open, and again as soon as its record says that it ended.
  useEffect(() => {
    // eslint-disable-next-line react-hooks/set-state-in-effect
    void read();
  }, [read, run.status]);
  // While it runs, or could not be read: read again every few seconds (in front only) and tick the stopwatch every second.
  const again = open || load.kind === 'failed';
  useEffect(() => {
    if (!again) return;
    const poll = setInterval(() => { if (AppState.currentState === 'active') void read(); }, REMOTE_STATUS_MS);
    const tick = setInterval(() => setNow(Date.now()), 1000);
    return () => { clearInterval(poll); clearInterval(tick); };
  }, [again, read]);
  useEffect(() => {
    if (stop !== 'confirm') return;
    const timer = setTimeout(() => dispatchStop('idle'), STOP_CONFIRM_MS);
    return () => clearTimeout(timer);
  }, [stop]);
  const back = () => { if (router.canGoBack()) router.back(); else router.replace({pathname: '/', params: {sidebar: '1'}}); };
  const onStop = () => {
    const next = pressStop(stop);
    dispatchStop(next.phase);
    if (!next.cancel) return;
    void retryWhileBusy(() => callAgent('delegates', {operation: 'cancel', args: {taskId}}))
      .then(() => { dispatchStop('idle'); return read(); }, () => dispatchStop('failed'));
  };
  // A live run is followed to its newest line until the reader scrolls up.
  const scroll = useRef<React.ComponentRef<typeof ScrollView>>(null);
  const following = useRef(true);
  const onScroll = ({nativeEvent: {contentOffset, contentSize, layoutMeasurement}}: NativeSyntheticEvent<NativeScrollEvent>) => {
    following.current = contentSize.height - contentOffset.y - layoutMeasurement.height < FOLLOW_DP;
  };
  if (!fonts && !fontError) return <View style={styles.root}/>;
  const computer = ready ? extendRoster(remote.roster, sessions).find(item => item.nodeId === ready.delegation.nodeId) ?? null : null;
  const headerBottom = insets.top + 64;
  const message = pending ? '' : load.kind === 'missing' ? t.notFound : load.kind === 'failed' ? t.loadFailed : '';
  const recorded = run.view.blocks.length > 0;
  return <View style={styles.root}>
    {/* As in the chat, what scrolls away blurs and fades. It is gone before it reaches the title. */}
    <GlassBackdropHost style={StyleSheet.absoluteFill} topSharp={headerBottom} topFull={headerBottom - 20} bottomSharp={-1} bottomFull={0} sigma={chatBlur.edgeSigma} fade>
      <ScrollView ref={scroll} testID="remote-task" contentContainerStyle={[styles.content, {paddingTop: headerBottom + 12, paddingBottom: insets.bottom + 96}]}
        onScroll={onScroll} scrollEventThrottle={64} onContentSizeChange={() => { if (open && following.current) scroll.current?.scrollToEnd({animated: true}); }}>
        {pending && <PendingTask title={pending.title} waited={waited} language={language}/>}
        {ready && <RemoteTaskHeader read={ready} computer={computer} language={language} now={now}/>}
        {ready && (run.failed && !recorded
          ? <>
            <RemoteTaskBody read={ready} computer={computer} language={language} now={now}/>
            <Text testID="remote-task-no-record" style={[chatType.bodySm(language === 'zh'), styles.hint]}>{open ? projectsTextFor(language).runUnavailable : t.noRecord}</Text>
          </>
          : !open && run.loading && !recorded
            ? <Text style={[chatType.bodyMd(language === 'zh'), styles.tertiary]}>{projectsTextFor(language).loadingRun}</Text>
            : <RemoteTaskConversation read={ready} view={run.view} language={language} now={now} renderText={renderMarkdown}/>)}
        {!!message && <Text accessibilityLiveRegion="polite" style={[chatType.bodyMd(language === 'zh'), styles.tertiary]}>{message}</Text>}
        {ready && <Text style={[chatType.bodySm(language === 'zh'), styles.hint]}>{open && ready.unreachable ? t.unreachable : t.continueHint}</Text>}
      </ScrollView>
    </GlassBackdropHost>
    <PageHeader top={insets.top} title={ready ? providerName[ready.delegation.provider] : pending ? providerName.codex : t.remoteTask} left={{icon: 'chevron', label: t.back, onPress: back, testID: 'remote-task-back'}}/>
    {open && <View style={[styles.actions, {bottom: insets.bottom + 16}]}>
      <PillButton testID="remote-task-stop" label={stop === 'confirm' ? t.confirmStop : stop === 'stopping' ? t.stopping : stop === 'failed' ? t.stopFailed : t.stop}
        variant={stop === 'confirm' ? 'primary' : 'secondary'} busy={stop === 'stopping'} onPress={onStop} style={styles.grow}/>
    </View>}
  </View>;
}

const renderMarkdown = (text: string, active: boolean, id: string) => <AgentMarkdown key={id} text={text} active={active} scope={id}/>;

const styles = themedStyles(() => StyleSheet.create({
  root: {flex: 1},
  content: {paddingHorizontal: 16, gap: 16},
  meta: {flexDirection: 'row', alignItems: 'center', gap: 6, minHeight: 28, paddingHorizontal: 4},
  metaName: {color: chatColors.textPrimary, flexShrink: 1},
  metaText: {color: chatColors.textTertiary, flexShrink: 1},
  time: {color: chatColors.textTertiary, fontVariant: ['tabular-nums']},
  turn: {gap: 12},
  request: {alignSelf: 'flex-end', maxWidth: '85%', backgroundColor: chatColors.bubble, paddingHorizontal: 12, paddingVertical: 8, borderRadius: 16, borderBottomRightRadius: 4},
  requestText: {color: chatColors.userText},
  requestMore: {color: chatColors.userText, opacity: 0.6, marginTop: 4},
  failed: {color: chatColors.statusFailed},
  report: {color: chatColors.textPrimary},
  hint: {color: chatColors.textPlaceholder, paddingHorizontal: 4},
  tertiary: {color: chatColors.textTertiary},
  actions: {position: 'absolute', left: 16, right: 16, flexDirection: 'row'},
  grow: {flex: 1},
}));
