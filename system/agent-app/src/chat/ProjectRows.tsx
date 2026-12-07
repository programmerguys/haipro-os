/**
 * The Projects in the original sidebar (chat/ChatSidebar): one row per project in the Tasks' own row frame (title,
 * running count or last activity at the right, the glyph and one quiet line of its latest summary below), and the
 * `+` form that makes one (name, a monochrome glyph, and optionally a default computer and working directory).
 */
import React, {useState} from 'react';
import {Pressable, StyleSheet, Text, TextInput, View} from 'react-native';
import {chatColors, chatMetrics, chatType, themedStyles} from './chatTheme';
import {listTime} from './homeModel';
import {ProjectGlyph} from './ProjectGlyph';
import {DeviceBadge} from './TaskGlyphs';
import {TaskRowFrame, type RowEnd} from './TaskDevices';
import {containsChinese} from '../theme';
import {fill} from '../i18n/taskTrace';
import {projectsTextFor} from '../i18n/projects';
import {MAX_CWD, MAX_PROJECT_NAME, PROJECT_ICONS, type ProjectDraft, type ProjectIcon, type ProjectSummary} from '../model/projects';
import type {Computer} from '../model/computers';

type Language = 'en' | 'zh';

/** A project in the Tasks' row frame: its name, how many of its Tasks run (or when it was last active), its glyph and summary. */
export function ProjectRow({project, language, now, current, onPress}: {project: ProjectSummary; language: Language; now: number; current: boolean; onPress: () => void}) {
  const t = projectsTextFor(language);
  const running = project.runningTaskCount;
  const end: RowEnd | null = running > 0 ? {kind: 'word', text: fill(t.running, {count: running}), color: chatColors.statusProgress}
    : project.updatedAtMs ? {kind: 'time', text: listTime(project.updatedAtMs, now, language)} : null;
  const summary = project.latestSummary || (project.local ? t.localOnly : project.defaultCwd ?? '');
  const endText = end?.kind === 'word' || end?.kind === 'time' ? end.text : '';
  return <TaskRowFrame testID={`project-${project.id}`} title={project.name} end={end} meta={summary} current={current}
    device={<ProjectGlyph icon={project.icon} size={13} color={chatColors.textPlaceholder}/>}
    label={[project.name, endText, summary].filter(Boolean).join(', ')} onPress={onPress}/>;
}

