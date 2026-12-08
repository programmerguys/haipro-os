/**
 * The Tasks of the conversation on screen, in one compact row under the title (TAKU's single chat and every project's
 * supervisor conversation alike): a capsule each, scrolling sideways, open work first. Each capsule: a breathing dot
 * while it runs (amber while it waits on the owner), a tick once done; a small device mark for a computer's run
 * (`🖥①`, this phone has none); a short title; how long it has run. A tap opens the run sheet over the conversation
 * (chat/TaskRunSheet); the conversation stays where it is. Only open work (running, queued, waiting on the owner) is
 * drawn: finished, failed and stopped Tasks live in the All Tasks sheet (chat/AllTasksSheet) behind the title row's
 * list button. With no open Task the row is not drawn and takes no height.
 */
import React, {useEffect, useState} from 'react';
import {Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import {GlassRim} from './ChatSurfaces';
import {chatColors, chatMetrics, chatType, themedStyles} from './chatTheme';
import {OutcomeGlyph, PulseDot} from './DelegationCard';
import {DeviceBadge} from './TaskGlyphs';
import {containsChinese} from '../theme';
import {projectsTextFor} from '../i18n/projects';
import {activeStripTasks, shortDuration, stripDuration, type StripStatus, type StripTask} from '../model/projects';

type Language = 'en' | 'zh';

/** The row's height, capsules and their 8 dp below; the conversation starts under it while it shows. */
export const TOP_STRIP_HEIGHT = 44;
const CAPSULE = 32;

export function statusWord(status: StripStatus, language: Language): string {
  const t = projectsTextFor(language);
  return status === 'running' ? t.statusRunning : status === 'needsYou' ? t.statusNeedsYou : status === 'failed' ? t.statusFailed
    : status === 'stopped' ? t.statusStopped : t.statusDone;
}

export function StatusMark({status}: {status: StripStatus}) {
  return status === 'running' ? <PulseDot color={chatColors.statusProgress}/>
    : status === 'needsYou' ? <PulseDot color={chatColors.statusAttention}/>
      : <OutcomeGlyph status={status === 'done' ? 'completed' : status === 'failed' ? 'failed' : 'cancelled'}/>;
}

/** [fixed] when given (the gallery, tests), else the clock, ticking every [everyMs] while [ticking]. */
export function useClock(ticking: boolean, fixed?: number, everyMs = 1000): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (fixed !== undefined || !ticking) return;
    const timer = setInterval(() => setNow(Date.now()), everyMs);
    return () => clearInterval(timer);
  }, [ticking, fixed, everyMs]);
  return fixed ?? now;
}

export function TopTaskStrip({tasks, language, now: fixedNow, top, onOpen}: {
  tasks: readonly StripTask[];
  language: Language;
  /** A fixed clock (the gallery, tests); absent, the capsules' times follow the clock while any runs. */
  now?: number;
  /** The title row's bottom edge (window dp); absent when laid out in flow (the gallery). */
  top?: number;
  onOpen: (task: StripTask) => void;
}) {
  const open = activeStripTasks(tasks);
  const now = useClock(open.length > 0, fixedNow);
  if (!open.length) return null;
  const t = projectsTextFor(language);
  return <View pointerEvents="box-none" style={[styles.strip, top === undefined ? styles.inFlow : {top}]}>
    <ScrollView testID="top-task-strip" horizontal showsHorizontalScrollIndicator={false} keyboardShouldPersistTaps="handled"
      accessibilityLabel={t.tasksHere} contentContainerStyle={styles.content}>
      {open.map(task => <TaskCapsule key={task.id} task={task} language={language} now={now} onPress={() => onOpen(task)}/>)}
    </ScrollView>
  </View>;
}

export function TaskCapsule({task, language, now, onPress}: {task: StripTask; language: Language; now: number; onPress: () => void}) {
  const duration = shortDuration(stripDuration(task, now), language);
  const where = task.device ? task.device.label : '';
  return <Pressable testID={`strip-task-${task.id}`} accessibilityRole="button"
    accessibilityLabel={[task.title, statusWord(task.status, language), where, duration].filter(Boolean).join(', ')} onPress={onPress}
    style={({pressed}) => [styles.capsule, pressed && styles.pressed]}>
    <GlassRim radius={CAPSULE / 2}/>
    <View style={styles.mark}><StatusMark status={task.status}/></View>
    {task.device && <DeviceBadge testID={`strip-device-${task.id}`} kind={task.device.kind} number={task.device.number || undefined} size={13}
      color={chatColors.textTertiary}/>}
    <Text numberOfLines={1} style={[chatType.bodyMdMedium(containsChinese(task.title)), styles.title]}>{task.title}</Text>
    <Text numberOfLines={1} style={[chatType.bodySm(), styles.duration]}>{duration}</Text>
  </Pressable>;
}

const styles = themedStyles(() => StyleSheet.create({
  strip: {position: 'absolute', left: 0, right: 0, height: TOP_STRIP_HEIGHT},
  inFlow: {position: 'relative'},
  content: {paddingHorizontal: chatMetrics.side, gap: 8, alignItems: 'center', height: TOP_STRIP_HEIGHT - 8},
  capsule: {height: CAPSULE, borderRadius: CAPSULE / 2, paddingLeft: 10, paddingRight: 12, flexDirection: 'row', alignItems: 'center', gap: 6,
    backgroundColor: chatColors.glass},
  mark: {width: 14, alignItems: 'center', justifyContent: 'center'},
  title: {color: chatColors.textPrimary, maxWidth: 160},
  duration: {color: chatColors.textPlaceholder, fontVariant: ['tabular-nums']},
  pressed: {opacity: 0.7},
}));
