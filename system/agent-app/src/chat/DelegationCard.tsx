/**
 * Delegation cards: work TAKU handed to one of the owner's machines, shown right under the reply that started it
 * (never as a pile at the foot of the conversation). One compact card per run: the agent family's mark and the
 * model ("Claude · Opus 5.5", a small `max` when the effort is max), the machine ("Mac mini", `T3` when it runs on
 * that Mac's T3 Server), a softly breathing dot and a stopwatch that ticks every second while the run is open,
 * then the frozen time and an outcome glyph. A native run continued with `delegate/send` shows its turn ("Turn 2",
 * "第 2 轮") and its clock restarts with each turn; while a turn runs, the second line shows its latest step (a tool
 * call, the reply so far) in place of the title. Tapping the card shows the report, the T3 thread and the machine;
 * Stop is two taps.
 *
 * The card begins from the reply's own `delegate/start` call (see model/delegation) and follows the task
 * service's records through the gateway action `delegates` while it is open and on screen.
 */
import React, {memo, useContext, useEffect, useMemo, useReducer, useState, useSyncExternalStore} from 'react';
import {Animated, AppState, Easing, Pressable, StyleSheet, Text, View} from 'react-native';
import Svg, {Circle, Path} from 'react-native-svg';
import {callAgent} from '../native/agent';
import {retryWhileBusy} from '../native/gatewayLoad';
import {DelegationBoard} from '../hooks/delegationBoard';
import {
  STOP_CONFIRM_MS, delegationsFromActivity, elapsedOf, formatElapsed, friendlyModel, isOpen, isStale, machineName, mergeDelegation, pressStop,
  providerName, type Delegation, type DelegationProvider, type StopPhase,
} from '../model/delegation';
import type {Activity} from '../model/session';
import {delegationTextFor} from '../i18n/delegation';
import type {Language} from '../i18n';
import {containsChinese} from '../theme';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {useMotionAllowed} from './useMotionAllowed';
import {StandaloneTaskIds} from './standaloneDelegations';

let shared: DelegationBoard | null = null;
/** One board for every card in the app: one read covers all open runs. */
export function sharedDelegationBoard(): DelegationBoard {
  return shared ??= new DelegationBoard((operation, args) => retryWhileBusy(() => callAgent('delegates', {operation, args})),
    {active: () => AppState.currentState === 'active'});
}

/** The mark colour of one agent family; Agent (unknown) is the chat's tertiary ink. */
export const markColor = (provider: DelegationProvider): string => provider === 'claude' ? chatColors.markClaude
  : provider === 'codex' ? chatColors.markCodex : provider === 'gemini' ? chatColors.markGemini : chatColors.textTertiary;

/** `#RRGGBB` at an alpha, for the mark's quiet tile. */
export function withAlpha(hex: string, alpha: number): string {
  const match = /^#([0-9a-f]{6})$/i.exec(hex);
  if (!match) return hex;
  const n = parseInt(match[1], 16);
  return `rgba(${n >> 16},${(n >> 8) & 255},${n & 255},${alpha})`;
}

/**
 * Abstract family marks (not the vendors' logos): an eight-ray burst for Claude, a prompt chevron for Codex, a
 * four-point sparkle for Gemini, a plain ring for an agent the machine chose.
 */
export function ProviderMark({provider, size = 22}: {provider: DelegationProvider; size?: number}) {
  const color = markColor(provider);
  const glyph = size * 0.64;
  return <View testID={`delegation-mark-${provider}`} style={[styles.mark, {width: size, height: size, borderRadius: size * 0.3,
    backgroundColor: withAlpha(color, 0.16)}]}>
    <Svg width={glyph} height={glyph} viewBox="0 0 24 24" accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
      {provider === 'claude' ? <Path d="M12 3v18M3 12h18M5.6 5.6l12.8 12.8M18.4 5.6 5.6 18.4" stroke={color} strokeWidth={2.4} strokeLinecap="round"/>
        : provider === 'codex' ? <Path d="M5 7l5 5-5 5M12.5 17.5H19" stroke={color} strokeWidth={2.4} strokeLinecap="round" strokeLinejoin="round" fill="none"/>
          : provider === 'gemini' ? <Path d="M12 2c.7 5.3 4.7 9.3 10 10-5.3.7-9.3 4.7-10 10-.7-5.3-4.7-9.3-10-10 5.3-.7 9.3-4.7 10-10Z" fill={color}/>
            : <Circle cx={12} cy={12} r={6.5} stroke={color} strokeWidth={2.4} fill="none"/>}
    </Svg>
  </View>;
}

