/**
 * A Task's run, pulled up from the bottom over the conversation (about 85 % of the screen; the grabber row's Close or
 * a tap on the dimmed conversation puts it away). Deliberately not a chat: no bubbles, no left and right. It reads as
 * an execution record, top to bottom:
 *
 *  1. The grabber and the meta row: the Task's title, who runs it (`🖥① Mac mini · Opus 5.5`), its status and time.
 *  2. The prompt block, pinned first: the instruction the Task was given, behind a thick left rule and a PROMPT label.
 *     Past four lines it folds to four with `Show all ⌄` / `Show less ⌃`, so the live steps are in view at once.
 *  3. The run blocks in time order: thinking, a command, a file change, a search or other tool, the result. The block
 *     the run is writing now stays open with a pulsing cursor; every other block is one compact line that opens to
 *     its full output on a tap.
 *  4. A steer, an instruction added halfway, is a block across the record (dashed edge, thick left rule,
 *     `↳ Steer` label and time, its text), with the work it caused flowing on below it.
 *  5. One line at the bottom to steer the Task, Send, and Stop while it runs.
 *
 * While the run is open and has recorded nothing yet, a soft pulsing block says it is waiting for output; a read that
 * failed once never replaces blocks already shown (hooks/taskRunFeed keeps them).
 *
 * It holds no run state: the host passes the record (hooks/taskRunFeed) and the two writes.
 */
import React, {useEffect, useRef, useState} from 'react';
import {TaskCapabilityRegion} from './TaskCapabilityRegion';
import {anchorAt, taskContinuity, type TaskCarry} from './taskContinuity';
import {Animated, Easing, Pressable, ScrollView, StyleSheet, Text, TextInput, View} from 'react-native';
import {RoundButton} from './ChatOverlays';
import {chatColors, chatMetrics, chatType, themedStyles} from './chatTheme';
import {DeviceBadge, TraceIcon} from './TaskGlyphs';
import {StatusMark, statusWord, useClock} from './TopTaskStrip';
import {useMotionAllowed} from './useMotionAllowed';
import {containsChinese} from '../theme';
import {projectsTextFor, type ProjectsText} from '../i18n/projects';
import {friendlyModel} from '../model/delegation';
import {shortDuration, stripDuration, stripOpen, type StripTask} from '../model/projects';
import {liveBlockId, PROMPT_LINES, promptLooksLong, type SteerBlock, type TaskRunView, type WorkBlock} from '../model/taskRun';
import type {TraceKind} from '../model/taskTrace';

type Language = 'en' | 'zh';

/** The sheet's share of the host's height. */
export const SHEET_SHARE = 0.85;

const traceIcon: Record<WorkBlock['kind'], TraceKind> = {thinking: 'thinking', command: 'command', file: 'edit', search: 'search', tool: 'tool', result: 'note'};
const kindLabel = (kind: WorkBlock['kind'], t: ProjectsText): string => ({thinking: t.kindThinking, command: t.kindCommand, file: t.kindFile,
  search: t.kindSearch, tool: t.kindTool, result: t.kindResult})[kind];

export function clockTime(ms: number): string {
  if (!ms) return '';
  const date = new Date(ms);
  return `${String(date.getHours()).padStart(2, '0')}:${String(date.getMinutes()).padStart(2, '0')}`;
}

export interface TaskRunSheetProps {
  task: StripTask;
  view: TaskRunView;
  language: Language;
  /** A fixed clock (the gallery, tests); absent, the running time follows the clock. */
  now?: number;
  /** The host's full height (dp), for the sheet's 85 %. */
  hostHeight: number;
  /** The keyboard's (or the gesture bar's) height under the sheet. */
  bottomInset: number;
  loading?: boolean;
  failed?: boolean;
  canSteer?: boolean;
  /** Sends a steer; rejects with `code` when it was not taken (the text then goes back into the box). */
  onSteer: (text: string) => Promise<void>;
  onStop?: () => Promise<void>;
  onEdit?: () => void;
  onClose: () => void;
  /** Opens with these blocks expanded (the gallery). */
  initialExpanded?: readonly string[];
  initialDraft?: string;
  carry?: TaskCarry;
  hostFocused?: boolean;
}