/** The `+` form: name, one of the monochrome glyphs, and optionally a default computer and working directory. */
export function NewProjectForm({language, computers, top, onCancel, onCreate, initialName = ''}: {
  language: Language; computers: readonly Computer[]; top: number; onCancel: () => void; onCreate: (draft: ProjectDraft) => Promise<void>; initialName?: string;
}) {
  const t = projectsTextFor(language), zh = language === 'zh';
  const [name, setName] = useState(initialName);
  const [icon, setIcon] = useState<ProjectIcon>('folder');
  const [node, setNode] = useState('');
  const [cwd, setCwd] = useState('');
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState('');
  const ready = name.trim().length > 0 && !busy;
  const submit = async () => {
    if (!ready) return;
    setBusy(true);
    setProblem('');
    try {
      await onCreate({name: name.trim(), icon, ...(node ? {defaultNodeId: node} : {}), ...(cwd.trim() ? {defaultCwd: cwd.trim()} : {})});
    } catch {
      setProblem(t.createFailed);
      setBusy(false);
    }
  };
  return <View style={StyleSheet.absoluteFill}>
    <Pressable testID="project-form-scrim" accessibilityLabel={t.cancel} onPress={onCancel} style={[StyleSheet.absoluteFill, styles.scrim]}/>
    <View testID="project-form" style={[styles.form, {top: top + 8}]}>
      <Text accessibilityRole="header" style={[chatType.bodyLgMedium(zh), styles.primary]}>{t.newProject}</Text>
      <View style={styles.field}>
        <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.projectName}</Text>
        <TextInput testID="project-name-input" value={name} onChangeText={setName} maxLength={MAX_PROJECT_NAME} autoFocus
          placeholder={t.projectNamePlaceholder} placeholderTextColor={chatColors.placeholder} accessibilityLabel={t.projectName}
          returnKeyType="done" onSubmitEditing={() => { void submit(); }}
          style={[chatType.bodyLg(containsChinese(name)), styles.primary, styles.input]}/>
      </View>
      <View style={styles.field}>
        <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.icon}</Text>
        <View style={styles.icons}>
          {PROJECT_ICONS.map(item => <Pressable key={item} testID={`project-icon-${item}`} accessibilityRole="button" accessibilityLabel={item}
            accessibilityState={{selected: icon === item}} onPress={() => setIcon(item)} style={[styles.iconChoice, icon === item && styles.iconChosen]}>
            <ProjectGlyph icon={item} size={20} color={icon === item ? chatColors.textPrimary : chatColors.textTertiary}/>
          </Pressable>)}
        </View>
      </View>
      {computers.length > 0 && <View style={styles.field}>
        <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.defaultMac}</Text>
        <View style={styles.chips}>
          <Chip label={t.anyComputer} selected={!node} testID="project-node-any" onPress={() => setNode('')}/>
          {computers.map(computer => <Chip key={computer.nodeId} label={computer.shortName} selected={node === computer.nodeId} testID={`project-node-${computer.nodeId}`}
            onPress={() => setNode(computer.nodeId)} badge={<DeviceBadge kind={computer.kind} number={computer.number} size={13}
              color={node === computer.nodeId ? chatColors.textPrimary : chatColors.textTertiary}/>}/>)}
        </View>
      </View>}
      <View style={styles.field}>
        <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.workingDir}</Text>
        <TextInput testID="project-cwd-input" value={cwd} onChangeText={setCwd} maxLength={MAX_CWD} autoCapitalize="none" autoCorrect={false}
          placeholder={t.workingDirPlaceholder} placeholderTextColor={chatColors.placeholder} accessibilityLabel={t.workingDir}
          style={[chatType.bodyMd(), styles.primary, styles.input, styles.mono]}/>
      </View>
      {!!problem && <Text accessibilityLiveRegion="polite" style={[chatType.bodySm(zh), {color: chatColors.textError}]}>{problem}</Text>}
      <View style={styles.formActions}>
        <Pressable testID="project-cancel" accessibilityRole="button" onPress={onCancel} style={({pressed}) => [styles.button, pressed && styles.pressedOpacity]}>
          <Text style={[chatType.bodyMdMedium(zh), styles.secondary]}>{t.cancel}</Text>
        </Pressable>
        <Pressable testID="project-create" accessibilityRole="button" accessibilityState={{disabled: !ready}} disabled={!ready} onPress={() => { void submit(); }}
          style={({pressed}) => [styles.button, styles.primaryButton, !ready && styles.disabled, pressed && styles.pressedOpacity]}>
          <Text style={[chatType.bodyMdMedium(zh), {color: chatColors.pillText}]}>{t.create}</Text>
        </Pressable>
      </View>
    </View>
  </View>;
}

function Chip({label, selected, onPress, testID, badge}: {label: string; selected: boolean; onPress: () => void; testID: string; badge?: React.ReactNode}) {
  return <Pressable testID={testID} accessibilityRole="button" accessibilityState={{selected}} onPress={onPress}
    style={[styles.chip, selected && styles.chipSelected]}>
    {badge}
    <Text numberOfLines={1} style={[chatType.bodySm(containsChinese(label)), {color: selected ? chatColors.textPrimary : chatColors.textTertiary}]}>{label}</Text>
  </Pressable>;
}

const styles = themedStyles(() => StyleSheet.create({
  pressedOpacity: {opacity: 0.7},
  scrim: {backgroundColor: chatColors.scrim},
  form: {position: 'absolute', left: chatMetrics.side, right: chatMetrics.side, gap: 16, padding: 20, borderRadius: 20,
    backgroundColor: chatColors.popover, borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  field: {gap: 8},
  input: {minHeight: 44, paddingHorizontal: 12, paddingVertical: 8, borderRadius: 12, backgroundColor: chatColors.fillControl},
  mono: {fontFamily: 'TakuCode'},
  icons: {flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  iconChoice: {width: 40, height: 40, borderRadius: 12, alignItems: 'center', justifyContent: 'center', borderWidth: 1, borderColor: 'transparent'},
  iconChosen: {borderColor: chatColors.hairline, backgroundColor: chatColors.fillControl},
  chips: {flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  chip: {flexDirection: 'row', alignItems: 'center', gap: 6, height: 32, paddingHorizontal: 12, borderRadius: 16, borderWidth: 1, borderColor: chatColors.hairline},
  chipSelected: {backgroundColor: chatColors.fillControl, borderColor: chatColors.textTertiary},
  formActions: {flexDirection: 'row', justifyContent: 'flex-end', gap: 8},
  button: {height: 40, paddingHorizontal: 18, borderRadius: 20, alignItems: 'center', justifyContent: 'center'},
  primaryButton: {backgroundColor: chatColors.pill},
  disabled: {opacity: 0.4},
  primary: {color: chatColors.textPrimary},
  secondary: {color: chatColors.textSecondary},
  tertiary: {color: chatColors.textTertiary},
}));
