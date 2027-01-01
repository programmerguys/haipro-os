/**
 * Inspired by pingdotgg/t3code (MIT License): its work log and the "Worked for …" fold above a finished answer.
 *
 * A reply's process trace. While the turn runs, every step shows as it happens: the reasoning heading, each
 * command ("Running git"), edit ("Edited src/app.ts"), search, sub-agent or phone tool, with a breathing dot on
 * the step at work and a live stopwatch. The moment the turn ends the steps fold into one quiet line above the
 * answer ("已执行 8 步操作 · 24秒 ▸"), which opens again on a tap. A step with output (a command's, an edit's paths,
 * the full reasoning) opens on its own tap.
 *
 * Every assistant reply draws this: TAKU's single chat, a Task and a project's conversation alike.
 */
import React, {memo, useEffect, useMemo, useState} from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';
import Svg, {Path} from 'react-native-svg';
import {textFor, type Language, type TextKey} from '../i18n';
import {fill, taskTraceTextFor} from '../i18n/taskTrace';
import {
  LIVE_TAIL, followTurn, foldSummary, formatDuration, initialFold, isFoldOpen, toggleFold, traceCounts, traceSteps, turnClock, visibleSteps,
  type TraceBlock, type TraceCounts, type TraceStep,
} from '../model/taskTrace';
import type {ItemStatus} from '../model/session';
import {containsChinese} from '../theme';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {OutcomeGlyph, PulseDot} from './DelegationCard';
import {TraceIcon} from './TaskGlyphs';

/** Ticks once a second while [running], so the live stopwatch moves; still otherwise. */
function useSecondClock(running: boolean): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (!running) return;
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, [running]);
  return now;
}

export function Chevron({open, color, size = 12}: {open: boolean; color?: string; size?: number}) {
  return <Svg width={size} height={size} viewBox="0 0 24 24" style={{transform: [{rotate: open ? '90deg' : '0deg'}]}}
    accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
    <Path d="M9 5.5l6.5 6.5L9 18.5" stroke={color ?? chatColors.textTertiary} strokeWidth={2.4} strokeLinecap="round" strokeLinejoin="round" fill="none"/>
  </Svg>;
}

/** One step: its glyph, its one line, and what it is doing; a step with output opens to it. */
export const TraceRow = memo(function TraceRow({step, language, whole = false}: {step: TraceStep; language: Language; whole?: boolean}) {
  const [open, setOpen] = useState(false);
  const running = step.status === 'running';
  const failed = step.status === 'failed';
  const canOpen = !!step.detail && step.detail !== step.label;
  const ink = running ? chatColors.textPrimary : failed ? chatColors.statusFailed : chatColors.textTertiary;
  const t = taskTraceTextFor(language);
  return <View testID={`trace-step-${step.id}`}>
    <Pressable disabled={!canOpen} onPress={() => setOpen(value => !value)} accessibilityRole={canOpen ? 'button' : 'text'}
      accessibilityState={canOpen ? {expanded: open} : undefined} accessibilityLabel={step.label}
      style={({pressed}) => [styles.row, pressed && styles.pressed]}>
      <View style={styles.icon}><TraceIcon kind={step.kind} color={failed ? chatColors.statusFailed : running ? chatColors.textSecondary : undefined}/></View>
      <Text numberOfLines={1} style={[chatType.bodySm(containsChinese(step.label)), styles.label, {color: ink}, step.kind === 'note' && styles.note]}>{step.label}</Text>
      {running ? <PulseDot color={chatColors.statusProgress}/> : failed ? <OutcomeGlyph status="failed"/> : null}
      {canOpen && <Chevron open={open} size={10}/>}
    </Pressable>
    {open && <View testID={`trace-detail-${step.id}`} style={styles.detail}>
      <Text selectable numberOfLines={whole ? undefined : 14} style={[step.kind === 'command' ? styles.code : chatType.bodySm(containsChinese(step.detail)), styles.detailText]}>
        {step.detail || t.noOutput}
      </Text>
    </View>}
  </View>;
});

/**
 * The trace for one Task reply. [now] may be given by a host that already ticks (the gallery); otherwise the
 * trace keeps its own one-second clock while the turn runs.
 */
export const TaskTrace = memo(function TaskTrace({block, language, now: givenNow}: {block: TraceBlock; language: Language; now?: number}) {
  const t = taskTraceTextFor(language);
  const translate = useMemo(() => {
    const base = textFor(language);
    return (key: string) => base(key as TextKey);
  }, [language]);
  const steps = useMemo(() => traceSteps(block, t, translate), [block, t, translate]);
  const counts = useMemo(() => traceCounts(block), [block]);
  const ticking = useSecondClock(block.active && givenNow === undefined);
  const durationMs = turnClock.observe(block, givenNow ?? ticking);
  return <TraceView id={block.id} steps={steps} counts={counts} active={block.active} status={block.status} durationMs={durationMs} language={language}/>;
});