/** The open run's dot: a slow, soft breath (still under reduced motion or in the background). */
export function PulseDot({color}: {color: string}) {
  const motion = useMotionAllowed();
  const [breath] = useState(() => new Animated.Value(1));
  useEffect(() => {
    if (!motion) { breath.setValue(1); return; }
    const loop = Animated.loop(Animated.sequence([
      Animated.timing(breath, {toValue: 0.35, duration: 900, easing: Easing.inOut(Easing.sin), useNativeDriver: true}),
      Animated.timing(breath, {toValue: 1, duration: 900, easing: Easing.inOut(Easing.sin), useNativeDriver: true}),
    ]));
    loop.start();
    return () => loop.stop();
  }, [breath, motion]);
  return <Animated.View testID="delegation-pulse" style={[styles.dot, {backgroundColor: color, opacity: breath}]}/>;
}

/** A finished run's outcome: a tick (done), a bang in a ring (failed), a small square (stopped), a hollow ring (unknown). */
export function OutcomeGlyph({status}: {status: Delegation['status'] | 'unknown'}) {
  const color = status === 'completed' ? chatColors.statusDone : status === 'failed' ? chatColors.statusFailed : chatColors.textTertiary;
  return <Svg testID={`delegation-outcome-${status}`} width={14} height={14} viewBox="0 0 24 24" accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
    {status === 'completed' ? <Path d="M5 12.5l4.5 4.5L19 7.5" stroke={color} strokeWidth={2.6} strokeLinecap="round" strokeLinejoin="round" fill="none"/>
      : status === 'failed' ? <><Circle cx={12} cy={12} r={9} stroke={color} strokeWidth={2.2} fill="none"/><Path d="M12 7.5v5.5M12 16.5v.2" stroke={color} strokeWidth={2.4} strokeLinecap="round"/></>
        : status === 'unknown' ? <Circle cx={12} cy={12} r={6} stroke={color} strokeWidth={2.2} fill="none"/>
          : <Path d="M8 8h8v8H8z" fill={color}/>}
  </Svg>;
}

export interface DelegationCardViewProps {
  delegation: Delegation;
  language: Language;
  /** The device clock the stopwatch reads (ms). */
  now: number;
  expanded: boolean;
  stop: StopPhase;
  /**
   * The run's state can no longer be known (the task service has no record of it, or it was never confirmed
   * within the longest a run may last): no live clock, no Stop.
   */
  lost?: boolean;
  onToggle: () => void;
  onStop: () => void;
}