export function TaskRunSheet({task, view, language, now: fixedNow, hostHeight, bottomInset, loading = false, failed = false, canSteer = true,
  onSteer, onStop, onClose, onEdit, initialExpanded = [], initialDraft = '', carry, hostFocused = true}: TaskRunSheetProps) {
  const t = projectsTextFor(language), zh = language === 'zh';
  const motion = useMotionAllowed();
  const height = Math.round(hostHeight * SHEET_SHARE);
  const [rise] = useState(() => new Animated.Value(motion ? 1 : 0));
  useEffect(() => {
    Animated.timing(rise, {toValue: 0, duration: motion ? 280 : 0, easing: Easing.bezier(0.22, 1, 0.36, 1), useNativeDriver: true}).start();
  }, [rise, motion]);
  const [continuity] = useState(() => taskContinuity(carry));
  const input = useRef<React.ComponentRef<typeof TextInput>>(null);
  const scroller = useRef<React.ComponentRef<typeof ScrollView>>(null);
  const rows = useRef(new Map<string, number>());
  const pendingAnchor = useRef(continuity.saved);
  const [expanded, setExpanded] = useState<ReadonlySet<string>>(() => new Set(continuity.saved?.expanded ?? initialExpanded));
  const [draft, setDraft] = useState(continuity.draft || initialDraft);
  const [sending, setSending] = useState(false);
  const [notice, setNotice] = useState(continuity.saved?.pending
    ? (zh ? '上次操作的结果待核实，未重复提交。' : 'Check the previous operation. It was not repeated.') : '');
  const [stopping, setStopping] = useState(false);
  const open = stripOpen(task);
  const now = useClock(open, fixedNow);
  const live = liveBlockId(view, open);
  useEffect(() => continuity.mount(), [continuity]);
  useEffect(() => {
    if (!hostFocused) continuity.blur();
  }, [hostFocused, continuity]);
  useEffect(() => { continuity.patch({expanded: [...expanded]}); }, [continuity, expanded]);
  useEffect(() => {
    const prior = continuity.saved;
    if (!prior?.focused || !hostFocused || !open || !canSteer) return;
    const length = continuity.draft.length;
    const frame = requestAnimationFrame(() => {
      input.current?.focus();
      input.current?.setSelection(Math.min(prior.selStart, length), Math.min(prior.selEnd, length));
    });
    return () => cancelAnimationFrame(frame);
  }, [continuity, hostFocused, open, canSteer]);
  const rememberRow = (id: string, y: number) => {
    rows.current.set(id, y);
    const prior = pendingAnchor.current;
    if (prior?.anchor && prior.anchor === id) {
      pendingAnchor.current = null;
      scroller.current?.scrollTo({y: y + prior.offset, animated: false});
    }
  };
  const typed = (value: string) => {
    setDraft(value);
    continuity.updateDraft(value);
  };
  const toggle = (id: string) => setExpanded(previous => {
    const next = new Set(previous);
    if (next.has(id)) next.delete(id); else next.add(id);
    return next;
  });
  const send = async () => {
    const text = draft.trim();
    if (!text || sending || !continuity.command('steer')) return;
    setSending(true);
    setNotice('');
    setDraft('');
    try {
      await onSteer(text);
      continuity.updateDraft('');
    } catch (problem) {
      const code = (problem as {code?: unknown})?.code;
      typed(draft);
      setNotice(code === 'DELEGATE_BUSY' ? t.steerBusy : code === 'STEER_UNSUPPORTED' ? t.steerUnsupported : t.steerFailed);
    } finally {
      continuity.finish();
      setSending(false);
    }
  };
  const stop = async () => {
    if (!onStop || stopping || !continuity.command('stop')) return;
    setStopping(true);
    try { await onStop(); } catch { /* The status read shows whether it stopped. */ } finally { continuity.finish(); setStopping(false); }
  };
  const model = friendlyModel(task.model ?? '');
  const who = [task.device?.label ?? t.thisPhone, model].filter(Boolean).join(' · ');
  return <View style={StyleSheet.absoluteFill} pointerEvents="box-none"
    onTouchStart={() => continuity.hold('gesture', true)}
    onTouchEnd={e => { if (!e.nativeEvent.touches.length) continuity.hold('gesture', false); }}
    onTouchCancel={() => continuity.hold('gesture', false)}>
    <Pressable testID="task-sheet-scrim" accessibilityLabel={t.close} onPress={onClose} style={[StyleSheet.absoluteFill, styles.scrim]}/>
    <Animated.View testID="task-sheet" accessibilityViewIsModal
      style={[styles.sheet, {height, transform: [{translateY: rise.interpolate({inputRange: [0, 1], outputRange: [0, height]})}]}]}>
      <View style={styles.grabberRow}><View style={styles.grabber}/></View>
      <View style={styles.meta}>
        <View style={styles.grow}>
          <Text testID="task-sheet-title" accessibilityRole="header" numberOfLines={2} style={[chatType.bodyLgMedium(containsChinese(task.title)), styles.primary]}>{task.title}</Text>
          <View style={styles.metaLine}>
            {task.device ? <DeviceBadge kind={task.device.kind} number={task.device.number || undefined} size={13} color={chatColors.textTertiary}/>
              : <DeviceBadge kind="phone" size={13} color={chatColors.textTertiary}/>}
            <Text testID="task-sheet-who" numberOfLines={1} style={[chatType.bodySm(zh), styles.tertiary, styles.shrink]}>{who}</Text>
            <Text style={[chatType.bodySm(), styles.placeholder]}>·</Text>
            <View style={styles.mark}><StatusMark status={task.status}/></View>
            <Text testID="task-sheet-status" numberOfLines={1} style={[chatType.bodySm(zh), styles.tertiary]}>
              {`${statusWord(task.status, language)} ${shortDuration(stripDuration(task, now), language)}`}</Text>
          </View>
        </View>
        {onEdit && <Pressable testID="task-edit-here" accessibilityRole="button" onPress={onEdit}
          style={{minHeight: 44, justifyContent: 'center', paddingHorizontal: 8}}>
          <Text style={[chatType.bodySmMedium(zh), styles.secondary]}>{zh ? '修改这里' : 'Edit here'}</Text>
        </Pressable>}
        <RoundButton icon="close" iconSize={16} size={36} label={t.close} testID="task-sheet-close" onPress={onClose}/>
      </View>
      <ScrollView ref={scroller} testID="task-sheet-blocks"
        scrollEventThrottle={100}
        onScrollBeginDrag={() => { pendingAnchor.current = null; }}
        onContentSizeChange={() => {
          const prior = pendingAnchor.current;
          if (prior && !loading && !view.blocks.some(block => block.id === prior.anchor)) {
            pendingAnchor.current = null;
            scroller.current?.scrollTo({y: prior.y, animated: false});
          }
        }}
        onScroll={event => {
          if (pendingAnchor.current === null) continuity.patch(anchorAt(rows.current, event.nativeEvent.contentOffset.y));
        }} style={styles.grow} contentContainerStyle={styles.blocks} keyboardShouldPersistTaps="handled">
        <PromptBlock text={view.prompt} t={t} language={language}/>
        {carry && hostFocused && <TaskCapabilityRegion key={carry.identity} task={task} language={language}/>}
        {view.blocks.map(block => block.kind === 'steer'
          ? <SteerBlockView key={block.id} block={block} t={t} onPosition={rememberRow}/>
          : <WorkBlockView key={block.id} block={block} t={t} onPosition={rememberRow} live={block.id === live} expanded={block.id === live || expanded.has(block.id)}
            onToggle={() => toggle(block.id)}/>)}
        {open && !failed && !view.blocks.length && <WaitingBlock text={loading ? t.loadingRun : t.waitingOutput} zh={zh}/>}
        {!open && loading && !view.blocks.length && <Text style={[chatType.bodyMd(zh), styles.tertiary, styles.note]}>{t.loadingRun}</Text>}
        {!loading && failed && !view.blocks.length && <Text testID="task-sheet-unavailable" style={[chatType.bodyMd(zh), styles.tertiary, styles.note]}>{t.runUnavailable}</Text>}
        {!open && !loading && !failed && !view.blocks.length && <Text style={[chatType.bodyMd(zh), styles.tertiary, styles.note]}>{t.noBlocks}</Text>}
      </ScrollView>
      <View style={[styles.bar, {paddingBottom: Math.max(12, bottomInset + 12)}]}>
        {!!notice && <Text testID="task-sheet-notice" accessibilityLiveRegion="polite" style={[chatType.bodySm(zh), styles.notice]}>{notice}</Text>}
        <View style={styles.barRow}>
          <TextInput ref={input} testID="task-steer-input" value={draft} onChangeText={typed} editable={canSteer && !sending}
            onFocus={() => { continuity.hold('editor', true); continuity.patch({focused: true}); }}
            onBlur={() => { continuity.hold('editor', false); continuity.patch({focused: false}); }}
            onSelectionChange={event => {
              const {start, end} = event.nativeEvent.selection;
              continuity.patch({selStart: start, selEnd: end});
            }}
            placeholder={t.steerPlaceholder} placeholderTextColor={chatColors.placeholder} accessibilityLabel={t.steerPlaceholder}
            returnKeyType="send" onSubmitEditing={() => { void send(); }} blurOnSubmit={false}
            style={[chatType.bodyMd(containsChinese(draft) || zh), styles.primary, styles.input]}/>
          <Pressable testID="task-steer-send" accessibilityRole="button" accessibilityLabel={t.send}
            accessibilityState={{disabled: !draft.trim() || sending || !canSteer}} disabled={!draft.trim() || sending || !canSteer}
            onPress={() => { void send(); }} style={({pressed}) => [styles.send, (!draft.trim() || !canSteer) && styles.disabled, pressed && styles.pressed]}>
            <Text style={[chatType.bodyMdMedium(zh), {color: chatColors.pillText}]}>{t.send}</Text>
          </Pressable>
          {open && onStop && <Pressable testID="task-stop" accessibilityRole="button" accessibilityLabel={stopping ? t.stopping : t.stop}
            onPress={() => { void stop(); }} disabled={stopping} style={({pressed}) => [styles.stop, pressed && styles.pressed]}>
            <View style={styles.stopSquare}/>
          </Pressable>}
        </View>
      </View>
    </Animated.View>
  </View>;
}

