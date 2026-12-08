/**
 * The sidebar's Task rows, drawn to one quiet frame: the title with only a time (or a small status dot) at the end,
 * and under it one line of tertiary ink. A computer's run puts a small monochrome device glyph with its number
 * (`🖥①`) at the start of that line, then the model; this phone's Tasks carry no glyph at all. A conversation imported
 * from a computer and not yet taken over adds one small mark of the tool it came from (T3 Code, Codex, Claude Code)
 * beside its title, and loses it once taken over. No borders, no fills, colour only for the dots.
 *
 * Which devices exist, their numbers and their presence are told by the filter panel (chat/TaskFilterMenu), not by
 * the list.
 */
import React, {memo} from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';
import type {Computer} from '../model/computers';
import {isOpen, modelLabel, type Delegation} from '../model/delegation';
import type {ExternalSession} from '../model/externalSessions';
import {sourceName} from '../model/externalSessions';
import {fill, taskTraceTextFor} from '../i18n/taskTrace';
import {taskListTextFor} from '../i18n/taskList';
import {containsChinese} from '../theme';
import {ChromeIcon} from './ChromeIcon';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {listTime} from './homeModel';
import {DeviceBadge, OriginIcon} from './TaskGlyphs';

type Language = 'en' | 'zh';

/** A computer's spoken name with its number: "Computer 1, Mac mini, online". */
export function computerLabel(computer: Computer, language: Language): string {
  const t = taskTraceTextFor(language);
  const presence = computer.presence === 'online' ? t.online : computer.presence === 'offline' ? t.offline : t.idle;
  return `${fill(t.computer, {n: computer.number})}, ${computer.label}, ${presence}`;
}

/** A run's state in a word: 运行中 · 排队中 · 已完成 · 失败 · 已停止. */
export function remoteStatusWord(delegation: Delegation, language: Language): string {
  const t = taskTraceTextFor(language);
  return {running: t.remoteRunning, queued: t.remoteQueued, completed: t.remoteDone, failed: t.remoteFailed, cancelled: t.remoteStopped}[delegation.status];
}

/** What a run's status says: blue while it runs, the time once it is done, a soft red when it failed. */
export function remoteStatus(delegation: Delegation, now: number, language: Language): {text: string; color: string} {
  const t = taskTraceTextFor(language);
  if (delegation.status === 'running') return {text: t.remoteRunning, color: chatColors.statusProgress};
  if (delegation.status === 'queued') return {text: t.remoteQueued, color: chatColors.statusProgress};
  if (delegation.status === 'failed') return {text: t.remoteFailed, color: chatColors.statusFailed};
  const time = listTime(delegation.finishedAtMs || delegation.startedAtMs, now, language);
  return {text: delegation.status === 'cancelled' ? t.remoteStopped : time || t.remoteDone, color: chatColors.placeholder};
}

/** The end of a row's first line: a time in placeholder ink, a short word, or a small status dot. */
export type RowEnd = {kind: 'time'; text: string} | {kind: 'word'; text: string; color: string} | {kind: 'dot'; color: string; spoken: string};

/**
 * One Task row (0-0 geometry: 8 dp inset, 12 dp vertical, 4 dp between lines). [accessory] sits right after the
 * title (the imported mark); [device] leads the second line. [leading] (a Bot's face) stands left of both lines,
 * centred on them.
 */
export function TaskRowFrame({title, end, accessory, device, leading, meta, metaColor, unread, current = false, label, testID, onPress,
  accessibilityActions, onAccessibilityAction}: {
  title: string; end: RowEnd | null; accessory?: React.ReactNode; device?: React.ReactNode; leading?: React.ReactNode; meta: string;
  metaColor?: string; unread?: {testID: string} | null; current?: boolean; label: string; testID?: string; onPress: () => void;
  /** Extra actions a screen reader offers on the row (a Bot row's swipe buttons). */
  accessibilityActions?: readonly {name: string; label: string}[]; onAccessibilityAction?: (name: string) => void;
}) {
  const lines = <>
    <View style={styles.taskLine}>
      <View style={styles.titleWrap}>
        <Text numberOfLines={1} style={[chatType.bodyLg(containsChinese(title)), styles.primary, styles.title]}>{title}</Text>
        {accessory}
      </View>
      {end?.kind === 'time' && !!end.text && <Text numberOfLines={1} style={[chatType.bodySm(containsChinese(end.text)), styles.time]}>{end.text}</Text>}
      {end?.kind === 'word' && <Text numberOfLines={1} style={[chatType.bodySm(containsChinese(end.text)), {color: end.color}]}>{end.text}</Text>}
      {end?.kind === 'dot' && <View testID={testID ? `${testID}-dot` : undefined} style={[styles.statusDot, {backgroundColor: end.color}]}/>}
    </View>
    {(!!meta || !!device || !!unread) && <View style={styles.metaLine}>
      {device}
      <Text numberOfLines={1} style={[chatType.bodyMd(containsChinese(meta)), metaColor ? {color: metaColor} : styles.tertiary, styles.grow]}>{meta}</Text>
      {unread && <View testID={unread.testID}><ChromeIcon name="unreadDot" size={8}/></View>}
    </View>}
  </>;
  return <Pressable testID={testID} accessibilityRole="button" accessibilityState={{selected: current}} accessibilityLabel={label} onPress={onPress}
    accessibilityActions={accessibilityActions ? [...accessibilityActions] : undefined}
    onAccessibilityAction={onAccessibilityAction ? event => onAccessibilityAction(event.nativeEvent.actionName) : undefined}
    style={({pressed}) => [styles.task, !!leading && styles.withLeading, current && styles.current, pressed && styles.pressed]}>
    {leading ? <>{leading}<View style={styles.leadingLines}>{lines}</View></> : lines}
  </Pressable>;
}