/** The card itself, free of state: everything it shows comes from its props. */
export function DelegationCardView({delegation, language, now, expanded, stop, lost = false, onToggle, onStop}: DelegationCardViewProps) {
  const t = delegationTextFor(language);
  const open = isOpen(delegation.status) && !lost;
  const family = providerName[delegation.provider];
  const model = friendlyModel(delegation.model);
  const machine = machineName(delegation);
  const time = lost ? '--:--' : formatElapsed(elapsedOf(delegation, now));
  const chinese = containsChinese(delegation.title) || language === 'zh';
  const turn = delegation.turn > 1 ? t.turn(delegation.turn) : '';
  // The open turn's latest step takes the title's place on the second line (the title stays in the details).
  const live = open && !!delegation.progress;
  const label = [`${family}${model ? ` ${model}` : ''}`, machine && `${t.on} ${machine}`, turn, lost ? t.unknown : t.status[delegation.status],
    lost ? '' : time, live ? `${t.latest}: ${delegation.progress}` : ''].filter(Boolean).join(', ');
  const stopLabel = stop === 'confirm' ? t.confirmStop : stop === 'stopping' ? t.stopping : stop === 'failed' ? t.stopFailed : t.stop;
  return <Pressable testID={`delegation-card-${delegation.taskId}`} onPress={onToggle} accessibilityRole="button" accessibilityLabel={label}
    accessibilityHint={expanded ? t.collapse : t.expand} accessibilityState={{expanded, busy: open}}
    style={({pressed}) => [styles.card, pressed && styles.pressed]}>
    <View style={styles.head}>
      <ProviderMark provider={delegation.provider}/>
      <Text numberOfLines={1} style={[chatType.bodyMdMedium(false), styles.family]}>{family}</Text>
      <Text testID="delegation-model" numberOfLines={1} style={[chatType.bodyMd(false), styles.model]}>{model || t.defaultModel}</Text>
      {delegation.effort === 'max' && <View testID="delegation-max" style={styles.maxBadge}><Text style={[chatType.bodySmMedium(false), styles.maxText]}>max</Text></View>}
      {!!turn && <View testID="delegation-turn" style={styles.turnBadge}><Text numberOfLines={1} style={[chatType.bodySmMedium(language === 'zh'), styles.turnText]}>{turn}</Text></View>}
      <View style={styles.spacer}/>
      {open ? <PulseDot color={chatColors.statusProgress}/> : <OutcomeGlyph status={lost ? 'unknown' : delegation.status}/>}
      <Text testID="delegation-time" accessibilityLabel={time} style={[chatType.bodySmMedium(false), styles.time, !open && styles.timeFrozen]}>{time}</Text>
      {open && <Pressable testID={`delegation-stop-${delegation.taskId}`} onPress={onStop} disabled={stop === 'stopping'} hitSlop={10}
        accessibilityRole="button" accessibilityLabel={stopLabel} accessibilityHint={t.stopHint} accessibilityState={{disabled: stop === 'stopping', busy: stop === 'stopping'}}
        style={({pressed}) => [styles.stop, stop === 'confirm' && styles.stopConfirm, stop === 'stopping' && styles.stopping, pressed && styles.pressed]}>
        <Text numberOfLines={1} style={[chatType.bodySmMedium(language === 'zh'), styles.stopText, stop === 'confirm' && styles.stopConfirmText]}>{stopLabel}</Text>
      </Pressable>}
    </View>
    <View style={styles.sub}>
      {live ? <Text testID="delegation-progress" numberOfLines={1} style={[chatType.bodySm(containsChinese(delegation.progress)), styles.title]}>{delegation.progress}</Text>
        : !!delegation.title && <Text numberOfLines={expanded ? 2 : 1} style={[chatType.bodySm(chinese), styles.title]}>{delegation.title}</Text>}
      {!!machine && <View testID="delegation-machine" style={styles.machine}>
        <Text numberOfLines={1} style={[chatType.bodySm(containsChinese(machine)), styles.machineText]}>{machine}</Text>
        {delegation.backend === 't3' && <View testID="delegation-t3" style={styles.t3}><Text style={[chatType.bodySmMedium(false), styles.t3Text]}>T3</Text></View>}
      </View>}
    </View>
    {expanded && <View testID="delegation-details" style={styles.details}>
      {live && !!delegation.title && <Text numberOfLines={2} style={[chatType.bodySm(chinese), styles.meta]}>{`${t.title} · ${delegation.title}`}</Text>}
      <Text selectable numberOfLines={8} style={[chatType.bodySm(containsChinese(delegation.summary)), styles.summary]}>
        {lost ? t.lost : delegation.summary || t.noSummary}
      </Text>
      {!!delegation.remoteThreadId && <Text selectable numberOfLines={1} style={[chatType.bodySm(language === 'zh'), styles.meta]}>{`${t.thread} · ${delegation.remoteThreadId}`}</Text>}
      {!!delegation.nodeId && <Text numberOfLines={1} style={[chatType.bodySm(language === 'zh'), styles.meta]}>
        {`${t.machine} · ${machine}${delegation.nodeId !== machine ? ` (${delegation.nodeId})` : ''}`}
      </Text>}
      {!!delegation.effort && <Text numberOfLines={1} style={[chatType.bodySm(language === 'zh'), styles.meta]}>{`${t.effort} · ${delegation.effort}`}</Text>}
      <Text selectable numberOfLines={1} style={[chatType.bodySm(language === 'zh'), styles.meta]}>{`${t.task} · ${delegation.taskId}`}</Text>
    </View>}
  </Pressable>;
}

/** A second-by-second clock while `running` is true; frozen otherwise. */
function useClock(running: boolean): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (!running) return;
    // The first tick comes at once (a card remounted after a while must not show a stale reading for a second).
    const first = setTimeout(() => setNow(Date.now()), 0);
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => { clearTimeout(first); clearInterval(timer); };
  }, [running]);
  return now;
}

type StopAction = {type: 'press'} | {type: 'settled'; ok: boolean} | {type: 'expire'};
function stopReducer(phase: StopPhase, action: StopAction): StopPhase {
  if (action.type === 'press') return pressStop(phase).phase;
  if (action.type === 'expire') return phase === 'confirm' ? 'idle' : phase;
  return action.ok ? 'idle' : 'failed';
}