/** The instruction the Task was given, pinned first; past four lines folded, with a quiet toggle under it. */
export function PromptBlock({text, t, language, initiallyExpanded = false}: {text: string; t: ProjectsText; language: Language; initiallyExpanded?: boolean}) {
  const [expanded, setExpanded] = useState(initiallyExpanded);
  // The real line count once the full text was laid out (native); until then (and on web) the estimate decides.
  const [layout, setLayout] = useState<{text: string; lines: number} | null>(null);
  const measured = layout?.text === text ? layout.lines : null;
  const long = !!text && (measured !== null ? measured > PROMPT_LINES : promptLooksLong(text));
  const style = [chatType.bodyMd(containsChinese(text) || language === 'zh'), text ? styles.primary : styles.placeholder];
  return <View testID="task-prompt-block" style={styles.prompt}>
    <Text style={[chatType.bodySmMedium(language === 'zh'), styles.label]}>{t.prompt}</Text>
    <View>
      <Text testID="task-prompt-text" selectable numberOfLines={long && !expanded ? PROMPT_LINES : undefined} style={style}>{text || t.noPrompt}</Text>
      {/* Lays the full text out unseen once, to learn its real line count. */}
      {!!text && measured === null && <Text accessible={false} importantForAccessibility="no-hide-descendants" style={[style, styles.measure]} pointerEvents="none"
        onTextLayout={event => setLayout({text, lines: event.nativeEvent.lines.length})}>{text}</Text>}
    </View>
    {long && <Pressable testID="task-prompt-toggle" accessibilityRole="button" accessibilityState={{expanded}} hitSlop={8}
      accessibilityLabel={expanded ? t.promptCollapse : t.promptExpand} onPress={() => setExpanded(value => !value)} style={styles.promptToggle}>
      <Text style={[chatType.bodySm(language === 'zh'), styles.tertiary]}>{expanded ? `${t.promptCollapse} ⌃` : `${t.promptExpand} ⌄`}</Text>
    </Pressable>}
  </View>;
}

