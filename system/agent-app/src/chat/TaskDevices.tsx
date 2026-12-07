/**
 * The sidebar's device layer for Tasks: one narrow legend row naming each connected computer by glyph and number
 * (`📱 本机  🖥① Mac mini ·  💻② Air ·`), which filters the list on a tap, and the row a computer's delegated run
 * takes in the Task list, led by the same glyph and number so the two match at a glance. Quiet by design: no
 * surfaces of their own, the chat's tertiary ink, and colour only for the status dots.
 */
import React, {memo} from 'react';
import {Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import type {Computer, DeviceFilter} from '../model/computers';
import {nodeFilter} from '../model/computers';
import {isOpen, modelLabel, type Delegation} from '../model/delegation';
import {fill, taskTraceTextFor} from '../i18n/taskTrace';
import {containsChinese} from '../theme';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {listTime} from './homeModel';
import {DeviceBadge} from './TaskGlyphs';

type Language = 'en' | 'zh';

/** A computer's spoken name with its number: "Computer 1, Mac mini, online". */
export function computerLabel(computer: Computer, language: Language): string {
  const t = taskTraceTextFor(language);
  const presence = computer.presence === 'online' ? t.online : computer.presence === 'offline' ? t.offline : t.idle;
  return `${fill(t.computer, {n: computer.number})}, ${computer.label}, ${presence}`;
}

/** The legend: this phone, then each computer in its numbered order; the chip that is on is the filter. */
export const ComputerLegend = memo(function ComputerLegend({roster, filter, onFilter, language}: {
  roster: readonly Computer[]; filter: DeviceFilter; onFilter: (filter: DeviceFilter) => void; language: Language;
}) {
  const t = taskTraceTextFor(language);
  if (!roster.length) return null;
  const chip = (key: DeviceFilter, label: string, spoken: string, glyph: React.ReactNode, dot?: Computer['presence']) => {
    const on = filter === key;
    return <Pressable key={key} testID={`device-chip-${key}`} accessibilityRole="button" accessibilityState={{selected: on}}
      accessibilityLabel={on ? `${spoken}. ${t.clearFilter}` : fill(t.filterBy, {name: spoken})} onPress={() => onFilter(key)} hitSlop={4}
      style={({pressed}) => [styles.chip, on && styles.chipOn, pressed && styles.pressed]}>
      {glyph}
      <Text numberOfLines={1} style={[chatType.bodySm(containsChinese(label)), on ? styles.chipTextOn : styles.chipText]}>{label}</Text>
      {dot && dot !== 'unknown' && <View testID={`device-presence-${key}-${dot}`} style={[styles.dot, dot === 'online' ? styles.online : styles.offline]}/>}
    </Pressable>;
  };
  return <ScrollView testID="computer-legend" horizontal showsHorizontalScrollIndicator={false} keyboardShouldPersistTaps="handled"
    style={styles.legend} contentContainerStyle={styles.legendContent}>
    {chip('local', t.thisPhone, t.thisPhone, <DeviceBadge kind="phone" size={13} color={filter === 'local' ? chatColors.textPrimary : undefined}/>)}
    {roster.map(computer => chip(nodeFilter(computer.nodeId), computer.shortName, computerLabel(computer, language),
      <DeviceBadge testID={`device-badge-${computer.nodeId}`} kind={computer.kind} number={computer.number} size={13}
        color={filter === nodeFilter(computer.nodeId) ? chatColors.textPrimary : undefined}/>, computer.presence))}
  </ScrollView>;
});

/** A run's state in a word: 运行中 · 排队中 · 已完成 · 失败 · 已停止. */
export function remoteStatusWord(delegation: Delegation, language: Language): string {
  const t = taskTraceTextFor(language);
  return {running: t.remoteRunning, queued: t.remoteQueued, completed: t.remoteDone, failed: t.remoteFailed, cancelled: t.remoteStopped}[delegation.status];
}

/** What a run's status says in the list: blue while it runs, the time once it is done, a soft red when it failed. */
export function remoteStatus(delegation: Delegation, now: number, language: Language): {text: string; color: string} {
  const t = taskTraceTextFor(language);
  if (delegation.status === 'running') return {text: t.remoteRunning, color: chatColors.statusProgress};
  if (delegation.status === 'queued') return {text: t.remoteQueued, color: chatColors.statusProgress};
  if (delegation.status === 'failed') return {text: t.remoteFailed, color: chatColors.statusFailed};
  const time = listTime(delegation.finishedAtMs || delegation.startedAtMs, now, language);
  return {text: delegation.status === 'cancelled' ? t.remoteStopped : time || t.remoteDone, color: chatColors.placeholder};
}

/**
 * A computer's run in the Task list (0-0 row geometry): its device glyph and number before the title, its status
 * or time at the end, then the model and the newest line of its report.
 */
export const RemoteTaskRow = memo(function RemoteTaskRow({delegation, computer, language, now, onPress}: {
  delegation: Delegation; computer: Computer | null; language: Language; now: number; onPress: () => void;
}) {
  const status = remoteStatus(delegation, now, language);
  const model = modelLabel(delegation);
  const report = delegation.summary.split('\n').map(line => line.trim()).filter(Boolean).pop() ?? '';
  const title = delegation.title || model;
  const where = computer ? computerLabel(computer, language) : delegation.nodeLabel;
  return <Pressable testID={`remote-task-${delegation.taskId}`} accessibilityRole="button"
    accessibilityLabel={[title, where, status.text, model, report].filter(Boolean).join(', ')} onPress={onPress}
    style={({pressed}) => [styles.task, pressed && styles.pressed]}>
    <View style={styles.taskLine}>
      <DeviceBadge testID={`remote-badge-${delegation.taskId}`} kind={computer?.kind ?? 'desktop'} number={computer?.number} size={15}/>
      <Text numberOfLines={1} style={[chatType.bodyLg(containsChinese(title)), styles.primary, styles.grow]}>{title}</Text>
      <Text numberOfLines={1} style={[chatType.bodySm(language === 'zh'), {color: status.color}]}>{status.text}</Text>
    </View>
    <View style={styles.requestLine}>
      <Text numberOfLines={1} style={[chatType.bodyMd(containsChinese(report)), styles.tertiary, styles.grow]}>
        {[model, isOpen(delegation.status) ? '' : report].filter(Boolean).join(' · ') || computer?.label || delegation.nodeLabel}
      </Text>
    </View>
  </Pressable>;
});

const styles = themedStyles(() => StyleSheet.create({
  // One narrow line: 28 dp chips, no fill until one is chosen.
  legend: {flexGrow: 0, marginHorizontal: -4},
  legendContent: {gap: 4, paddingHorizontal: 4, alignItems: 'center'},
  chip: {flexDirection: 'row', alignItems: 'center', gap: 5, height: 26, paddingHorizontal: 8, borderRadius: 13},
  chipOn: {backgroundColor: chatColors.selection},
  chipText: {color: chatColors.textTertiary, maxWidth: 96},
  chipTextOn: {color: chatColors.textPrimary, maxWidth: 96},
  dot: {width: 5, height: 5, borderRadius: 2.5},
  online: {backgroundColor: chatColors.statusDone},
  offline: {backgroundColor: chatColors.textPlaceholder},
  pressed: {backgroundColor: chatColors.fillControl},
  task: {paddingHorizontal: 8, paddingVertical: 12, borderRadius: 8, gap: 4},
  taskLine: {flexDirection: 'row', alignItems: 'center', gap: 8},
  requestLine: {flexDirection: 'row', alignItems: 'center', gap: 16, paddingLeft: 0},
  primary: {color: chatColors.textPrimary},
  tertiary: {color: chatColors.textTertiary},
  grow: {flex: 1},
}));
