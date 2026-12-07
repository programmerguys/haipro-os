/**
 * Inspired by pingdotgg/t3code (MIT License): a computer's Task shown as a turn, live steps while it runs and one
 * folded line above its report once it ends.
 *
 * The page a computer's delegated run opens to from the sidebar: under the title, which computer it runs on (the
 * legend's glyph and number, `🖥① Mac mini`), the model and its state with a live stopwatch; then the run's steps and,
 * once finished, its report. Stop is two taps, as on the chat's delegation cards. Starting or continuing work on a
 * computer stays with TAKU in the main chat (the gateway gives this app only list, status and cancel).
 */
import React, {useCallback, useEffect, useReducer, useRef, useState} from 'react';
import {AppState, ScrollView, StyleSheet, Text, View} from 'react-native';
import {useLocalSearchParams, useRouter} from 'expo-router';
import {useLocales} from 'expo-localization';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {GlassBackdropHost} from '../chat/GlassBackdrop';
import {AssistantBubble} from '../chat/ChatSurfaces';
import {PageHeader, PillButton} from '../chat/ChatOverlays';
import {chatColors, chatType, themedStyles, useChatAppearance} from '../chat/chatTheme';
import {useChatBackdrop} from '../chat/useChatBackdrop';
import {PulseDot, OutcomeGlyph} from '../chat/DelegationCard';
import {DeviceBadge} from '../chat/TaskGlyphs';
import {TraceView} from '../chat/TaskTrace';
import {remoteStatus, remoteStatusWord} from '../chat/TaskDevices';
import {useRemoteTasks} from '../hooks/useRemoteTasks';
import {useExternalSessions} from '../hooks/useExternalSessions';
import {extendRoster} from '../model/taskListView';
import {languageFor, type Language} from '../i18n';
import {fill, taskTraceTextFor} from '../i18n/taskTrace';
import type {Computer} from '../model/computers';
import {STOP_CONFIRM_MS, formatElapsed, isOpen, pressStop, type StopPhase} from '../model/delegation';
import {parseRemoteStatus, remoteCounts, remoteDuration, remoteItemStatus, remoteModel, remoteSteps, type RemoteRead} from '../model/remoteTask';
import {AgentGatewayError, callAgent} from '../native/agent';
import {retryWhileBusy} from '../native/gatewayLoad';
import {containsChinese} from '../theme';
import {useTakuFonts} from '../theme/useTakuFonts';

export const REMOTE_STATUS_MS = 4000;
const TASK_ID = /^dg_[0-9a-f]{8,32}$/;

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
    <Text numberOfLines={1} style={[chatType.bodySm(language === 'zh'), {color: open || delegation.status === 'failed' ? status.color : chatColors.textTertiary}]}>{remoteStatusWord(delegation, language)}</Text>
    {duration !== null && <Text style={[chatType.bodySm(false), styles.time]}>{formatElapsed(duration)}</Text>}
  </View>;
}

/** The run's steps (folded once it ends) and its report. */
export function RemoteTaskBody({read, computer, language, now}: {read: RemoteRead; computer: Computer | null; language: Language; now: number}) {
  const t = taskTraceTextFor(language);
  const {delegation, live} = read;
  const steps = remoteSteps(delegation, live, computer, t);
  const open = isOpen(delegation.status);
  return <View style={styles.turn}>
    {!!delegation.title && <View style={styles.request}><Text style={[chatType.bodyLg(containsChinese(delegation.title)), styles.requestText]}>{delegation.title}</Text></View>}
    <TraceView id={delegation.taskId} steps={steps} counts={remoteCounts(steps)} active={open} status={remoteItemStatus(delegation)}
      durationMs={remoteDuration(delegation, live, now)} language={language}/>
    {!open && <AssistantBubble>
      <Text testID="remote-task-report" selectable style={[chatType.bodyLg(containsChinese(delegation.summary)), styles.report]}>{delegation.summary || t.noReport}</Text>
    </AssistantBubble>}
  </View>;
}

type Load = {kind: 'loading'} | {kind: 'ready'; read: RemoteRead} | {kind: 'missing'} | {kind: 'failed'};