/** An open run with nothing recorded yet: one soft pulsing line where the first step will appear. */
export function WaitingBlock({text, zh}: {text: string; zh: boolean}) {
  const motion = useMotionAllowed();
  const [pulse] = useState(() => new Animated.Value(1));
  useEffect(() => {
    if (!motion) { pulse.setValue(1); return; }
    const loop = Animated.loop(Animated.sequence([
      Animated.timing(pulse, {toValue: 0.35, duration: 700, useNativeDriver: true}),
      Animated.timing(pulse, {toValue: 1, duration: 700, useNativeDriver: true}),
    ]));
    loop.start();
    return () => loop.stop();
  }, [pulse, motion]);
  return <Animated.View testID="task-sheet-waiting" accessibilityLiveRegion="polite" style={[styles.block, styles.waiting, {opacity: pulse}]}>
    <View style={styles.waitingDot}/>
    <Text style={[chatType.bodyMd(zh), styles.tertiary, styles.grow]}>{text}</Text>
  </Animated.View>;
}

/** One step of the run: a compact line, open to its full output on a tap; the live one open with a pulsing cursor. */
export function WorkBlockView({block, t, live, expanded, onToggle, onPosition}: {onPosition?: (id: string, y: number) => void; block: WorkBlock; t: ProjectsText; live: boolean; expanded: boolean; onToggle: () => void}) {
  const failed = block.status === 'failed';
  const ink = failed ? chatColors.statusFailed : block.kind === 'result' ? chatColors.textSecondary : chatColors.textTertiary;
  const hasDetail = !!block.detail.trim() && block.detail.trim() !== block.title.trim();
  const title = block.title || kindLabel(block.kind, t);
  return <View onLayout={event => onPosition?.(block.id, event.nativeEvent.layout.y)} testID={`run-block-${block.id}`} style={[styles.block, block.kind === 'result' && styles.resultBlock, live && styles.liveBlock]}>
    <Pressable testID={`run-block-toggle-${block.id}`} accessibilityRole="button" accessibilityState={{expanded}} disabled={live || !hasDetail}
      accessibilityLabel={`${kindLabel(block.kind, t)}: ${title}${hasDetail ? `, ${expanded ? t.showLess : t.showMore}` : ''}`}
      onPress={onToggle} style={styles.blockHead}>
      <TraceIcon kind={traceIcon[block.kind]} size={14} color={ink}/>
      <Text numberOfLines={1} style={[chatType.bodySm(), styles.kind, {color: ink}]}>{kindLabel(block.kind, t)}</Text>
      <Text numberOfLines={expanded ? 3 : 1} style={[chatType.bodyMd(containsChinese(title)), block.kind === 'result' ? styles.primary : styles.secondary, styles.grow]}>{title}</Text>
      {live ? <PulseCursor/> : hasDetail ? <Text style={[chatType.bodySm(), styles.placeholder]}>{expanded ? '–' : '+'}</Text> : null}
    </Pressable>
    {expanded && hasDetail && <Text testID={`run-block-detail-${block.id}`} selectable
      style={[block.kind === 'result' || block.kind === 'thinking' ? chatType.bodyMd(containsChinese(block.detail)) : styles.code, styles.secondary]}>
      {block.detail.trim()}{live ? ' ▍' : ''}</Text>}
  </View>;
}

