/**
 * The Bots in the original sidebar (chat/ChatSidebar). Each gateway project is one Bot, talked to one on one in its own
 * conversation; there are no group chats between Bots, and nothing here offers one.
 *
 * - BotRow: the Bot's face (chat/BotAvatar) at the left, then the Tasks' row frame: its name, a dot while its work runs
 *   (or when it was last active), and one quiet line of its latest news or, before any, who it is.
 * - NewBotForm (the `+`): a name, one of the eight faces and a sentence on who it is (the project's `systemPrompt`) up
 *   front; a default computer and working folder folded away below, for a Bot that works in a repository.
 */
import React, {useState} from 'react';
import {Pressable, StyleSheet, Text, TextInput, View} from 'react-native';
import {chatColors, chatMetrics, chatType, themedStyles} from './chatTheme';
import {listTime, type TakuHomeThread} from './homeModel';
import {BOT_LOOKS, BotAvatar, type BotAccessory} from './BotAvatar';
import {botRowPresentation} from './botRowState';
import type {AvatarMood} from './avatarExpression';
import {ChromeIcon} from './ChromeIcon';
import {DeviceBadge} from './TaskGlyphs';
import {TaskRowFrame, type RowEnd} from './TaskDevices';
import {containsChinese} from '../theme';
import {projectsTextFor, type ProjectsText} from '../i18n/projects';
import {MAX_CWD, MAX_PATHS, MAX_PROJECT_NAME, PROJECT_ICONS, type ProjectDraft, type ProjectIcon, type ProjectSummary} from '../model/projects';
import type {Computer} from '../model/computers';
import type {TaskState} from '../model/taskStatus';

type Language = 'en' | 'zh';

/** The sentence on who a Bot is; the gateway would take more, a sentence or two is the point. */
export const MAX_PERSONA = 600;

const LOOK_NAMES: Record<BotAccessory, keyof ProjectsText> = {
  sparkle: 'lookSparkle', glasses: 'lookGlasses', antenna: 'lookAntenna', beret: 'lookBeret',
  shades: 'lookShades', headphones: 'lookHeadphones', cap: 'lookCap', sprout: 'lookSprout',
};
/** A look's spoken name: "Glasses". */
export const lookName = (icon: ProjectIcon, t: ProjectsText): string => String(t[LOOK_NAMES[BOT_LOOKS[icon].accessory]]);

/**
 * One Bot: its animated face (idle bean eyes at rest, unified live expression while working),
 * its name, and a single-line subtitle that shows what it is doing right now while active or its
 * latest message when idle (never a file path).
 */
export function BotRow({project, thread, taskState, liveMood, language, now, current, onPress}: {
  project: ProjectSummary; thread?: TakuHomeThread; taskState?: TaskState; liveMood?: AvatarMood | null;
  language: Language; now: number; current: boolean; onPress: () => void;
}) {
  const presentation = botRowPresentation({project, thread, taskState, liveMood, language});
  const end: RowEnd | null = !presentation.working && presentation.timestampMs
    ? {kind: 'time', text: listTime(presentation.timestampMs, now, language)}
    : null;
  const metaColor = presentation.subtitleTone === 'active'
    ? chatColors.statusProgress
    : presentation.subtitleTone === 'empty'
      ? chatColors.textPlaceholder
      : undefined;
  const endText = end?.kind === 'time' ? end.text : '';
  return <TaskRowFrame testID={`bot-${project.id}`} title={project.name} end={end} meta={presentation.subtitle} metaColor={metaColor}
    current={current} leading={<BotAvatar icon={project.icon} size={40} mood={presentation.mood}/>}
    label={[project.name, endText, presentation.subtitle].filter(Boolean).join(', ')} onPress={onPress}/>;
}

