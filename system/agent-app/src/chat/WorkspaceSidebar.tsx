/**
 * The v2.0 workspace sidebar: two sections only. Pinned on top, Single Chat (TAKU, the personal agent); under it the
 * Projects, each a supervisor conversation of its own, with a quiet `+` that opens the new-project form (name, a
 * monochrome glyph, and optionally a default computer and working directory). There is no Task list here any more:
 * a conversation's Tasks run in the strip under its title row (chat/TopTaskStrip) and open in the run sheet.
 *
 * Each project row: glyph, name, at the right how many of its Tasks run (or when it was last active), and one quiet
 * line of its latest summary. On a system without projects the list is this phone's own and says so in one tertiary
 * line, never in red. The title row keeps Settings, Panels and Plugins as round buttons and Close at the right.
 * It holds no chat state: the host passes the projects and the actions and slides it in and out.
 */
import React, {useState} from 'react';
import {Pressable, ScrollView, StyleSheet, Text, TextInput, View} from 'react-native';
import {RoundButton} from './ChatOverlays';
import {chatColors, chatMetrics, chatType, themedStyles} from './chatTheme';
import {chatText} from './chatText';
import {listTime} from './homeModel';
import {TakuBotAvatar, type TakuBotState} from './TakuBotAvatar';
import {takuFace, type AvatarMood} from './avatarExpression';
import {ProjectGlyph} from './ProjectGlyph';
import {DeviceBadge} from './TaskGlyphs';
import {useClock} from './TopTaskStrip';
import {containsChinese} from '../theme';
import {fill} from '../i18n/taskTrace';
import {projectsTextFor} from '../i18n/projects';
import {MAX_CWD, MAX_PROJECT_NAME, PROJECT_ICONS, type ProjectDraft, type ProjectIcon, type ProjectSummary} from '../model/projects';
import type {Computer} from '../model/computers';

type Language = 'en' | 'zh';

export interface WorkspaceSidebarActions {
  openMainChat: () => void;
  openProject: (project: ProjectSummary) => void;
  /** Resolves once the project exists (on the system, or on this phone); rejects when it was refused. */
  createProject: (draft: ProjectDraft) => Promise<ProjectSummary>;
  openSettings: () => void;
  openPanels: () => void;
  openPlugins: () => void;
  close: () => void;
}

export function WorkspaceSidebar({language, isMainChat, currentProjectId = '', mainState = 'idle', mainMood, projects, supported = true, computers = [],
  now: fixedNow, insets, initialCreate = false, actions}: {
  language: Language;
  /** TAKU's single chat is on screen (its row shows selected). */
  isMainChat: boolean;
  /** The project whose conversation is on screen, '' for none. */
  currentProjectId?: string;
  mainState?: TakuBotState; mainMood?: AvatarMood | null;
  projects: readonly ProjectSummary[];
  /** False on a system without projects: the list is this phone's own. */
  supported?: boolean;
  /** Connected computers, offered as a new project's default. */
  computers?: readonly Computer[];
  /** A fixed clock (the gallery, tests); absent, read when the sidebar opens. */
  now?: number;
  insets: {top: number; bottom: number};
  /** Opens with the new-project form showing (the gallery). */
  initialCreate?: boolean;
  actions: WorkspaceSidebarActions;
}) {
  const t = projectsTextFor(language), ct = chatText(language);
  const [creating, setCreating] = useState(initialCreate);
  // Times are read when the sidebar opens; it is short-lived.
  const now = useClock(false, fixedNow);
  const zh = language === 'zh';
  const face = takuFace(mainState, mainMood);
  const headerBottom = insets.top + chatMetrics.header;
  return <View style={styles.root}>
    <ScrollView testID="workspace-sidebar" showsVerticalScrollIndicator={false} keyboardShouldPersistTaps="handled"
      contentContainerStyle={[styles.list, {paddingTop: headerBottom + 8, paddingBottom: insets.bottom + 32}]}>
      <Pressable testID="sidebar-main" accessibilityRole="button" accessibilityLabel={`${t.singleChat}, ${t.personalAgent}`}
        accessibilityState={{selected: isMainChat}} onPress={actions.openMainChat}
        style={({pressed}) => [styles.mainRow, isMainChat && styles.current, pressed && styles.pressed]}>
        <TakuBotAvatar state={mainState} expression={face.expression} size={40} badge={mainState !== 'idle'}/>
        <View style={styles.grow}>
          <Text numberOfLines={1} style={[chatType.bodyLgMedium(), styles.primary]}>{t.singleChat}</Text>
          <Text numberOfLines={1} style={[chatType.bodySm(zh), styles.tertiary]}>{t.personalAgent}</Text>
        </View>
      </Pressable>
      <View style={styles.sectionHead}>
        <Text accessibilityRole="header" numberOfLines={1} style={[chatType.bodyMd(zh), styles.tertiary]}>{t.projects}</Text>
        <Pressable testID="projects-new" accessibilityRole="button" accessibilityLabel={t.newProject} hitSlop={15}
          onPress={() => setCreating(true)} style={({pressed}) => [styles.plus, pressed && styles.pressedOpacity]}>
          <Text style={[chatType.bodyXl(), styles.primary, styles.plusGlyph]}>+</Text>
        </Pressable>
      </View>
      {projects.length === 0 && <Text testID="projects-empty" style={[chatType.bodyMd(zh), styles.tertiary, styles.note]}>{t.noProjects}</Text>}
      {projects.map(project => <ProjectRow key={project.id} project={project} language={language} now={now}
        current={!isMainChat && project.id === currentProjectId} onPress={() => actions.openProject(project)}/>)}
      {!supported && <Text testID="projects-local-note" style={[chatType.bodySm(zh), styles.placeholder, styles.note]}>{t.projectsOlder}</Text>}
    </ScrollView>
    <View style={[styles.header, {paddingTop: insets.top, height: headerBottom}]} pointerEvents="box-none">
      <View style={styles.headerGroup}>
        <RoundButton icon="sidebarSettings" iconSize={18} label={ct('settings')} testID="sidebar-settings" onPress={actions.openSettings}/>
        <RoundButton icon="panels" iconSize={18} label={ct('panels')} testID="sidebar-panels" onPress={actions.openPanels}/>
        <RoundButton icon="plugins" iconSize={18} label={ct('attachPlugins')} testID="sidebar-plugins" onPress={actions.openPlugins}/>
      </View>
      <RoundButton icon="chevronRight" iconSize={18} label={ct('closeSidebar')} testID="sidebar-close" onPress={actions.close}/>
    </View>
    {creating && <NewProjectForm language={language} computers={computers} top={headerBottom}
      onCancel={() => setCreating(false)}
      onCreate={async draft => { const project = await actions.createProject(draft); setCreating(false); actions.openProject(project); }}/>}
  </View>;
}