export function RemoteTaskScreen() {
  useChatAppearance();
  useChatBackdrop();
  const router = useRouter();
  const language = languageFor(useLocales()[0]?.languageTag);
  const t = taskTraceTextFor(language);
  const insets = useSafeAreaInsets();
  const [fonts, fontError] = useTakuFonts();
  const {taskId: raw} = useLocalSearchParams<{taskId?: string}>();
  const taskId = typeof raw === 'string' && TASK_ID.test(raw) ? raw : '';
  const remote = useRemoteTasks(true);
  // Numbers match the sidebar's, which also counts computers known only by their imported conversations.
  const {sessions} = useExternalSessions(false);
  const [load, setLoad] = useState<Load>(taskId ? {kind: 'loading'} : {kind: 'missing'});
  const [now, setNow] = useState(() => Date.now());
  const [stop, dispatchStop] = useReducer((phase: StopPhase, next: StopPhase) => next, 'idle');
  const prior = useRef<RemoteRead | null>(null);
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
  // Reads the run from the task service (external system) once on open.
  useEffect(() => {
    // eslint-disable-next-line react-hooks/set-state-in-effect
    void read();
  }, [read]);
  // While it runs: read again every few seconds (in front only) and tick the stopwatch every second.
  useEffect(() => {
    if (!open) return;
    const poll = setInterval(() => { if (AppState.currentState === 'active') void read(); }, REMOTE_STATUS_MS);
    const tick = setInterval(() => setNow(Date.now()), 1000);
    return () => { clearInterval(poll); clearInterval(tick); };
  }, [open, read]);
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
  if (!fonts && !fontError) return <View style={styles.root}/>;
  const computer = ready ? extendRoster(remote.roster, sessions).find(item => item.nodeId === ready.delegation.nodeId) ?? null : null;
  const headerBottom = insets.top + 64;
  const message = load.kind === 'missing' ? t.notFound : load.kind === 'failed' ? t.loadFailed : '';
  return <View style={styles.root}>
    <GlassBackdropHost style={StyleSheet.absoluteFill}>
      <ScrollView testID="remote-task" contentContainerStyle={[styles.content, {paddingTop: headerBottom, paddingBottom: insets.bottom + 96}]}>
        {ready && <RemoteTaskHeader read={ready} computer={computer} language={language} now={now}/>}
        {ready && <RemoteTaskBody read={ready} computer={computer} language={language} now={now}/>}
        {!!message && <Text accessibilityLiveRegion="polite" style={[chatType.bodyMd(language === 'zh'), styles.tertiary]}>{message}</Text>}
        {ready && <Text style={[chatType.bodySm(language === 'zh'), styles.hint]}>{t.continueHint}</Text>}
      </ScrollView>
    </GlassBackdropHost>
    <PageHeader top={insets.top} title={ready?.delegation.title || t.remoteTask} left={{icon: 'chevron', label: t.back, onPress: back, testID: 'remote-task-back'}}/>
    {open && <View style={[styles.actions, {bottom: insets.bottom + 16}]}>
      <PillButton testID="remote-task-stop" label={stop === 'confirm' ? t.confirmStop : stop === 'stopping' ? t.stopping : stop === 'failed' ? t.stopFailed : t.stop}
        variant={stop === 'confirm' ? 'primary' : 'secondary'} busy={stop === 'stopping'} onPress={onStop} style={styles.grow}/>
    </View>}
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  root: {flex: 1},
  content: {paddingHorizontal: 16, gap: 16},
  meta: {flexDirection: 'row', alignItems: 'center', gap: 6, minHeight: 28, paddingHorizontal: 4},
  metaName: {color: chatColors.textPrimary, flexShrink: 1},
  metaText: {color: chatColors.textTertiary, flexShrink: 1},
  time: {color: chatColors.textTertiary, fontVariant: ['tabular-nums']},
  turn: {gap: 12},
  request: {alignSelf: 'flex-end', maxWidth: '85%', backgroundColor: chatColors.bubble, padding: 8, borderRadius: 16, borderBottomRightRadius: 4},
  requestText: {color: chatColors.userText},
  report: {color: chatColors.textPrimary},
  hint: {color: chatColors.textPlaceholder, paddingHorizontal: 4},
  tertiary: {color: chatColors.textTertiary},
  actions: {position: 'absolute', left: 16, right: 16, flexDirection: 'row'},
  grow: {flex: 1},
}));