/**
 * The trace itself, for any source of steps (a Task reply, a computer's delegated run): the live line or the fold,
 * and the steps under it while open.
 */
export function TraceView({id, steps, counts, active, status, durationMs, language, defaultOpen, whole}: {
  id: string; steps: readonly TraceStep[]; counts: TraceCounts; active: boolean; status: ItemStatus; durationMs: number | null; language: Language;
  /** The gallery's opened sample and a run's own page; the chat always starts from the turn's own state. */
  defaultOpen?: boolean;
  /** An opened step shows all of its output, not its first lines (the run's own page). */
  whole?: boolean;
}) {
  const t = taskTraceTextFor(language);
  const [fold, setFold] = useState(() => defaultOpen === undefined ? initialFold(active) : {active, choice: defaultOpen});
  const [showAll, setShowAll] = useState(false);
  // The turn ending folds the trace (and a new run opens it), whatever was chosen before.
  const followed = followTurn(fold, active);
  if (followed !== fold) setFold(followed);
  if (!steps.length) return null;
  const open = isFoldOpen(followed);
  const {hidden, shown} = visibleSteps(steps, active, showAll);
  const chinese = language === 'zh';
  const summary = active
    ? durationMs !== null && durationMs >= 1000 ? fill(t.liveFor, {duration: formatDuration(durationMs, language)}) : t.live
    : foldSummary({status}, counts, durationMs, t, language);
  return <View testID={`task-trace-${id}`} style={styles.root}>
    <Pressable testID={`task-trace-toggle-${id}`} accessibilityRole="button" accessibilityState={{expanded: open}}
      accessibilityLabel={`${summary}. ${open ? t.collapseTrace : t.expandTrace}`} onPress={() => setFold(toggleFold)} hitSlop={6}
      style={({pressed}) => [styles.bar, pressed && styles.pressedOpacity]}>
      {active ? <PulseDot color={chatColors.statusProgress}/> : null}
      <Text testID={`task-trace-summary-${id}`} numberOfLines={1} style={[chatType.bodySm(chinese), active ? styles.liveText : styles.summary]}>{summary}</Text>
      <Chevron open={open}/>
    </Pressable>
    {open && <View testID={`task-trace-steps-${id}`} style={styles.steps}>
      {hidden > 0 && <Pressable accessibilityRole="button" onPress={() => setShowAll(true)} style={({pressed}) => [styles.row, pressed && styles.pressed]}>
        <Text style={[chatType.bodySm(chinese), styles.more]}>{fill(t.earlier, {count: hidden})}</Text>
      </Pressable>}
      {shown.map(step => <TraceRow key={step.id} step={step} language={language} whole={whole}/>)}
      {showAll && active && steps.length > LIVE_TAIL && <Pressable accessibilityRole="button"
        onPress={() => setShowAll(false)} style={({pressed}) => [styles.row, pressed && styles.pressed]}>
        <Text style={[chatType.bodySm(chinese), styles.more]}>{t.showLess}</Text>
      </Pressable>}
    </View>}
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  root: {alignSelf: 'stretch', gap: 2},
  // The fold: one quiet line, no surface of its own, so a finished turn reads as its answer.
  bar: {flexDirection: 'row', alignItems: 'center', gap: 6, minHeight: 24, alignSelf: 'flex-start', maxWidth: '100%'},
  summary: {color: chatColors.textTertiary, flexShrink: 1},
  liveText: {color: chatColors.textSecondary, flexShrink: 1},
  // The steps hang from a hairline under the fold, like t3code's grouped work rows.
  steps: {marginLeft: 3, paddingLeft: 9, borderLeftWidth: StyleSheet.hairlineWidth * 2, borderLeftColor: chatColors.hairline, gap: 0},
  row: {flexDirection: 'row', alignItems: 'center', gap: 6, minHeight: 24, borderRadius: 6, paddingHorizontal: 2},
  pressed: {backgroundColor: chatColors.fillControl},
  pressedOpacity: {opacity: 0.7},
  icon: {width: 16, alignItems: 'center'},
  label: {flex: 1},
  note: {fontStyle: 'italic'},
  more: {color: chatColors.textTertiary},
  detail: {marginLeft: 22, marginTop: 2, marginBottom: 6, borderRadius: 8, backgroundColor: chatColors.fillControl, paddingHorizontal: 8, paddingVertical: 6},
  detailText: {color: chatColors.textSecondary},
  code: {fontFamily: 'TakuCode', fontSize: 11, lineHeight: 15, color: chatColors.textSecondary},
}));