/** The small device glyph and number that leads a computer's row's second line. */
function rowDevice(computer: Computer | null, testID: string) {
  return <DeviceBadge testID={testID} kind={computer?.kind ?? 'desktop'} number={computer?.number} size={13} color={chatColors.textPlaceholder}/>;
}

/** A computer's run: title and time or dot; the device, the model and, once done, the newest line of its report. */
export const RemoteTaskRow = memo(function RemoteTaskRow({delegation, computer, language, now, onPress}: {
  delegation: Delegation; computer: Computer | null; language: Language; now: number; onPress: () => void;
}) {
  const status = remoteStatus(delegation, now, language);
  const model = modelLabel(delegation);
  const report = delegation.summary.split('\n').map(line => line.trim()).filter(Boolean).pop() ?? '';
  const title = delegation.title || model;
  const where = computer ? computerLabel(computer, language) : delegation.nodeLabel;
  const open = isOpen(delegation.status);
  const end: RowEnd = open || delegation.status === 'failed' ? {kind: 'dot', color: status.color, spoken: status.text} : {kind: 'time', text: status.text};
  const meta = [model, open ? '' : report].filter(Boolean).join(' · ') || computer?.label || delegation.nodeLabel;
  return <TaskRowFrame testID={`remote-task-${delegation.taskId}`} title={title} end={end} meta={meta}
    device={rowDevice(computer, `remote-badge-${delegation.taskId}`)}
    label={[title, where, status.text, model, report].filter(Boolean).join(', ')} onPress={onPress}/>;
});

/**
 * A conversation imported from a computer: its title with the tool's mark while it is not yet taken over, its time,
 * then the device and its preview.
 */
export const ExternalSessionRow = memo(function ExternalSessionRow({session, computer, language, now, onPress}: {
  session: ExternalSession; computer: Computer | null; language: Language; now: number; onPress: () => void;
}) {
  const t = taskListTextFor(language);
  const title = session.title || session.preview || sourceName(session.source);
  const time = listTime(session.updatedAtMs, now, language);
  const device = computer?.label || session.nodeLabel;
  const meta = session.preview && session.preview !== title ? session.preview : session.model;
  return <TaskRowFrame testID={`external-${session.key}`} title={title} end={{kind: 'time', text: time}} meta={meta}
    accessory={session.adopted ? null : <View style={styles.origin}><OriginIcon source={session.source} testID={`origin-icon-${session.source}`}/></View>}
    device={rowDevice(computer, `external-badge-${session.key}`)}
    label={[title, session.adopted ? device : fill(t.importedRow, {source: sourceName(session.source), device}), time, meta].filter(Boolean).join(', ')}
    onPress={onPress}/>;
});

const styles = themedStyles(() => StyleSheet.create({
  task: {paddingHorizontal: 8, paddingVertical: 12, borderRadius: 8, gap: 4},
  taskLine: {flexDirection: 'row', alignItems: 'center', gap: 12},
  withLeading: {flexDirection: 'row', alignItems: 'center', gap: 12, paddingVertical: 10},
  leadingLines: {flex: 1, minWidth: 0, gap: 4},
  titleWrap: {flex: 1, flexDirection: 'row', alignItems: 'center', gap: 6, minWidth: 0},
  title: {flexShrink: 1},
  origin: {opacity: 0.9},
  metaLine: {flexDirection: 'row', alignItems: 'center', gap: 6},
  statusDot: {width: 6, height: 6, borderRadius: 3, marginRight: 2},
  time: {color: chatColors.placeholder},
  current: {backgroundColor: chatColors.selection},
  pressed: {backgroundColor: chatColors.fillControl},
  primary: {color: chatColors.textPrimary},
  tertiary: {color: chatColors.textTertiary},
  grow: {flex: 1},
}));
