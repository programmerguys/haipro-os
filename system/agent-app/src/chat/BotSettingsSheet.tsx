/**
 * Bot Settings Sheet (Renma-style configuration drawer for a single Bot): opened from the title row's `ⓘ` button on a
 * Bot's conversation. Groups everything that defines the Bot into five clean sections — Identity & Look, Computer &
 * Folder, Heartbeat & Schedule (PR #75 `pulse`), Event Triggers (PR #81 `triggers`), and All Tasks (PR #82 dispatched
 * work only) — with a Save button that highlights only when there are unsaved changes.
 *
 * "Pin this Bot" sits at the top of Identity & Look as the fallback to the Bots list's row swipe. It is not part of the
 * draft: it writes the same `pinned` field at once (the list reorders behind the sheet) and never makes Save light up.
 */
import React, {useEffect, useMemo, useState} from 'react';
import {Animated, Easing, Pressable, ScrollView, StyleSheet, Text, TextInput, View} from 'react-native';
import Svg, {Circle, Path} from 'react-native-svg';
import {AllTaskRow} from './AllTasksSheet';
import {BotAvatar} from './BotAvatar';
import {lookName} from './BotRows';
import {RoundButton} from './ChatOverlays';
import {PulseDot} from './DelegationCard';
import {EventSourceIcon} from './EventSourceIcon';
import {DeviceBadge} from './TaskGlyphs';
import {clockTime} from './TaskRunSheet';
import {useClock} from './TopTaskStrip';
import {chatColors, chatMetrics, chatType, themedStyles} from './chatTheme';
import {useMotionAllowed} from './useMotionAllowed';
import {containsChinese} from '../theme';
import {ArtifactInfoSection} from '../documents/ArtifactInfoSection';
import type {ArtifactSummary} from '../documents/documentClientCore';
import {projectsTextFor, type ProjectsText} from '../i18n/projects';
import type {Computer} from '../model/computers';
import {
  allTasksOrder, DEFAULT_COOLDOWN_SECONDS, isValidAbsolutePath, isValidGithubRepo, MAX_CWD, MAX_GITHUB_REPO,
  MAX_PROJECT_NAME, MAX_SENDER_FILTER,
  MAX_SYSTEM_PROMPT, MAX_TRIGGER_INSTRUCTION, PACKAGE_TRIGGER_SOURCES, parseKeywordsInput, PROJECT_ICONS,
  projectToUpdateDraft, projectUpdateDirty, PULSE_INTERVAL_PRESETS, stripOpen, TRIGGER_SOURCES,
  validateProjectUpdate,
  type BotTrigger, type BotTriggerSource, type ProjectSummary, type ProjectUpdateDraft, type ProjectUpdateError,
  type StripTask,
} from '../model/projects';

type Language = 'en' | 'zh';

/** The sheet's share of the host's height: tall enough for five grouped sections while leaving the top scrim visible. */
export const BOT_SETTINGS_SHARE = 0.88;

const QUIET_PRESETS = ['01:30-08:30', '23:00-08:00', ''] as const;
const COOLDOWN_PRESETS = [0, 60, 300, 900] as const;

const SOURCE_KEYS: Record<BotTriggerSource, keyof ProjectsText> = {
  lark: 'sourceLark', wechat: 'sourceWechat', notification: 'sourceNotification', github: 'sourceGithub',
  webhook: 'sourceWebhook', calendar: 'sourceCalendar', delegate: 'sourceDelegate', custom: 'sourceCustom',
};

const ERROR_KEYS: Record<ProjectUpdateError, keyof ProjectsText> = {
  name: 'errName', nodeId: 'errNodeId', cwd: 'errCwd', pulseInterval: 'errPulseInterval', quietHours: 'errQuietHours',
  githubRepo: 'errGithubRepo',
  triggerPackage: 'errTriggerPackage', triggerKeywords: 'errTriggerKeywords',
  triggerCooldown: 'errTriggerCooldown', triggerInstruction: 'errTriggerInstruction',
};

const sourceLabel = (source: BotTriggerSource, t: ProjectsText): string => String(t[SOURCE_KEYS[source]]);

const intervalLabel = (minutes: number, language: Language): string => {
  if (language === 'zh') return minutes >= 60 && minutes % 60 === 0 ? `${minutes / 60} 小时` : `${minutes} 分钟`;
  return minutes >= 60 && minutes % 60 === 0 ? `${minutes / 60}h` : `${minutes}m`;
};

const cooldownLabel = (seconds: number, language: Language): string => {
  if (language === 'zh') return seconds === 0 ? '0 秒' : seconds % 60 === 0 ? `${seconds / 60} 分钟` : `${seconds} 秒`;
  return seconds === 0 ? '0s' : seconds % 60 === 0 ? `${seconds / 60}m` : `${seconds}s`;
};

const splitQuietHours = (quietHours: string): [string, string] => {
  const parts = quietHours.trim().split('-');
  return parts.length === 2 ? [parts[0].trim(), parts[1].trim()] : ['', ''];
};

const combineQuietHours = (start: string, end: string): string => {
  const a = start.trim(), b = end.trim();
  return !a && !b ? '' : `${a}-${b}`;
};

interface TriggerEditorState {
  /** Index in `draft.triggers`, or -1 when creating a new rule. */
  index: number;
  id?: string;
  enabled: boolean;
  source: BotTriggerSource;
  appPackage: string;
  keywordsText: string;
  senderFilter: string;
  cooldownText: string;
  respectQuietHours: boolean;
  instruction: string;
}

const emptyTriggerEditor = (): TriggerEditorState => ({
  index: -1, enabled: true, source: 'lark', appPackage: '', keywordsText: '', senderFilter: '',
  cooldownText: String(DEFAULT_COOLDOWN_SECONDS), respectQuietHours: true, instruction: '',
});

const editorFromTrigger = (trigger: BotTrigger, index: number): TriggerEditorState => ({
  index,
  ...(trigger.id ? {id: trigger.id} : {}),
  enabled: trigger.enabled,
  source: trigger.source,
  appPackage: trigger.appPackage ?? '',
  keywordsText: (trigger.keywords ?? []).join(', '),
  senderFilter: trigger.senderFilter ?? '',
  cooldownText: String(trigger.cooldownSeconds),
  respectQuietHours: trigger.respectQuietHours,
  instruction: trigger.instruction ?? '',
});