/** One live card: its first state from the reply, then the board's newer records. */
export const DelegationCard = memo(function DelegationCard({base, language, board}: {base: Delegation; language: Language; board?: DelegationBoard}) {
  const source = board ?? sharedDelegationBoard();
  const latest = useSyncExternalStore(source.subscribe, () => source.snapshot(base.taskId));
  const missing = useSyncExternalStore(source.subscribe, () => source.isMissing(base.taskId));
  const delegation = useMemo(() => mergeDelegation(base, latest), [base, latest]);
  const [stale, setStale] = useState(() => isStale(delegation, Date.now(), latest !== undefined));
  const lost = missing || (stale && latest === undefined);
  const open = isOpen(delegation.status) && !missing;
  const now = useClock(open && !lost);
  // A run nobody confirms within the longest a run may last stops ticking (it is re-checked on every tick).
  if (!stale && latest === undefined && isStale(delegation, now, false)) setStale(true);
  const [expanded, toggle] = useReducer((value: boolean) => !value, false);
  const [stop, dispatch] = useReducer(stopReducer, 'idle');
  useEffect(() => open ? source.watch(base.taskId) : undefined, [base.taskId, open, source]);
  useEffect(() => {
    if (stop !== 'confirm') return;
    const timer = setTimeout(() => dispatch({type: 'expire'}), STOP_CONFIRM_MS);
    return () => clearTimeout(timer);
  }, [stop]);
  const onStop = () => {
    const next = pressStop(stop);
    dispatch({type: 'press'});
    if (next.cancel) source.stop(base.taskId).then(() => dispatch({type: 'settled', ok: true}), () => dispatch({type: 'settled', ok: false}));
  };
  return <DelegationCardView delegation={delegation} language={language} now={now} expanded={expanded} stop={stop} lost={lost} onToggle={toggle} onStop={onStop}/>;
});

/**
 * The cards for the runs one reply started, in the order it started them. A run the conversation already shows as a
 * standalone timeline card (chat/standaloneDelegations) is left out here.
 */
export const DelegationCards = memo(function DelegationCards({activity, language}: {activity: readonly Activity[]; language: Language}) {
  const standalone = useContext(StandaloneTaskIds);
  const all = useMemo(() => delegationsFromActivity(activity), [activity]);
  const delegations = standalone.size ? all.filter(delegation => !standalone.has(delegation.taskId)) : all;
  if (!delegations.length) return null;
  return <View testID="delegation-cards" style={styles.list}>
    {delegations.map(delegation => <DelegationCard key={delegation.taskId} base={delegation} language={language}/>)}
  </View>;
});

const styles = themedStyles(() => StyleSheet.create({
  list: {gap: 8, alignSelf: 'stretch'},
  // Compact and quiet: the reply bubble's own surface with a hairline, never wider than the reply column.
  card: {alignSelf: 'stretch', borderRadius: 16, borderWidth: StyleSheet.hairlineWidth * 2, borderColor: chatColors.cardOutline,
    backgroundColor: chatColors.assistantBubble, paddingHorizontal: 12, paddingVertical: 10, gap: 4},
  pressed: {opacity: 0.7},
  head: {flexDirection: 'row', alignItems: 'center', gap: 8, minHeight: 24},
  mark: {alignItems: 'center', justifyContent: 'center'},
  family: {color: chatColors.textPrimary},
  model: {color: chatColors.textSecondary, flexShrink: 1},
  maxBadge: {borderRadius: 4, borderWidth: StyleSheet.hairlineWidth * 2, borderColor: chatColors.textTertiary, paddingHorizontal: 4, height: 16, justifyContent: 'center'},
  maxText: {color: chatColors.textSecondary, fontSize: 10, lineHeight: 12},
  turnBadge: {borderRadius: 4, paddingHorizontal: 4, height: 16, justifyContent: 'center', backgroundColor: chatColors.fillControl, flexShrink: 0},
  turnText: {color: chatColors.textSecondary, fontSize: 10, lineHeight: 12},
  spacer: {flex: 1},
  dot: {width: 8, height: 8, borderRadius: 4},
  time: {color: chatColors.textSecondary, fontVariant: ['tabular-nums'], minWidth: 38, textAlign: 'right'},
  timeFrozen: {color: chatColors.textTertiary},
  stop: {height: 24, borderRadius: 12, paddingHorizontal: 10, justifyContent: 'center', borderWidth: StyleSheet.hairlineWidth * 2, borderColor: chatColors.textTertiary},
  stopConfirm: {backgroundColor: chatColors.pill, borderColor: chatColors.pill},
  stopping: {opacity: 0.6},
  stopText: {color: chatColors.textPrimary},
  stopConfirmText: {color: chatColors.pillText},
  // The second line starts under the family name (22 dp mark + 8 dp gap).
  sub: {flexDirection: 'row', alignItems: 'center', gap: 8, paddingLeft: 30},
  title: {color: chatColors.textTertiary, flex: 1},
  machine: {flexDirection: 'row', alignItems: 'center', gap: 4, height: 20, borderRadius: 10, paddingHorizontal: 8, backgroundColor: chatColors.fillControl, maxWidth: '55%'},
  machineText: {color: chatColors.textSecondary, flexShrink: 1},
  t3: {borderRadius: 4, paddingHorizontal: 3, backgroundColor: chatColors.fillControl},
  t3Text: {color: chatColors.textPrimary, fontSize: 10, lineHeight: 12},
  details: {paddingLeft: 30, paddingTop: 4, gap: 4},
  summary: {color: chatColors.textSecondary},
  meta: {color: chatColors.textTertiary},
}));