/** An instruction added halfway: across the record, with the work it caused flowing on below. */
export function SteerBlockView({block, t, onPosition}: {onPosition?: (id: string, y: number) => void; block: SteerBlock; t: ProjectsText}) {
  const time = clockTime(block.atMs);
  return <View onLayout={event => onPosition?.(block.id, event.nativeEvent.layout.y)} testID={`steer-block-${block.id}`} style={styles.steer}>
    <View style={styles.steerHead}>
      <Text style={[chatType.bodySmMedium(true), styles.steerLabel]}>{t.steerLabel}</Text>
      {!!time && <Text style={[chatType.bodySm(), styles.placeholder]}>{time}</Text>}
      {block.pending && <Text testID={`steer-pending-${block.id}`} style={[chatType.bodySm(true), styles.placeholder]}>{t.steerPending}</Text>}
    </View>
    <Text selectable style={[chatType.bodyMd(containsChinese(block.text)), styles.primary]}>{block.text || '…'}</Text>
  </View>;
}

/** The live block's cursor: a soft blink (still under reduced motion). */
function PulseCursor() {
  const motion = useMotionAllowed();
  const [blink] = useState(() => new Animated.Value(1));
  useEffect(() => {
    if (!motion) { blink.setValue(1); return; }
    const loop = Animated.loop(Animated.sequence([
      Animated.timing(blink, {toValue: 0.2, duration: 520, useNativeDriver: true}),
      Animated.timing(blink, {toValue: 1, duration: 520, useNativeDriver: true}),
    ]));
    loop.start();
    return () => loop.stop();
  }, [blink, motion]);
  return <Animated.View testID="run-live-cursor" style={[styles.cursor, {opacity: blink}]}/>;
}