/**
 * The title row's Bot Info glyph (`ⓘ`): a quiet 18 dp circle with a centred `i`, in the title row's icon ink; a tiny
 * breathing dot rides its upper right while any Task of this Bot runs.
 */
export function BotInfoGlyph({running, size = 18}: {running: boolean; size?: number}) {
  return <View style={{width: size, height: size}} accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
    <Svg testID="bot-info-glyph" width={size} height={size} viewBox="0 0 24 24">
      <Circle cx={12} cy={12} r={9.2} stroke={chatColors.icon} strokeWidth={1.85} fill="none"/>
      <Path d="M12 11.2v5.3" stroke={chatColors.icon} strokeWidth={1.9} strokeLinecap="round"/>
      <Circle cx={12} cy={7.8} r={1.15} fill={chatColors.icon}/>
    </Svg>
    {running && <View testID="bot-info-running-dot" style={styles.runningDot}><PulseDot color={chatColors.statusProgress}/></View>}
  </View>;
}

export function BotSettingsSheet({project, computers, tasks, artifacts, loadArtifacts, onOpenArtifact, language, now: fixedNow, hostHeight, bottomInset, onSave, onSetPinned, onOpenTask, onClose}: {
  project: ProjectSummary;
  computers: readonly Computer[];
  tasks: readonly StripTask[];
  artifacts?: readonly ArtifactSummary[];
  loadArtifacts?: () => Promise<readonly ArtifactSummary[]>;
  onOpenArtifact?: (artifact: ArtifactSummary) => void;
  language: Language;
  now?: number;
  hostHeight: number;
  bottomInset: number;
  onSave: (draft: ProjectUpdateDraft) => Promise<ProjectSummary | void>;
  /** Pins or unpins the Bot at once (absent: no pin row, e.g. a host without it). */
  onSetPinned?: (pinned: boolean) => Promise<unknown>;
  onOpenTask: (task: StripTask) => void;
  onClose: () => void;
}) {
  const t = projectsTextFor(language), zh = language === 'zh';
  const motion = useMotionAllowed();
  const height = Math.round(hostHeight * BOT_SETTINGS_SHARE);
  const [rise] = useState(() => new Animated.Value(motion ? 1 : 0));
  useEffect(() => {
    Animated.timing(rise, {toValue: 0, duration: motion ? 260 : 0, easing: Easing.bezier(0.22, 1, 0.36, 1), useNativeDriver: true}).start();
  }, [rise, motion]);

  const [draft, setDraft] = useState<ProjectUpdateDraft>(() => projectToUpdateDraft(project));
  const [newPath, setNewPath] = useState('');
  const [newRepo, setNewRepo] = useState('');
  const [quietStart, setQuietStart] = useState(() => splitQuietHours(project.pulse?.quietHours ?? projectToUpdateDraft(project).pulse.quietHours)[0]);
  const [quietEnd, setQuietEnd] = useState(() => splitQuietHours(project.pulse?.quietHours ?? projectToUpdateDraft(project).pulse.quietHours)[1]);
  const [editor, setEditor] = useState<TriggerEditorState | null>(null);
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState('');
  // The pin follows the Bot as the list holds it; while a change is out, the switch shows where it is going.
  const [pinGoal, setPinGoal] = useState<boolean | null>(null);
  const pinnedNow = pinGoal ?? project.pinned;
  const togglePinned = async () => {
    if (!onSetPinned || pinGoal !== null) return;
    const next = !project.pinned;
    setPinGoal(next);
    setProblem('');
    try { await onSetPinned(next); }
    catch { setProblem(t.pinFailed); }
    finally { setPinGoal(null); }
  };

  const dirty = useMemo(() => projectUpdateDirty(project, draft) || newPath.trim().length > 0 || newRepo.trim().length > 0,
    [project, draft, newPath, newRepo]);
  const canSave = dirty && !busy;

  const taskList = allTasksOrder(tasks);
  const openTasks = taskList.filter(stripOpen).length;
  const now = useClock(openTasks > 0, fixedNow);

  const patchDraft = (patch: Partial<ProjectUpdateDraft>) => {
    setProblem('');
    setDraft(prev => ({...prev, ...patch}));
  };

  const patchPaths = (nextPaths: readonly string[]) => {
    patchDraft({paths: [...nextPaths], defaultCwd: nextPaths[0] ?? ''});
  };

  const addPath = () => {
    const trimmed = newPath.trim();
    if (!trimmed) return;
    if (!isValidAbsolutePath(trimmed)) {
      setProblem(t.errCwd);
      return;
    }
    if (draft.paths.includes(trimmed)) {
      setNewPath('');
      setProblem('');
      return;
    }
    patchPaths([...draft.paths, trimmed]);
    setNewPath('');
  };

  const removePath = (index: number) => {
    patchPaths(draft.paths.filter((_, i) => i !== index));
  };

  /** The repositories with [raw] added (any number; a duplicate is kept once): null (and the problem shown) when it is malformed. */
  const withRepo = (repos: readonly string[], raw: string): string[] | null => {
    const repo = raw.trim();
    if (!repo) return [...repos];
    if (!isValidGithubRepo(repo)) { setProblem(t.errGithubRepo); return null; }
    if (repos.some(item => item.toLowerCase() === repo.toLowerCase())) return [...repos];
    return [...repos, repo];
  };

  const addRepo = () => {
    const next = withRepo(draft.githubRepos, newRepo);
    if (!next) return;
    patchDraft({githubRepos: next});
    setNewRepo('');
  };

  const removeRepo = (index: number) => {
    patchDraft({githubRepos: draft.githubRepos.filter((_, i) => i !== index)});
  };

  const patchPulse = (patch: Partial<ProjectUpdateDraft['pulse']>) => {
    setProblem('');
    setDraft(prev => ({...prev, pulse: {...prev.pulse, ...patch}}));
  };

  const applyQuietInputs = (nextStart: string, nextEnd: string) => {
    setQuietStart(nextStart);
    setQuietEnd(nextEnd);
    patchPulse({quietHours: combineQuietHours(nextStart, nextEnd)});
  };

  const pickQuietPreset = (preset: string) => {
    const [a, b] = splitQuietHours(preset);
    setQuietStart(a);
    setQuietEnd(b);
    patchPulse({quietHours: preset});
  };

  const toggleTriggerEnabled = (index: number) => {
    setProblem('');
    setDraft(prev => ({
      ...prev,
      triggers: prev.triggers.map((item, i) => i === index ? {...item, enabled: !item.enabled} : item),
    }));
  };

  const deleteTrigger = (index: number) => {
    setProblem('');
    setDraft(prev => ({...prev, triggers: prev.triggers.filter((_, i) => i !== index)}));
    setEditor(prev => (prev && prev.index === index ? null : prev));
  };

  const commitTriggerEditor = () => {
    if (!editor) return;
    const rawCooldown = editor.cooldownText.trim();
    const parsedCooldown = rawCooldown === '' ? DEFAULT_COOLDOWN_SECONDS : Number(rawCooldown);
    const cooldownSeconds = Number.isInteger(parsedCooldown) ? parsedCooldown : -1;
    const keywords = parseKeywordsInput(editor.keywordsText);
    const pkg = editor.appPackage.trim();
    const sender = editor.senderFilter.trim();
    const instruction = editor.instruction.trim();
    const nextTrigger: BotTrigger = {
      ...(editor.id ? {id: editor.id} : {}),
      enabled: editor.enabled,
      source: editor.source,
      ...(pkg && PACKAGE_TRIGGER_SOURCES.includes(editor.source) ? {appPackage: pkg} : {}),
      ...(keywords.length ? {keywords} : {}),
      ...(sender ? {senderFilter: sender} : {}),
      cooldownSeconds,
      respectQuietHours: editor.respectQuietHours,
      ...(instruction ? {instruction} : {}),
    };
    const candidateTriggers = editor.index < 0
      ? [...draft.triggers, nextTrigger]
      : draft.triggers.map((item, i) => i === editor.index ? nextTrigger : item);
    const err = validateProjectUpdate({...draft, triggers: candidateTriggers});
    if (err && err.startsWith('trigger')) {
      setProblem(String(t[ERROR_KEYS[err]]));
      return;
    }
    setProblem('');
    setDraft(prev => ({...prev, triggers: candidateTriggers}));
    setEditor(null);
  };

  const handleSave = async () => {
    if (!canSave) return;
    let draftToSave = draft;
    const pendingPath = newPath.trim();
    if (pendingPath) {
      if (!isValidAbsolutePath(pendingPath)) {
        setProblem(t.errCwd);
        return;
      }
      const mergedPaths = draft.paths.includes(pendingPath) ? [...draft.paths] : [...draft.paths, pendingPath];
      draftToSave = {...draft, paths: mergedPaths, defaultCwd: mergedPaths[0] ?? ''};
    }
    const pendingRepo = newRepo.trim();
    if (pendingRepo) {
      const repos = withRepo(draftToSave.githubRepos, pendingRepo);
      if (!repos) return;
      draftToSave = {...draftToSave, githubRepos: repos};
    }
    const err = validateProjectUpdate(draftToSave);
    if (err) {
      setProblem(String(t[ERROR_KEYS[err]]));
      return;
    }
    setBusy(true);
    setProblem('');
    try {
      const saved = await onSave(draftToSave);
      if (saved) {
        const next = projectToUpdateDraft(saved);
        setDraft(next);
        const [a, b] = splitQuietHours(next.pulse.quietHours);
        setQuietStart(a);
        setQuietEnd(b);
      } else if (pendingPath || pendingRepo) {
        setDraft(draftToSave);
      }
      setNewPath('');
      setNewRepo('');
      setBusy(false);
    } catch {
      setProblem(t.saveFailed);
      setBusy(false);
    }
  };

  const showAppPackage = editor !== null && PACKAGE_TRIGGER_SOURCES.includes(editor.source);
  const bufferedCount = project.bufferedEventCount ?? 0;

  return <View style={StyleSheet.absoluteFill} pointerEvents="box-none">
    <Pressable testID="bot-settings-scrim" accessibilityLabel={t.close} onPress={onClose} style={[StyleSheet.absoluteFill, styles.scrim]}/>
    <Animated.View testID="bot-settings-sheet" accessibilityViewIsModal
      style={[styles.sheet, {height, transform: [{translateY: rise.interpolate({inputRange: [0, 1], outputRange: [0, height]})}]}]}>
      <View style={styles.grabberRow}><View style={styles.grabber}/></View>

      {/* Header: live avatar preview, title, Save pill (highlighted only when dirty), Close */}
      <View style={styles.head}>
        <BotAvatar icon={draft.icon} size={40} testID="bot-settings-preview"/>
        <View style={styles.grow}>
          <Text accessibilityRole="header" numberOfLines={1} style={[chatType.bodyLgMedium(containsChinese(draft.name || project.name)), styles.primary]}>
            {draft.name.trim() || project.name}
          </Text>
          <Text numberOfLines={1} style={[chatType.bodySm(zh), styles.tertiary]}>{t.botSettings}</Text>
        </View>
        <Pressable testID="bot-settings-save" accessibilityRole="button" accessibilityState={{disabled: !canSave}}
          disabled={!canSave} onPress={() => { void handleSave(); }}
          style={({pressed}) => [styles.saveButton, canSave ? styles.saveActive : styles.saveIdle, pressed && canSave && styles.pressed]}>
          <Text style={[chatType.bodySmMedium(zh), {color: canSave ? chatColors.pillText : chatColors.textTertiary}]}>
            {busy ? t.saving : t.save}
          </Text>
        </Pressable>
        <RoundButton icon="close" iconSize={16} size={36} label={t.close} testID="bot-settings-close" onPress={onClose}/>
      </View>

      {!!problem && <View testID="bot-settings-error" style={styles.errorBanner}>
        <Text accessibilityLiveRegion="polite" style={[chatType.bodySm(zh), {color: chatColors.textError}]}>{problem}</Text>
      </View>}

      <ScrollView testID="bot-settings-scroll" style={styles.grow} keyboardShouldPersistTaps="handled"
        contentContainerStyle={[styles.body, {paddingBottom: bottomInset + 24}]}>

        {/* Group 1 · Identity & Look */}
        <View style={styles.section} testID="bot-settings-section-identity">
          <Text style={[chatType.bodySmMedium(zh), styles.sectionLabel]}>{t.sectionIdentity}</Text>
          <View style={styles.card}>
            {onSetPinned && <View testID="bot-settings-pin-row" style={styles.switchRow}>
              <View style={styles.grow}>
                <Text style={[chatType.bodyMdMedium(zh), styles.primary]}>{t.pinThisBot}</Text>
                <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.pinThisBotHint}</Text>
              </View>
              <PillToggle testID="bot-settings-pin-toggle" value={pinnedNow} label={t.pinThisBot} onToggle={() => { void togglePinned(); }}/>
            </View>}
            <View style={styles.field}>
              <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.botName}</Text>
              <TextInput testID="bot-settings-name" value={draft.name} onChangeText={value => patchDraft({name: value})}
                maxLength={MAX_PROJECT_NAME} placeholder={t.botNamePlaceholder} placeholderTextColor={chatColors.placeholder}
                accessibilityLabel={t.botName} style={[chatType.bodyMd(containsChinese(draft.name)), styles.primary, styles.input]}/>
            </View>
            <View style={styles.field}>
              <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.look}</Text>
              <View style={styles.looks}>
                {PROJECT_ICONS.map(item => <Pressable key={item} testID={`bot-settings-look-${item}`} accessibilityRole="button"
                  accessibilityLabel={lookName(item, t)} accessibilityState={{selected: draft.icon === item}}
                  onPress={() => patchDraft({icon: item})} style={styles.lookCell}>
                  <View style={[styles.lookRing, draft.icon === item && styles.lookChosen]}><BotAvatar icon={item} size={40}/></View>
                </Pressable>)}
              </View>
            </View>
            <View style={styles.field}>
              <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.systemPromptLabel}</Text>
              <TextInput testID="bot-settings-prompt" value={draft.systemPrompt} onChangeText={value => patchDraft({systemPrompt: value})}
                maxLength={MAX_SYSTEM_PROMPT} multiline placeholder={t.systemPromptPlaceholder} placeholderTextColor={chatColors.placeholder}
                accessibilityLabel={t.systemPromptLabel}
                style={[chatType.bodyMd(containsChinese(draft.systemPrompt) || (!draft.systemPrompt && zh)), styles.primary, styles.input, styles.multiline]}/>
            </View>
          </View>
        </View>

        {/* Group 2 · Computer & Folder */}
        <View style={styles.section} testID="bot-settings-section-environment">
          <Text style={[chatType.bodySmMedium(zh), styles.sectionLabel]}>{t.sectionEnvironment}</Text>
          <View style={styles.card}>
            <View style={styles.field}>
              <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.defaultMac}</Text>
              <View style={styles.chips}>
                <Chip label={t.anyComputer} selected={!draft.defaultNodeId.trim()} testID="bot-settings-node-any"
                  onPress={() => patchDraft({defaultNodeId: ''})}/>
                {computers.map(computer => <Chip key={computer.nodeId} label={computer.shortName}
                  selected={draft.defaultNodeId.trim() === computer.nodeId} testID={`bot-settings-node-${computer.nodeId}`}
                  onPress={() => patchDraft({defaultNodeId: computer.nodeId})}
                  badge={<DeviceBadge kind={computer.kind} number={computer.number} size={13}
                    color={draft.defaultNodeId.trim() === computer.nodeId ? chatColors.textPrimary : chatColors.textTertiary}/>}/>)}
              </View>
              <TextInput testID="bot-settings-node-input" value={draft.defaultNodeId}
                onChangeText={value => patchDraft({defaultNodeId: value})} maxLength={32}
                autoCapitalize="none" autoCorrect={false} placeholder={t.customNodeIdPlaceholder}
                placeholderTextColor={chatColors.placeholder} accessibilityLabel={t.customNodeId}
                style={[chatType.bodySm(), styles.primary, styles.input, styles.mono]}/>
            </View>
            <View style={styles.field}>
              <View style={styles.fieldHead}>
                <Text style={[chatType.bodySm(zh), styles.tertiary, styles.grow]}>
                  {draft.paths.length > 0 ? `${t.workingDir} · ${draft.paths.length}` : t.workingDir}
                </Text>
                {draft.paths.length > 0 && <Pressable testID="bot-settings-paths-clear" accessibilityRole="button"
                  onPress={() => { setNewPath(''); patchPaths([]); }} style={({pressed}) => [pressed && styles.pressed]}>
                  <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.clear}</Text>
                </Pressable>}
              </View>
              {draft.paths.length > 0 && <View testID="bot-settings-paths-list" style={styles.pathsList}>
                {draft.paths.map((item, index) => <View key={item} testID={`bot-settings-path-row-${index}`}
                  style={[styles.pathRow, index > 0 && styles.pathRowBorder]}>
                  <View style={styles.pathMain}>
                    <Text numberOfLines={1} ellipsizeMode="middle" style={[chatType.bodySm(), styles.primary, styles.mono, styles.grow]}>
                      {item}
                    </Text>
                    {index === 0 && <View testID="bot-settings-path-primary" style={styles.primaryBadge}>
                      <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.pathPrimary}</Text>
                    </View>}
                  </View>
                  <Pressable testID={`bot-settings-path-delete-${index}`} accessibilityRole="button"
                    accessibilityLabel={`${t.pathRemove} ${item}`} onPress={() => removePath(index)}
                    style={({pressed}) => [styles.pathDelete, pressed && styles.pressed]}>
                    <Text style={[chatType.bodyMd(), styles.tertiary]}>×</Text>
                  </Pressable>
                </View>)}
              </View>}
              <View style={styles.pathAddRow}>
                <TextInput testID="bot-settings-path-input" value={newPath}
                  onChangeText={value => { setProblem(''); setNewPath(value); }}
                  maxLength={MAX_CWD} autoCapitalize="none" autoCorrect={false}
                  placeholder={t.pathInputPlaceholder} placeholderTextColor={chatColors.placeholder}
                  accessibilityLabel={t.pathInputLabel} returnKeyType="done" onSubmitEditing={addPath}
                  style={[chatType.bodySm(), styles.primary, styles.input, styles.mono, styles.grow]}/>
                <Pressable testID="bot-settings-path-add" accessibilityRole="button"
                  disabled={!newPath.trim()}
                  onPress={addPath}
                  style={({pressed}) => [
                    styles.pathAddButton,
                    !newPath.trim() && styles.disabled,
                    pressed && styles.pressed,
                  ]}>
                  <Text style={[chatType.bodySmMedium(zh), styles.primary]}>{`+ ${t.pathAdd}`}</Text>
                </Pressable>
              </View>
              <Text testID="bot-settings-paths-hint" style={[chatType.bodySm(zh), styles.placeholder]}>{t.pathsGuidanceHint}</Text>
            </View>
          </View>
        </View>

        {/* Group 3 · Heartbeat & Schedule (PR #75 pulse) */}
        <View style={styles.section} testID="bot-settings-section-pulse">
          <Text style={[chatType.bodySmMedium(zh), styles.sectionLabel]}>{t.sectionPulse}</Text>
          <View style={styles.card}>
            <View style={styles.switchRow}>
              <View style={styles.grow}>
                <Text style={[chatType.bodyMdMedium(zh), styles.primary]}>{t.pulseEnabled}</Text>
                <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.pulseEnabledDesc}</Text>
                {!!project.pulse?.lastPulseAtMs && <Text style={[chatType.bodySm(zh), styles.placeholder]}>
                  {t.pulseLastAt.replace('{time}', clockTime(project.pulse.lastPulseAtMs))}
                </Text>}
              </View>
              <PillToggle testID="bot-settings-pulse-toggle" value={draft.pulse.enabled} label={t.pulseEnabled}
                onToggle={() => patchPulse({enabled: !draft.pulse.enabled})}/>
            </View>

            <View style={styles.divider}/>

            <View style={styles.field}>
              <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.pulseInterval}</Text>
              <View style={styles.chips}>
                {PULSE_INTERVAL_PRESETS.map(minutes => <Chip key={minutes} label={intervalLabel(minutes, language)}
                  selected={draft.pulse.intervalMinutes === minutes} testID={`bot-settings-interval-${minutes}`}
                  onPress={() => patchPulse({intervalMinutes: minutes})}/>)}
              </View>
            </View>

            <View style={styles.field}>
              <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.pulseQuietHours}</Text>
              <View style={styles.chips}>
                {QUIET_PRESETS.map(preset => <Chip key={preset || 'off'} label={preset || t.pulseQuietOff}
                  selected={draft.pulse.quietHours.trim() === preset} testID={`bot-settings-quiet-${preset || 'off'}`}
                  onPress={() => pickQuietPreset(preset)}/>)}
              </View>
              <View style={styles.quietRow}>
                <TextInput testID="bot-settings-quiet-start" value={quietStart}
                  onChangeText={value => applyQuietInputs(value, quietEnd)} maxLength={5}
                  placeholder="23:00" placeholderTextColor={chatColors.placeholder} accessibilityLabel={t.pulseQuietStart}
                  style={[chatType.bodySm(), styles.primary, styles.input, styles.mono, styles.quietInput]}/>
                <Text style={[chatType.bodyMd(), styles.tertiary]}>–</Text>
                <TextInput testID="bot-settings-quiet-end" value={quietEnd}
                  onChangeText={value => applyQuietInputs(quietStart, value)} maxLength={5}
                  placeholder="08:00" placeholderTextColor={chatColors.placeholder} accessibilityLabel={t.pulseQuietEnd}
                  style={[chatType.bodySm(), styles.primary, styles.input, styles.mono, styles.quietInput]}/>
              </View>
              <Text style={[chatType.bodySm(zh), styles.placeholder]}>{t.pulseQuietHint}</Text>
            </View>

            <Text style={[chatType.bodySm(zh), styles.placeholder]}>{t.pulsePromptNote}</Text>
          </View>
        </View>

        {/* Group 4 · Event Triggers (PR #81 triggers) */}
        <View style={styles.section} testID="bot-settings-section-triggers">
          <View style={styles.sectionHead}>
            <Text style={[chatType.bodySmMedium(zh), styles.sectionLabel, styles.grow]}>
              {draft.triggers.length > 0 ? `${t.sectionTriggers} · ${draft.triggers.length}` : t.sectionTriggers}
            </Text>
            <Pressable testID="bot-settings-trigger-add" accessibilityRole="button"
              onPress={() => { setProblem(''); setEditor(emptyTriggerEditor()); }}
              style={({pressed}) => [styles.smallAction, pressed && styles.pressed]}>
              <Text style={[chatType.bodySmMedium(zh), styles.primary]}>{`+ ${t.triggersAdd}`}</Text>
            </Pressable>
          </View>

          {bufferedCount > 0 && <View testID="bot-settings-buffered" style={styles.bufferedBadge}>
            <Text style={[chatType.bodySm(zh), {color: chatColors.statusAttention}]}>
              {t.triggersBuffered.replace('{count}', String(bufferedCount))}
            </Text>
          </View>}

          <View style={styles.card}>
            {draft.triggers.length === 0 && !editor && (
              <Text testID="bot-settings-triggers-empty" style={[chatType.bodySm(zh), styles.tertiary]}>{t.triggersEmpty}</Text>
            )}

            {draft.triggers.map((trigger, index) => {
              const summaryParts = [
                trigger.keywords?.length ? trigger.keywords.join(', ') : t.triggerAnyEvent,
                trigger.senderFilter ?? '',
                `${cooldownLabel(trigger.cooldownSeconds, language)}`,
                trigger.respectQuietHours ? t.triggerQuietRespected : '',
              ].filter(Boolean);
              return <View key={trigger.id ?? `idx-${index}`} testID={`bot-settings-trigger-row-${index}`}
                style={[styles.triggerRow, index > 0 && styles.triggerRowBorder]}>
                <View style={styles.triggerTop}>
                  <View testID={`bot-settings-trigger-source-badge-${index}`} style={styles.sourceBadge}>
                    <EventSourceIcon source={trigger.source} appPackage={trigger.appPackage}/>
                    <Text style={[chatType.bodySmMedium(zh), styles.primary]}>{sourceLabel(trigger.source, t)}</Text>
                  </View>
                  <View style={styles.grow}>
                    <Text numberOfLines={1} style={[chatType.bodySm(zh), trigger.enabled ? styles.secondary : styles.placeholder]}>
                      {summaryParts.join(' · ')}
                    </Text>
                    {!!trigger.instruction && <Text numberOfLines={1} style={[chatType.bodySm(zh), styles.placeholder]}>
                      {trigger.instruction}
                    </Text>}
                  </View>
                  <PillToggle testID={`bot-settings-trigger-toggle-${index}`} value={trigger.enabled}
                    label={sourceLabel(trigger.source, t)} onToggle={() => toggleTriggerEnabled(index)}/>
                </View>
                <View style={styles.triggerActions}>
                  <Pressable testID={`bot-settings-trigger-edit-${index}`} accessibilityRole="button"
                    onPress={() => { setProblem(''); setEditor(editorFromTrigger(trigger, index)); }}
                    style={({pressed}) => [styles.textAction, pressed && styles.pressed]}>
                    <Text style={[chatType.bodySm(zh), styles.secondary]}>{t.triggerEdit}</Text>
                  </Pressable>
                  <Pressable testID={`bot-settings-trigger-delete-${index}`} accessibilityRole="button"
                    onPress={() => deleteTrigger(index)}
                    style={({pressed}) => [styles.textAction, pressed && styles.pressed]}>
                    <Text style={[chatType.bodySm(zh), {color: chatColors.destructive}]}>{t.triggerDelete}</Text>
                  </Pressable>
                </View>
              </View>;
            })}

            {editor && <View testID="bot-settings-trigger-editor" style={[styles.editorBox, draft.triggers.length > 0 && styles.triggerRowBorder]}>
              <Text style={[chatType.bodyMdMedium(zh), styles.primary]}>
                {editor.index < 0 ? t.triggerNewTitle : t.triggerEditTitle}
              </Text>
              <View style={styles.field}>
                <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.triggerSource}</Text>
                <View style={styles.chips}>
                  {TRIGGER_SOURCES.map(src => <Chip key={src} label={sourceLabel(src, t)} selected={editor.source === src}
                    badge={<EventSourceIcon source={src} appPackage={editor.source === src ? editor.appPackage : undefined}/>}
                    testID={`bot-settings-trigger-source-${src}`}
                    onPress={() => setEditor(prev => prev ? {...prev, source: src} : prev)}/>)}
                </View>
              </View>
              {showAppPackage && <View style={styles.field}>
                <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.triggerAppPackage}</Text>
                <TextInput testID="bot-settings-trigger-package" value={editor.appPackage}
                  onChangeText={value => setEditor(prev => prev ? {...prev, appPackage: value} : prev)}
                  autoCapitalize="none" autoCorrect={false} placeholder={t.triggerAppPackagePlaceholder}
                  placeholderTextColor={chatColors.placeholder} accessibilityLabel={t.triggerAppPackage}
                  style={[chatType.bodySm(), styles.primary, styles.input, styles.mono]}/>
              </View>}
              <View style={styles.field}>
                <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.triggerKeywords}</Text>
                <TextInput testID="bot-settings-trigger-keywords" value={editor.keywordsText}
                  onChangeText={value => setEditor(prev => prev ? {...prev, keywordsText: value} : prev)}
                  placeholder={t.triggerKeywordsPlaceholder} placeholderTextColor={chatColors.placeholder}
                  accessibilityLabel={t.triggerKeywords}
                  style={[chatType.bodySm(containsChinese(editor.keywordsText)), styles.primary, styles.input]}/>
              </View>
              <View style={styles.field}>
                <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.triggerSender}</Text>
                <TextInput testID="bot-settings-trigger-sender" value={editor.senderFilter}
                  onChangeText={value => setEditor(prev => prev ? {...prev, senderFilter: value} : prev)}
                  maxLength={MAX_SENDER_FILTER} placeholder={t.triggerSenderPlaceholder}
                  placeholderTextColor={chatColors.placeholder} accessibilityLabel={t.triggerSender}
                  style={[chatType.bodySm(containsChinese(editor.senderFilter)), styles.primary, styles.input]}/>
              </View>
              <View style={styles.field}>
                <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.triggerCooldown}</Text>
                <View style={styles.chips}>
                  {COOLDOWN_PRESETS.map(sec => <Chip key={sec} label={cooldownLabel(sec, language)}
                    selected={editor.cooldownText.trim() === String(sec)} testID={`bot-settings-trigger-cooldown-${sec}`}
                    onPress={() => setEditor(prev => prev ? {...prev, cooldownText: String(sec)} : prev)}/>)}
                </View>
                <TextInput testID="bot-settings-trigger-cooldown-input" value={editor.cooldownText}
                  onChangeText={value => setEditor(prev => prev ? {...prev, cooldownText: value.replace(/[^\d]/g, '')} : prev)}
                  keyboardType="numeric" maxLength={5} placeholder="60" placeholderTextColor={chatColors.placeholder}
                  accessibilityLabel={t.triggerCooldown} style={[chatType.bodySm(), styles.primary, styles.input, styles.mono]}/>
              </View>
              <View style={styles.switchRow}>
                <Text style={[chatType.bodySm(zh), styles.secondary, styles.grow]}>{t.triggerRespectQuiet}</Text>
                <PillToggle testID="bot-settings-trigger-quiet-toggle" value={editor.respectQuietHours} label={t.triggerRespectQuiet}
                  onToggle={() => setEditor(prev => prev ? {...prev, respectQuietHours: !prev.respectQuietHours} : prev)}/>
              </View>
              <View style={styles.field}>
                <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.triggerInstruction}</Text>
                <TextInput testID="bot-settings-trigger-instruction" value={editor.instruction}
                  onChangeText={value => setEditor(prev => prev ? {...prev, instruction: value} : prev)}
                  maxLength={MAX_TRIGGER_INSTRUCTION} multiline placeholder={t.triggerInstructionPlaceholder}
                  placeholderTextColor={chatColors.placeholder} accessibilityLabel={t.triggerInstruction}
                  style={[chatType.bodySm(containsChinese(editor.instruction)), styles.primary, styles.input, styles.multiline]}/>
              </View>
              <View style={styles.editorActions}>
                <Pressable testID="bot-settings-trigger-cancel" accessibilityRole="button" onPress={() => setEditor(null)}
                  style={({pressed}) => [styles.smallButton, pressed && styles.pressed]}>
                  <Text style={[chatType.bodySmMedium(zh), styles.secondary]}>{t.cancel}</Text>
                </Pressable>
                <Pressable testID="bot-settings-trigger-save" accessibilityRole="button" onPress={commitTriggerEditor}
                  style={({pressed}) => [styles.smallButton, styles.saveActive, pressed && styles.pressed]}>
                  <Text style={[chatType.bodySmMedium(zh), {color: chatColors.pillText}]}>{t.triggerSaveRule}</Text>
                </Pressable>
              </View>
            </View>}
          </View>

          {/* GitHub repositories this phone watches for the Bot (GitHubPoller); same compact editor as the paths. */}
          <View style={styles.card} testID="bot-settings-github">
            <View style={styles.field}>
              <View style={styles.fieldHead}>
                <Text style={[chatType.bodySm(zh), styles.tertiary, styles.grow]}>
                  {draft.githubRepos.length > 0 ? `${t.githubRepos} · ${draft.githubRepos.length}` : t.githubRepos}
                </Text>
                {draft.githubRepos.length > 0 && <Pressable testID="bot-settings-github-clear" accessibilityRole="button"
                  onPress={() => { setNewRepo(''); patchDraft({githubRepos: []}); }} style={({pressed}) => [pressed && styles.pressed]}>
                  <Text style={[chatType.bodySm(zh), styles.tertiary]}>{t.clear}</Text>
                </Pressable>}
              </View>
              {draft.githubRepos.length > 0 && <View testID="bot-settings-github-list" style={styles.pathsList}>
                {draft.githubRepos.map((item, index) => <View key={item} testID={`bot-settings-github-row-${index}`}
                  style={[styles.pathRow, index > 0 && styles.pathRowBorder]}>
                  <View style={styles.pathMain}>
                    <Text numberOfLines={1} ellipsizeMode="middle" style={[chatType.bodySm(), styles.primary, styles.mono, styles.grow]}>{item}</Text>
                  </View>
                  <Pressable testID={`bot-settings-github-delete-${index}`} accessibilityRole="button"
                    accessibilityLabel={`${t.githubRepoRemove} ${item}`} onPress={() => removeRepo(index)}
                    style={({pressed}) => [styles.pathDelete, pressed && styles.pressed]}>
                    <Text style={[chatType.bodyMd(), styles.tertiary]}>×</Text>
                  </Pressable>
                </View>)}
              </View>}
              <View style={styles.pathAddRow}>
                <TextInput testID="bot-settings-github-input" value={newRepo}
                  onChangeText={value => { setProblem(''); setNewRepo(value); }}
                  maxLength={MAX_GITHUB_REPO} autoCapitalize="none" autoCorrect={false}
                  placeholder={t.githubRepoPlaceholder} placeholderTextColor={chatColors.placeholder}
                  accessibilityLabel={t.githubRepoInputLabel} returnKeyType="done" onSubmitEditing={addRepo}
                  style={[chatType.bodySm(), styles.primary, styles.input, styles.mono, styles.grow]}/>
                <Pressable testID="bot-settings-github-add" accessibilityRole="button"
                  disabled={!newRepo.trim()}
                  onPress={addRepo}
                  style={({pressed}) => [
                    styles.pathAddButton,
                    !newRepo.trim() && styles.disabled,
                    pressed && styles.pressed,
                  ]}>
                  <Text style={[chatType.bodySmMedium(zh), styles.primary]}>{`+ ${t.githubRepoAdd}`}</Text>
                </Pressable>
              </View>
              <Text testID="bot-settings-github-hint" style={[chatType.bodySm(zh), styles.placeholder]}>{t.githubReposHint}</Text>
            </View>
          </View>
        </View>

        {/* Group 5 · All Tasks (PR #82 dispatched work only) */}
        <View style={styles.section} testID="bot-settings-section-tasks">
          <View style={styles.sectionHead}>
            <Text style={[chatType.bodySmMedium(zh), styles.sectionLabel, styles.grow]}>{t.sectionTasks}</Text>
            <Text testID="bot-settings-tasks-count" style={[chatType.bodySm(zh), styles.tertiary]}>
              {t.allTasksCount.replace('{open}', String(openTasks)).replace('{count}', String(taskList.length))}
            </Text>
          </View>
          <View style={[styles.card, styles.tasksCard]}>
            {taskList.map(task => <AllTaskRow key={task.id} task={task} language={language} now={now} onPress={() => onOpenTask(task)}/>)}
            {!taskList.length && <Text testID="bot-settings-tasks-empty" style={[chatType.bodySm(zh), styles.tertiary, styles.emptyTasks]}>
              {t.noTasks}
            </Text>}
          </View>
        </View>

        {/* Group 6 · Documents & Artifacts */}
        <ArtifactInfoSection
          language={language}
          artifacts={artifacts}
          loadArtifacts={loadArtifacts}
          onOpenArtifact={onOpenArtifact}
          testIDPrefix="bot-settings-artifacts"
        />

      </ScrollView>
    </Animated.View>
  </View>;
}