/** Glyph, name, running count or last activity at the right, one quiet line of its latest summary. */
export function ProjectRow({project, language, now, current, onPress}: {project: ProjectSummary; language: Language; now: number; current: boolean; onPress: () => void}) {
  const t = projectsTextFor(language), zh = language === 'zh';
  const running = project.runningTaskCount;
  const end = running > 0 ? fill(t.running, {count: running}) : project.updatedAtMs ? listTime(project.updatedAtMs, now, language) : '';
  const summary = project.latestSummary || (project.local ? t.localOnly : project.defaultCwd ?? '');
  return <Pressable testID={`project-${project.id}`} accessibilityRole="button" accessibilityState={{selected: current}}
    accessibilityLabel={[project.name, end, summary].filter(Boolean).join(', ')} onPress={onPress}
    style={({pressed}) => [styles.row, current && styles.current, pressed && styles.pressed]}>
    <View style={styles.glyphBox}><ProjectGlyph icon={project.icon} size={20} color={chatColors.textSecondary}/></View>
    <View style={styles.grow}>
      <View style={styles.rowTop}>
        <Text numberOfLines={1} style={[chatType.bodyLg(containsChinese(project.name)), styles.primary, styles.grow]}>{project.name}</Text>
        {!!end && <View style={styles.rowEnd}>
          {running > 0 && <View testID={`project-running-${project.id}`} style={[styles.dot, {backgroundColor: chatColors.statusProgress}]}/>}
          <Text numberOfLines={1} style={[chatType.bodySm(zh), {color: running > 0 ? chatColors.statusProgress : chatColors.textPlaceholder}]}>{end}</Text>
        </View>}
      </View>
      {!!summary && <Text testID={`project-summary-${project.id}`} numberOfLines={1} style={[chatType.bodySm(containsChinese(summary)), styles.tertiary]}>{summary}</Text>}
    </View>
  </Pressable>;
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
  root: {flex: 1},
  list: {paddingHorizontal: chatMetrics.side, gap: 4},
  mainRow: {flexDirection: 'row', alignItems: 'center', gap: 12, minHeight: 64, paddingHorizontal: 8, paddingVertical: 8, borderRadius: 12, marginBottom: 20},
  sectionHead: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', paddingHorizontal: 8, minHeight: 28, marginBottom: 4},
  plus: {width: 28, height: 28, alignItems: 'center', justifyContent: 'center'},
  plusGlyph: {lineHeight: 26},
  row: {flexDirection: 'row', alignItems: 'center', gap: 12, minHeight: 56, paddingHorizontal: 8, paddingVertical: 8, borderRadius: 12},
  rowTop: {flexDirection: 'row', alignItems: 'center', gap: 8},
  rowEnd: {flexDirection: 'row', alignItems: 'center', gap: 5, flexShrink: 0},
  dot: {width: 6, height: 6, borderRadius: 3},
  glyphBox: {width: 36, height: 36, borderRadius: 10, alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.fillControl},
  note: {paddingHorizontal: 8, paddingVertical: 8},
  current: {backgroundColor: chatColors.selection},
  pressed: {backgroundColor: chatColors.fillControl},
  pressedOpacity: {opacity: 0.7},
  header: {position: 'absolute', left: 0, right: 0, top: 0, flexDirection: 'row', alignItems: 'center',
    justifyContent: 'space-between', paddingHorizontal: chatMetrics.side},
  headerGroup: {flexDirection: 'row', alignItems: 'center', gap: 8},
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
  placeholder: {color: chatColors.textPlaceholder},
  grow: {flex: 1, minWidth: 0},
}));
