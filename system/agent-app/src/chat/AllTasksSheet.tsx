/**
 * Every Task of the conversation on screen, pulled up from the bottom by the title row's list button: open work and
 * history alike (done, failed, stopped, imported from a computer), newest first. The strip under the title shows only
 * what is running; this is where the rest lives. Each row: the status mark, the device (`🖥①`, this phone), the short
 * title, then its status, where it ran and how long. A tap hands the Task to the host, which swaps this sheet for the
 * run sheet (chat/TaskRunSheet). The Close button or a tap on the dimmed conversation puts it away.
 */
import React, {useEffect, useState} from 'react';
import {Animated, Easing, Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import Svg, {Path} from 'react-native-svg';
import {RoundButton} from './ChatOverlays';
import {PulseDot} from './DelegationCard';
import {chatColors, chatMetrics, chatTitle, chatType, themedStyles} from './chatTheme';
import {TakuBotAvatar} from './TakuBotAvatar';
import {DeviceBadge} from './TaskGlyphs';
import {StatusMark, statusWord, useClock} from './TopTaskStrip';
import {clockTime} from './TaskRunSheet';
import {LiveEditSheet} from './LiveEditSheet';
import {useMotionAllowed} from './useMotionAllowed';
import {containsChinese} from '../theme';
import {ArtifactInfoSection} from '../documents/ArtifactInfoSection';
import type {ArtifactSummary} from '../documents/documentClientCore';
import {projectsTextFor} from '../i18n/projects';
import {allTasksOrder, shortDuration, stripDuration, stripOpen, type StripTask} from '../model/projects';

type Language = 'en' | 'zh';

/** The sheet's share of the host's height: a list, lighter than the run sheet's 85 %. */
export const ALL_TASKS_SHARE = 0.72;

export function AllTasksSheet({tasks, artifacts, loadArtifacts, onOpenArtifact, language, now: fixedNow, hostHeight, bottomInset, personalAgent = false, onOpenAiSettings, onOpenVoiceSettings, onOpenConnect, onGroups, onGroupCreated, activeThreadId, onOpen, onClose}: {
  tasks: readonly StripTask[];
  artifacts?: readonly ArtifactSummary[];
  loadArtifacts?: () => Promise<readonly ArtifactSummary[]>;
  onOpenArtifact?: (artifact: ArtifactSummary) => void;
  language: Language;
  now?: number;
  hostHeight: number;
  bottomInset: number;
  personalAgent?: boolean;
  onOpenAiSettings?: () => void;
  onOpenVoiceSettings?: () => void;
  onOpenConnect?: () => void;
  onGroupCreated?: (id: string) => void;
  onGroups?: () => void;
  activeThreadId?: string;
  onOpen: (task: StripTask) => void;
  onClose: () => void;
}) {
  const t = projectsTextFor(language), zh = language === 'zh';
  const motion = useMotionAllowed();
  const [editing, setEditing] = useState(false);
  const height = Math.round(hostHeight * ALL_TASKS_SHARE);
  const [rise] = useState(() => new Animated.Value(motion ? 1 : 0));
  useEffect(() => {
    Animated.timing(rise, {toValue: 0, duration: motion ? 260 : 0, easing: Easing.bezier(0.22, 1, 0.36, 1), useNativeDriver: true}).start();
  }, [rise, motion]);
  const list = allTasksOrder(tasks);
  const open = list.filter(stripOpen).length;
  const now = useClock(open > 0, fixedNow);
  const countText = t.allTasksCount.replace('{open}', String(open)).replace('{count}', String(list.length));
  const showShortcuts = personalAgent && (Boolean(onOpenAiSettings) || Boolean(onOpenVoiceSettings) || Boolean(onOpenConnect));
  return <View style={StyleSheet.absoluteFill} pointerEvents="box-none">
    <Pressable testID="all-tasks-scrim" accessibilityLabel={t.close} onPress={onClose} style={[StyleSheet.absoluteFill, styles.scrim]}/>
    <Animated.View testID="all-tasks-sheet" accessibilityViewIsModal
      style={[styles.sheet, {height, transform: [{translateY: rise.interpolate({inputRange: [0, 1], outputRange: [0, height]})}]}]}>
      <View style={styles.grabberRow}><View style={styles.grabber}/></View>
      <View style={styles.head}>
        {personalAgent && <TakuBotAvatar state="idle" size={40} badge={false}/>}
        <View style={styles.grow}>
          <Text accessibilityRole="header" style={[chatType.bodyLgMedium(personalAgent ? false : zh), styles.primary]}>
            {personalAgent ? chatTitle : t.allTasks}
          </Text>
          {personalAgent
            ? <Text numberOfLines={1} style={[chatType.bodySm(zh), styles.tertiary]}>{t.personalAgentSubtitle}</Text>
            : <Text testID="all-tasks-count" style={[chatType.bodySm(zh), styles.tertiary]}>{countText}</Text>}
        </View>
        <RoundButton icon="close" iconSize={16} size={36} label={t.close} testID="all-tasks-close" onPress={onClose}/>
      </View>
      <ScrollView testID="all-tasks-list" style={styles.grow} contentContainerStyle={[styles.rows, {paddingBottom: bottomInset + 16}]}>
        {fixedNow === undefined && <Pressable testID="all-tasks-live-edit" accessibilityRole="button"
          accessibilityLabel={zh ? '修改这里' : 'Edit here'} onPress={() => setEditing(true)}
          style={({pressed}) => [styles.quickRow, styles.openRow, styles.editRow, pressed && styles.pressed]}>
          <Text style={[chatType.bodyMdMedium(zh), styles.primary, styles.grow]}>{zh ? '修改这里' : 'Edit here'}</Text>
          <Text style={[chatType.bodyMd(), styles.tertiary]}>›</Text>
        </Pressable>}
        {showShortcuts && <View testID="all-tasks-personal-header" style={styles.quickCard}>
          {onOpenAiSettings && <Pressable testID="all-tasks-open-ai-settings" accessibilityRole="button"
            accessibilityLabel={t.takuAiSettings} onPress={onOpenAiSettings}
            style={({pressed}) => [styles.quickRow, pressed && styles.pressed]}>
            <View style={styles.grow}>
              <Text style={[chatType.bodyMdMedium(zh), styles.primary]}>{t.takuAiSettings}</Text>
              <Text numberOfLines={1} style={[chatType.bodySm(zh), styles.tertiary]}>{t.takuAiSettingsSub}</Text>
            </View>
            <Text style={[chatType.bodyMd(), styles.tertiary]}>›</Text>
          </Pressable>}
          {onOpenAiSettings && onOpenVoiceSettings && <View style={styles.quickDivider}/>}
          {onOpenVoiceSettings && <Pressable testID="all-tasks-open-voice-settings" accessibilityRole="button"
            accessibilityLabel={t.voiceAudioSettings} onPress={onOpenVoiceSettings}
            style={({pressed}) => [styles.quickRow, pressed && styles.pressed]}>
            <View style={styles.grow}>
              <Text style={[chatType.bodyMdMedium(zh), styles.primary]}>{t.voiceAudioSettings}</Text>
              <Text numberOfLines={1} style={[chatType.bodySm(zh), styles.tertiary]}>{t.voiceAudioSettingsSub}</Text>
            </View>
            <Text style={[chatType.bodyMd(), styles.tertiary]}>›</Text>
          </Pressable>}
          {(onOpenAiSettings || onOpenVoiceSettings) && onOpenConnect && <View style={styles.quickDivider}/>}
          {onOpenConnect && <Pressable testID="all-tasks-open-connect" accessibilityRole="button"
            accessibilityLabel={t.connectDevices} onPress={onOpenConnect}
            style={({pressed}) => [styles.quickRow, pressed && styles.pressed]}>
            <View style={styles.grow}>
              <Text style={[chatType.bodyMdMedium(zh), styles.primary]}>{t.connectDevices}</Text>
              <Text numberOfLines={1} style={[chatType.bodySm(zh), styles.tertiary]}>{t.connectDevicesSub}</Text>
            </View>
            <Text style={[chatType.bodyMd(), styles.tertiary]}>›</Text>
          </Pressable>}
        </View>}
        {personalAgent && <View style={styles.artifactsWrap}>
          <ArtifactInfoSection
            language={language}
            artifacts={artifacts}
            loadArtifacts={loadArtifacts}
            onOpenArtifact={onOpenArtifact}
            testIDPrefix="all-tasks-artifacts"
          />
        </View>}
        {personalAgent && <View style={styles.sectionHead}>
          <Text style={[chatType.bodySmMedium(zh), styles.tertiary, styles.grow]}>{t.allTasks}</Text>
          <Text testID="all-tasks-count" style={[chatType.bodySm(zh), styles.tertiary]}>{countText}</Text>
        </View>}
        {list.map(task => <AllTaskRow key={task.id} task={task} language={language} now={now} onPress={() => onOpen(task)}/>)}
        {!list.length && <Text testID="all-tasks-empty" style={[chatType.bodyMd(zh), styles.tertiary, styles.empty]}>{t.noTasks}</Text>}
      </ScrollView>
    </Animated.View>
    {editing && <LiveEditSheet tasks={tasks} activeThreadId={activeThreadId} language={language} onClose={() => setEditing(false)}
      onGroupCreated={onGroupCreated} onGroups={onGroups}/>}
  </View>;
}

/**
 * The title row's All Tasks glyph: three short list lines with a tick-box rhythm, drawn in the title row's icon ink at
 * its 18 dp; a tiny breathing dot rides its upper right while any Task runs.
 */
export function TaskListGlyph({running, size = 18}: {running: boolean; size?: number}) {
  const line = {stroke: chatColors.icon, strokeWidth: 1.9, strokeLinecap: 'round' as const, fill: 'none'};
  return <View style={{width: size, height: size}} accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
    <Svg width={size} height={size} viewBox="0 0 24 24">
      <Path d="M9 6.5h11M9 12h11M9 17.5h11" {...line}/>
      <Path d="M4 6.5h.5M4 12h.5M4 17.5h.5" {...line} strokeWidth={2.6}/>
    </Svg>
    {running && <View testID="all-tasks-running-dot" style={styles.runningDot}><PulseDot color={chatColors.statusProgress}/></View>}
  </View>;
}

export function AllTaskRow({task, language, now, onPress}: {task: StripTask; language: Language; now: number; onPress: () => void}) {
  const t = projectsTextFor(language), zh = language === 'zh';
  const where = task.device?.label ?? t.thisPhone;
  const when = clockTime(Math.max(task.startedAtMs, task.endedAtMs));
  const meta = [statusWord(task.status, language), task.origin === 'imported' ? t.imported : '', where, shortDuration(stripDuration(task, now), language), when]
    .filter(Boolean).join(' · ');
  return <Pressable testID={`all-task-${task.id}`} accessibilityRole="button" accessibilityLabel={`${task.title}, ${meta}`} onPress={onPress}
    style={({pressed}) => [styles.row, stripOpen(task) && styles.openRow, pressed && styles.pressed]}>
    <View style={styles.mark}><StatusMark status={task.status}/></View>
    <View style={styles.grow}>
      <Text numberOfLines={1} style={[chatType.bodyMdMedium(containsChinese(task.title)), stripOpen(task) ? styles.primary : styles.secondary]}>{task.title}</Text>
      <View style={styles.metaLine}>
        {task.device ? <DeviceBadge testID={`all-task-device-${task.id}`} kind={task.device.kind} number={task.device.number || undefined} size={12}
          color={chatColors.textTertiary}/> : <DeviceBadge kind="phone" size={12} color={chatColors.textTertiary}/>}
        <Text numberOfLines={1} style={[chatType.bodySm(zh), styles.tertiary, styles.shrink]}>{meta}</Text>
      </View>
    </View>
  </Pressable>;
}

const styles = themedStyles(() => StyleSheet.create({
  scrim: {backgroundColor: chatColors.scrim},
  runningDot: {position: 'absolute', right: -5, top: -5, transform: [{scale: 0.75}]},
  sheet: {position: 'absolute', left: 0, right: 0, bottom: 0, borderTopLeftRadius: 24, borderTopRightRadius: 24, overflow: 'hidden',
    backgroundColor: chatColors.popover, borderWidth: StyleSheet.hairlineWidth, borderBottomWidth: 0, borderColor: chatColors.hairline},
  grabberRow: {alignItems: 'center', paddingTop: 8, paddingBottom: 4},
  grabber: {width: 36, height: 4, borderRadius: 2, backgroundColor: chatColors.hairline},
  head: {flexDirection: 'row', alignItems: 'center', gap: 12, paddingHorizontal: chatMetrics.side + 4, paddingTop: 4, paddingBottom: 12,
    borderBottomWidth: StyleSheet.hairlineWidth, borderBottomColor: chatColors.hairline},
  rows: {paddingHorizontal: chatMetrics.side, paddingTop: 12, gap: 4},
  quickCard: {borderRadius: 16, marginBottom: 12, backgroundColor: chatColors.surfaceRaised,
    borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline, overflow: 'hidden'},
  quickRow: {flexDirection: 'row', alignItems: 'center', gap: 12, paddingVertical: 12, paddingHorizontal: 14},
  quickDivider: {height: StyleSheet.hairlineWidth, backgroundColor: chatColors.hairline, marginLeft: 14},
  artifactsWrap: {marginBottom: 14},
  sectionHead: {flexDirection: 'row', alignItems: 'center', gap: 8, paddingHorizontal: 8, paddingTop: 4, paddingBottom: 4},
  row: {flexDirection: 'row', alignItems: 'center', gap: 12, paddingVertical: 10, paddingHorizontal: 8, borderRadius: 12},
  editRow: {borderRadius: 16, marginBottom: 8},
  openRow: {backgroundColor: chatColors.fillControl},
  mark: {width: 14, alignItems: 'center', justifyContent: 'center'},
  metaLine: {flexDirection: 'row', alignItems: 'center', gap: 6, marginTop: 2},
  empty: {paddingVertical: 24, textAlign: 'center'},
  pressed: {opacity: 0.7},
  primary: {color: chatColors.textPrimary},
  secondary: {color: chatColors.textSecondary},
  tertiary: {color: chatColors.textTertiary},
  shrink: {flexShrink: 1},
  grow: {flex: 1, minWidth: 0},
}));