const styles = themedStyles(() => StyleSheet.create({
  scrim: {backgroundColor: chatColors.scrim},
  sheet: {position: 'absolute', left: 0, right: 0, bottom: 0, borderTopLeftRadius: 24, borderTopRightRadius: 24, overflow: 'hidden',
    backgroundColor: chatColors.popover, borderWidth: StyleSheet.hairlineWidth, borderBottomWidth: 0, borderColor: chatColors.hairline},
  grabberRow: {alignItems: 'center', paddingTop: 8, paddingBottom: 4},
  grabber: {width: 36, height: 4, borderRadius: 2, backgroundColor: chatColors.hairline},
  meta: {flexDirection: 'row', alignItems: 'flex-start', gap: 12, paddingHorizontal: chatMetrics.side + 4, paddingTop: 4, paddingBottom: 12,
    borderBottomWidth: StyleSheet.hairlineWidth, borderBottomColor: chatColors.hairline},
  metaLine: {flexDirection: 'row', alignItems: 'center', gap: 6, marginTop: 4},
  mark: {width: 14, alignItems: 'center', justifyContent: 'center'},
  blocks: {paddingHorizontal: chatMetrics.side, paddingTop: 16, paddingBottom: 24, gap: 8},
  prompt: {gap: 6, paddingVertical: 12, paddingHorizontal: 14, borderLeftWidth: 4, borderLeftColor: chatColors.textSecondary, borderRadius: 6,
    backgroundColor: chatColors.fillControl, marginBottom: 8},
  label: {color: chatColors.textTertiary, letterSpacing: 1},
  measure: {position: 'absolute', left: 0, right: 0, top: 0, opacity: 0},
  promptToggle: {alignSelf: 'flex-start', paddingVertical: 2},
  waiting: {flexDirection: 'row', alignItems: 'center', gap: 10, borderStyle: 'dashed'},
  waitingDot: {width: 8, height: 8, borderRadius: 4, backgroundColor: chatColors.statusProgress},
  block: {gap: 8, paddingVertical: 10, paddingHorizontal: 12, borderRadius: 10, borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  resultBlock: {backgroundColor: chatColors.selection},
  liveBlock: {borderColor: chatColors.statusProgress},
  blockHead: {flexDirection: 'row', alignItems: 'center', gap: 8},
  kind: {width: 76, flexShrink: 0},
  code: {fontFamily: 'TakuCode', fontSize: 12, lineHeight: 17},
  cursor: {width: 7, height: 14, borderRadius: 1, backgroundColor: chatColors.statusProgress},
  steer: {gap: 6, marginVertical: 6, paddingVertical: 12, paddingHorizontal: 14, borderRadius: 10, borderWidth: 1, borderStyle: 'dashed',
    borderColor: chatColors.statusAttention, borderLeftWidth: 4, borderLeftColor: chatColors.statusAttention},
  steerHead: {flexDirection: 'row', alignItems: 'center', gap: 8},
  steerLabel: {color: chatColors.statusAttention},
  note: {paddingHorizontal: 4, paddingVertical: 8},
  bar: {gap: 6, paddingHorizontal: chatMetrics.side, paddingTop: 10, borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: chatColors.hairline,
    backgroundColor: chatColors.popover},
  barRow: {flexDirection: 'row', alignItems: 'center', gap: 8},
  input: {flex: 1, height: 40, paddingHorizontal: 14, paddingVertical: 0, borderRadius: 20, backgroundColor: chatColors.fillControl},
  send: {height: 40, paddingHorizontal: 16, borderRadius: 20, alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.pill},
  stop: {width: 40, height: 40, borderRadius: 20, alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.stopFill},
  stopSquare: {width: 12, height: 12, borderRadius: 2, backgroundColor: chatColors.stopGlyph},
  notice: {color: chatColors.statusAttention},
  disabled: {opacity: 0.4},
  pressed: {opacity: 0.7},
  primary: {color: chatColors.textPrimary},
  secondary: {color: chatColors.textSecondary},
  tertiary: {color: chatColors.textTertiary},
  placeholder: {color: chatColors.textPlaceholder},
  shrink: {flexShrink: 1},
  grow: {flex: 1, minWidth: 0},
}));