/** The `+` form: name, face and who it is; a computer and working folder folded away for the Bots that need them. */
export function NewBotForm({language, computers, top, onCancel, onCreate, initialName = '', initialLinkOpen = false}: {
  language: Language; computers: readonly Computer[]; top: number; onCancel: () => void; onCreate: (draft: ProjectDraft) => Promise<void>;
  initialName?: string; initialLinkOpen?: boolean;
}) {
  const t = projectsTextFor(language), zh = language === 'zh';
  const [name, setName] = useState(initialName);
  const [icon, setIcon] = useState<ProjectIcon>('folder');
  const [persona, setPersona] = useState('');
  const [linkOpen, setLinkOpen] = useState(initialLinkOpen);
  const [node, setNode] = useState('');
  const [paths, setPaths] = useState<string[]>([]);
  const [cwd, setCwd] = useState('');
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState('');
  const ready = name.trim().length > 0 && !busy;
  const addPath = () => {
    const trimmed = cwd.trim();
    if (!trimmed) return;
    if (paths.includes(trimmed)) { setCwd(''); return; }
    if (paths.length >= MAX_PATHS) return;
    setPaths(prev => [...prev, trimmed]);
    setCwd('');
  };
  const removePath = (index: number) => {
    setPaths(prev => prev.filter((_, i) => i !== index));
  };
  const submit = async () => {
    if (!ready) return;
    setBusy(true);
    setProblem('');
    const pending = cwd.trim();
    const finalPaths = pending && !paths.includes(pending) && paths.length < MAX_PATHS ? [...paths, pending] : paths;
    try {
      await onCreate({name: name.trim(), icon, ...(persona.trim() ? {systemPrompt: persona.trim()} : {}),
        ...(node ? {defaultNodeId: node} : {}),
        ...(finalPaths.length > 0 ? {defaultCwd: finalPaths[0], paths: finalPaths} : {})});
    } catch {
      setProblem(t.createFailed);
      setBusy(false);
    }
  };
  return <View style={StyleSheet.absoluteFill}>
    <Pressable testID="bot-form-scrim" accessibilityLabel={t.cancel} onPress={onCancel} style={[StyleSheet.absoluteFill, styles.scrim]}/>
    <View testID="bot-form" style={[styles.form, {top: top + 8}]}>
      <View style={styles.titleRow}>
        <BotAvatar icon={icon} size={44} testID="bot-form-preview"/>
        <Text accessibilityRole="header" numberOfLines={1} style={[chatType.bodyLgMedium(zh), styles.primary, styles.grow]}>{name.trim() || t.newBot}</Text>
      </View>
      <View style={styles.field}>
        <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.botName}</Text>
        <TextInput testID="bot-name-input" value={name} onChangeText={setName} maxLength={MAX_PROJECT_NAME} autoFocus
          placeholder={t.botNamePlaceholder} placeholderTextColor={chatColors.placeholder} accessibilityLabel={t.botName}
          returnKeyType="next" style={[chatType.bodyLg(containsChinese(name)), styles.primary, styles.input]}/>
      </View>
      <View style={styles.field}>
        <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.look}</Text>
        <View style={styles.looks}>
          {PROJECT_ICONS.map(item => <Pressable key={item} testID={`bot-look-${item}`} accessibilityRole="button" accessibilityLabel={lookName(item, t)}
            accessibilityState={{selected: icon === item}} onPress={() => setIcon(item)} style={styles.lookCell}>
            <View style={[styles.lookRing, icon === item && styles.lookChosen]}><BotAvatar icon={item} size={40}/></View>
          </Pressable>)}
        </View>
      </View>
      <View style={styles.field}>
        <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.persona}</Text>
        <TextInput testID="bot-persona-input" value={persona} onChangeText={setPersona} maxLength={MAX_PERSONA} multiline
          placeholder={t.personaPlaceholder} placeholderTextColor={chatColors.placeholder} accessibilityLabel={t.persona}
          style={[chatType.bodyMd(containsChinese(persona) || (!persona && zh)), styles.primary, styles.input, styles.persona]}/>
      </View>
      <View style={styles.fold}>
        <Pressable testID="bot-link-toggle" accessibilityRole="button" accessibilityState={{expanded: linkOpen}} onPress={() => setLinkOpen(open => !open)}
          style={({pressed}) => [styles.foldHead, pressed && styles.pressedOpacity]}>
          <Text style={[chatType.bodySm(zh), styles.tertiary, styles.grow]}>{t.linkComputer}</Text>
          <View style={linkOpen ? styles.chevronOpen : undefined}><ChromeIcon name="chevronRight" size={14} color={chatColors.textTertiary}/></View>
        </Pressable>
        {linkOpen && <View testID="bot-link" style={styles.foldBody}>
          {computers.length > 0 && <View style={styles.field}>
            <Text style={[chatType.bodySm(zh), styles.placeholder]}>{t.defaultMac}</Text>
            <View style={styles.chips}>
              <Chip label={t.anyComputer} selected={!node} testID="bot-node-any" onPress={() => setNode('')}/>
              {computers.map(computer => <Chip key={computer.nodeId} label={computer.shortName} selected={node === computer.nodeId} testID={`bot-node-${computer.nodeId}`}
                onPress={() => setNode(computer.nodeId)} badge={<DeviceBadge kind={computer.kind} number={computer.number} size={13}
                  color={node === computer.nodeId ? chatColors.textPrimary : chatColors.textTertiary}/>}/>)}
            </View>
          </View>}
          <View style={styles.field}>
            <Text style={[chatType.bodySm(zh), styles.placeholder]}>{t.workingDir}</Text>
            {paths.length > 0 && <View testID="bot-paths-list" style={styles.pathsList}>
              {paths.map((item, index) => <View key={item} testID={`bot-path-row-${index}`}
                style={[styles.pathRow, index > 0 && styles.pathRowBorder]}>
                <View style={styles.pathMain}>
                  <Text numberOfLines={1} ellipsizeMode="middle" style={[chatType.bodySm(), styles.primary, styles.mono, styles.grow]}>
                    {item}
                  </Text>
                  {index === 0 && <View testID="bot-path-primary" style={styles.primaryBadge}>
                    <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.pathPrimary}</Text>
                  </View>}
                </View>
                <Pressable testID={`bot-path-delete-${index}`} accessibilityRole="button"
                  accessibilityLabel={`${t.pathRemove} ${item}`} onPress={() => removePath(index)}
                  style={({pressed}) => [styles.pathDelete, pressed && styles.pressedOpacity]}>
                  <Text style={[chatType.bodyMd(), styles.tertiary]}>×</Text>
                </Pressable>
              </View>)}
            </View>}
            <View style={styles.pathAddRow}>
              <TextInput testID="bot-cwd-input" value={cwd} onChangeText={setCwd} maxLength={MAX_CWD} autoCapitalize="none" autoCorrect={false}
                placeholder={t.pathInputPlaceholder} placeholderTextColor={chatColors.placeholder} accessibilityLabel={t.workingDir}
                returnKeyType="done" onSubmitEditing={addPath}
                style={[chatType.bodyMd(), styles.primary, styles.input, styles.mono, styles.grow]}/>
              <Pressable testID="bot-path-add" accessibilityRole="button"
                disabled={!cwd.trim() || paths.length >= MAX_PATHS} onPress={addPath}
                style={({pressed}) => [
                  styles.pathAddButton,
                  (!cwd.trim() || paths.length >= MAX_PATHS) && styles.disabled,
                  pressed && styles.pressedOpacity,
                ]}>
                <Text style={[chatType.bodySmMedium(zh), styles.primary]}>{`+ ${t.pathAdd}`}</Text>
              </Pressable>
            </View>
            <Text testID="bot-paths-hint" style={[chatType.bodySm(zh), styles.placeholder]}>{t.pathsGuidanceHint}</Text>
          </View>
        </View>}
      </View>
      {!!problem && <Text accessibilityLiveRegion="polite" style={[chatType.bodySm(zh), {color: chatColors.textError}]}>{problem}</Text>}
      <View style={styles.formActions}>
        <Pressable testID="bot-cancel" accessibilityRole="button" onPress={onCancel} style={({pressed}) => [styles.button, pressed && styles.pressedOpacity]}>
          <Text style={[chatType.bodyMdMedium(zh), styles.secondary]}>{t.cancel}</Text>
        </Pressable>
        <Pressable testID="bot-create" accessibilityRole="button" accessibilityState={{disabled: !ready}} disabled={!ready} onPress={() => { void submit(); }}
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
  titleRow: {flexDirection: 'row', alignItems: 'center', gap: 12},
  field: {gap: 8},
  input: {minHeight: 44, paddingHorizontal: 12, paddingVertical: 8, borderRadius: 12, backgroundColor: chatColors.fillControl},
  pathsList: {borderRadius: 12, backgroundColor: chatColors.fillControl, overflow: 'hidden',
    borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  pathRow: {flexDirection: 'row', alignItems: 'center', gap: 8, paddingLeft: 12, paddingRight: 6, minHeight: 38},
  pathRowBorder: {borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: chatColors.hairline},
  pathMain: {flex: 1, minWidth: 0, flexDirection: 'row', alignItems: 'center', gap: 8},
  primaryBadge: {paddingHorizontal: 6, paddingVertical: 2, borderRadius: 6, backgroundColor: chatColors.surfaceRaised,
    borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  pathDelete: {width: 28, height: 28, borderRadius: 14, alignItems: 'center', justifyContent: 'center'},
  pathAddRow: {flexDirection: 'row', alignItems: 'center', gap: 8},
  pathAddButton: {height: 44, paddingHorizontal: 12, borderRadius: 12, alignItems: 'center', justifyContent: 'center',
    backgroundColor: chatColors.fillControl, borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  persona: {minHeight: 64, maxHeight: 120, textAlignVertical: 'top'},
  mono: {fontFamily: 'TakuCode'},
  // Four faces a row, two rows: each a 48 dp target with a quiet ring around the chosen one.
  looks: {flexDirection: 'row', flexWrap: 'wrap', rowGap: 8},
  lookCell: {width: '25%', alignItems: 'center'},
  lookRing: {width: 48, height: 48, borderRadius: 16, alignItems: 'center', justifyContent: 'center', borderWidth: 1.5, borderColor: 'transparent'},
  lookChosen: {borderColor: chatColors.textTertiary, backgroundColor: chatColors.fillControl},
  fold: {borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: chatColors.hairline, paddingTop: 12, gap: 12},
  foldHead: {flexDirection: 'row', alignItems: 'center', gap: 8, minHeight: 24},
  foldBody: {gap: 12},
  chevronOpen: {transform: [{rotate: '90deg'}]},
  chips: {flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  chip: {flexDirection: 'row', alignItems: 'center', gap: 6, height: 32, paddingHorizontal: 12, borderRadius: 16, borderWidth: 1, borderColor: chatColors.hairline},
  chipSelected: {backgroundColor: chatColors.fillControl, borderColor: chatColors.textTertiary},
  formActions: {flexDirection: 'row', justifyContent: 'flex-end', gap: 8},
  button: {height: 40, paddingHorizontal: 18, borderRadius: 20, alignItems: 'center', justifyContent: 'center'},
  primaryButton: {backgroundColor: chatColors.pill},
  disabled: {opacity: 0.4},
  grow: {flex: 1},
  primary: {color: chatColors.textPrimary},
  secondary: {color: chatColors.textSecondary},
  tertiary: {color: chatColors.textTertiary},
  placeholder: {color: chatColors.textPlaceholder},
}));