function PillToggle({value, label, onToggle, testID}: {value: boolean; label: string; onToggle: () => void; testID: string}) {
  return <Pressable testID={testID} accessibilityRole="switch" accessibilityLabel={label} accessibilityState={{checked: value}}
    onPress={onToggle} style={[styles.toggleTrack, value && styles.toggleTrackOn]}>
    <View style={[styles.toggleThumb, value && styles.toggleThumbOn]}/>
  </Pressable>;
}

function Chip({label, selected, onPress, testID, badge}: {
  label: string; selected: boolean; onPress: () => void; testID: string; badge?: React.ReactNode;
}) {
  return <Pressable testID={testID} accessibilityRole="button" accessibilityState={{selected}} onPress={onPress}
    style={[styles.chip, selected && styles.chipSelected]}>
    {badge}
    <Text numberOfLines={1} style={[chatType.bodySm(containsChinese(label)), {color: selected ? chatColors.textPrimary : chatColors.textTertiary}]}>{label}</Text>
  </Pressable>;
}

const styles = themedStyles(() => StyleSheet.create({
  scrim: {backgroundColor: chatColors.scrim},
  runningDot: {position: 'absolute', right: -5, top: -5, transform: [{scale: 0.75}]},
  sheet: {position: 'absolute', left: 0, right: 0, bottom: 0, borderTopLeftRadius: 24, borderTopRightRadius: 24, overflow: 'hidden',
    backgroundColor: chatColors.popover, borderWidth: StyleSheet.hairlineWidth, borderBottomWidth: 0, borderColor: chatColors.hairline},
  grabberRow: {alignItems: 'center', paddingTop: 8, paddingBottom: 4},
  grabber: {width: 36, height: 4, borderRadius: 2, backgroundColor: chatColors.hairline},
  head: {flexDirection: 'row', alignItems: 'center', gap: 10, paddingHorizontal: chatMetrics.side + 4, paddingTop: 4, paddingBottom: 12,
    borderBottomWidth: StyleSheet.hairlineWidth, borderBottomColor: chatColors.hairline},
  saveButton: {height: 32, paddingHorizontal: 14, borderRadius: 16, alignItems: 'center', justifyContent: 'center'},
  saveActive: {backgroundColor: chatColors.pill},
  saveIdle: {backgroundColor: chatColors.fillControl},
  errorBanner: {paddingHorizontal: chatMetrics.side + 4, paddingVertical: 8, backgroundColor: chatColors.errorSurface,
    borderBottomWidth: StyleSheet.hairlineWidth, borderBottomColor: chatColors.hairline},
  body: {paddingHorizontal: chatMetrics.side, paddingTop: 16, gap: 20},
  section: {gap: 8},
  sectionHead: {flexDirection: 'row', alignItems: 'center', gap: 8, paddingHorizontal: 4},
  sectionLabel: {color: chatColors.textTertiary, paddingHorizontal: 4},
  card: {borderRadius: 16, padding: 14, gap: 14, backgroundColor: chatColors.surfaceRaised,
    borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  tasksCard: {padding: 6, gap: 2},
  field: {gap: 6},
  fieldHead: {flexDirection: 'row', alignItems: 'center', gap: 8},
  input: {minHeight: 40, paddingHorizontal: 12, paddingVertical: 8, borderRadius: 12, backgroundColor: chatColors.fillControl},
  pathsList: {borderRadius: 12, backgroundColor: chatColors.fillControl, overflow: 'hidden',
    borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  pathRow: {flexDirection: 'row', alignItems: 'center', gap: 8, paddingLeft: 12, paddingRight: 6, minHeight: 40},
  pathRowBorder: {borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: chatColors.hairline},
  pathMain: {flex: 1, minWidth: 0, flexDirection: 'row', alignItems: 'center', gap: 8},
  primaryBadge: {paddingHorizontal: 6, paddingVertical: 2, borderRadius: 6, backgroundColor: chatColors.surfaceRaised,
    borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  pathDelete: {width: 28, height: 28, borderRadius: 14, alignItems: 'center', justifyContent: 'center'},
  pathAddRow: {flexDirection: 'row', alignItems: 'center', gap: 8},
  pathAddButton: {height: 40, paddingHorizontal: 12, borderRadius: 12, alignItems: 'center', justifyContent: 'center',
    backgroundColor: chatColors.fillControl, borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  multiline: {minHeight: 68, maxHeight: 140, textAlignVertical: 'top'},
  mono: {fontFamily: 'TakuCode'},
  looks: {flexDirection: 'row', flexWrap: 'wrap', rowGap: 8},
  lookCell: {width: '25%', alignItems: 'center'},
  lookRing: {width: 48, height: 48, borderRadius: 16, alignItems: 'center', justifyContent: 'center', borderWidth: 1.5, borderColor: 'transparent'},
  lookChosen: {borderColor: chatColors.textTertiary, backgroundColor: chatColors.fillControl},
  chips: {flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  chip: {flexDirection: 'row', alignItems: 'center', gap: 6, height: 32, paddingHorizontal: 12, borderRadius: 16,
    borderWidth: 1, borderColor: chatColors.hairline},
  chipSelected: {backgroundColor: chatColors.fillControl, borderColor: chatColors.textTertiary},
  switchRow: {flexDirection: 'row', alignItems: 'center', gap: 12},
  divider: {height: StyleSheet.hairlineWidth, backgroundColor: chatColors.hairline},
  quietRow: {flexDirection: 'row', alignItems: 'center', gap: 8},
  quietInput: {flex: 1, textAlign: 'center'},
  toggleTrack: {width: 44, height: 26, borderRadius: 13, padding: 3, justifyContent: 'center', backgroundColor: chatColors.fillControl,
    borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  toggleTrackOn: {backgroundColor: chatColors.pill, borderColor: chatColors.pill},
  toggleThumb: {width: 20, height: 20, borderRadius: 10, backgroundColor: chatColors.textTertiary},
  toggleThumbOn: {alignSelf: 'flex-end', backgroundColor: chatColors.pillText},
  smallAction: {paddingHorizontal: 10, paddingVertical: 4, borderRadius: 12, backgroundColor: chatColors.fillControl},
  bufferedBadge: {paddingHorizontal: 10, paddingVertical: 6, borderRadius: 10, backgroundColor: chatColors.fillControl},
  triggerRow: {gap: 8, paddingVertical: 6},
  triggerRowBorder: {borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: chatColors.hairline, paddingTop: 12},
  triggerTop: {flexDirection: 'row', alignItems: 'center', gap: 10},
  sourceBadge: {flexDirection: 'row', alignItems: 'center', gap: 5, paddingHorizontal: 8, paddingVertical: 4, borderRadius: 8, backgroundColor: chatColors.fillControl},
  triggerActions: {flexDirection: 'row', justifyContent: 'flex-end', gap: 14},
  textAction: {paddingVertical: 2, paddingHorizontal: 4},
  editorBox: {gap: 12, paddingTop: 4},
  editorActions: {flexDirection: 'row', justifyContent: 'flex-end', gap: 8},
  smallButton: {height: 34, paddingHorizontal: 14, borderRadius: 17, alignItems: 'center', justifyContent: 'center'},
  emptyTasks: {paddingVertical: 18, textAlign: 'center'},
  pressed: {opacity: 0.7},
  disabled: {opacity: 0.4},
  primary: {color: chatColors.textPrimary},
  secondary: {color: chatColors.textSecondary},
  tertiary: {color: chatColors.textTertiary},
  placeholder: {color: chatColors.textPlaceholder},
  grow: {flex: 1, minWidth: 0},
}));
