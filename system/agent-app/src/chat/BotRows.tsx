/**
 * The Bots in the original sidebar (chat/ChatSidebar). Each gateway project is one Bot, talked to one on one in its own
 * conversation; there are no group chats between Bots, and nothing here offers one.
 *
 * - BotRow: the Bot's face (chat/BotAvatar) at the left, then the Tasks' row frame: its name (with a small pin when
 *   pinned), a dot while its work runs (or when it was last active), and one quiet line of its latest news or, before
 *   any, who it is.
 * - SwipeableBotRow: a BotRow that slides left to show two quiet buttons, Pin / Unpin and Archive (rules and the
 *   one-open-row state in chat/botSwipe). It takes a horizontal drag for itself and never hands it back mid-way, so
 *   neither the list's scroll nor anything around the sidebar can take the gesture over; a vertical drag stays the
 *   list's, and a tap still opens the Bot.
 * - NewBotForm (the `+`): a name, one of the eight faces and a sentence on who it is (the project's `systemPrompt`) up
 *   front; a default computer and working folder folded away below, for a Bot that works in a repository.
 */
import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {Animated, PanResponder, Pressable, StyleSheet, Text, TextInput, View} from 'react-native';
import Svg, {Path} from 'react-native-svg';
import {chatColors, chatMetrics, chatType, themedStyles} from './chatTheme';
import {listTime, type TakuHomeThread} from './homeModel';
import {BOT_LOOKS, BotAvatar, type BotAccessory} from './BotAvatar';
import {botRowPresentation} from './botRowState';
import {isRowSwipe, settleSwipe, SWIPE_ACTION_GAP, SWIPE_ACTION_WIDTH, SWIPE_OPEN_WIDTH, swipeOffset} from './botSwipe';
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
export function BotRow({project, thread, taskState, liveMood, language, now, current, onPress, accessibilityActions, onAccessibilityAction}: {
  project: ProjectSummary; thread?: TakuHomeThread; taskState?: TaskState; liveMood?: AvatarMood | null;
  language: Language; now: number; current: boolean; onPress: () => void;
  /** The swipe's actions, offered to screen readers as the row's own (they cannot swipe it). */
  accessibilityActions?: readonly {name: string; label: string}[];
  onAccessibilityAction?: (name: string) => void;
}) {
  const t = projectsTextFor(language);
  const presentation = botRowPresentation({project, thread, taskState, liveMood, language});
  // The time is the Bot's real last activity (botActivityAt), the same moment the list is ordered by.
  const end: RowEnd | null = !presentation.working && presentation.timestampMs
    ? {kind: 'time', text: listTime(presentation.timestampMs, now, language)}
    : null;
  const metaColor = presentation.subtitleTone === 'active'
    ? chatColors.statusProgress
    : presentation.subtitleTone === 'empty'
      ? chatColors.textPlaceholder
      : undefined;
  const endText = end?.kind === 'time' ? end.text : '';
  const pin = project.pinned
    ? <View testID={`bot-pinned-${project.id}`} style={styles.pinMark}><PinGlyph size={12} color={chatColors.textPlaceholder} filled/></View>
    : undefined;
  return <TaskRowFrame testID={`bot-${project.id}`} title={project.name} end={end} meta={presentation.subtitle} metaColor={metaColor}
    current={current} leading={<BotAvatar icon={project.icon} size={40} mood={presentation.mood}/>} accessory={pin}
    label={[project.name, project.pinned ? t.pinned : '', endText, presentation.subtitle].filter(Boolean).join(', ')} onPress={onPress}
    accessibilityActions={accessibilityActions} onAccessibilityAction={onAccessibilityAction}/>;
}

/** A pushpin, leaning as pins do: filled for the row's quiet mark, outlined (or struck through) on the swipe buttons. */
export function PinGlyph({size, color, filled = false, struck = false}: {size: number; color: string; filled?: boolean; struck?: boolean}) {
  return <Svg width={size} height={size} viewBox="0 0 24 24" accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
    <Path d="M9 3.6h6l-.9 5.1 2.9 3.2v1.3H7v-1.3l2.9-3.2L9 3.6Z" fill={filled ? color : 'none'} stroke={color}
      strokeWidth={filled ? 1.2 : 1.7} strokeLinejoin="round" rotation={40} origin="12, 12"/>
    <Path d="M12 13.2v7.2" stroke={color} strokeWidth={filled ? 1.8 : 1.7} strokeLinecap="round" rotation={40} origin="12, 12"/>
    {struck && <Path d="M4.5 4.5l15 15" stroke={color} strokeWidth={1.7} strokeLinecap="round"/>}
  </Svg>;
}

/** An archive box: lid, body and its label slot. */
export function ArchiveGlyph({size, color}: {size: number; color: string}) {
  return <Svg width={size} height={size} viewBox="0 0 24 24" accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
    <Path d="M4 4.8h16a.8.8 0 0 1 .8.8v2.2a.8.8 0 0 1-.8.8H4a.8.8 0 0 1-.8-.8V5.6a.8.8 0 0 1 .8-.8Z" fill="none" stroke={color} strokeWidth={1.7}
      strokeLinejoin="round"/>
    <Path d="M5 8.6v9.4a1.6 1.6 0 0 0 1.6 1.6h10.8a1.6 1.6 0 0 0 1.6-1.6V8.6" fill="none" stroke={color} strokeWidth={1.7} strokeLinejoin="round"/>
    <Path d="M10 12.2h4" stroke={color} strokeWidth={1.7} strokeLinecap="round"/>
  </Svg>;
}

/**
 * A Bot row that slides left to show Pin / Unpin and Archive. [open] is the list's word (chat/botSwipe's one open row);
 * the row reports a drag's start and where it settled, and follows [open] whenever it changes from outside (another row
 * opened, the list scrolled, a tap elsewhere). While the finger is down the drag is the row's alone: it refuses to hand
 * the touch over and blocks the native list from intercepting it.
 */
export function SwipeableBotRow({open, onSwipeBegin, onSwipeSettle, onTogglePin, onArchive, ...row}: React.ComponentProps<typeof BotRow> & {
  open: boolean; onSwipeBegin: () => void; onSwipeSettle: (open: boolean) => void; onTogglePin: () => void; onArchive: () => void;
}) {
  const t = projectsTextFor(row.language), zh = row.language === 'zh';
  const pinned = row.project.pinned;
  const [offset] = useState(() => new Animated.Value(0));
  const position = useRef(0), base = useRef(0), dragging = useRef(false);
  // Gesture callbacks outlive renders; they read the latest props from this box.
  const latest = useRef({open, onSwipeBegin, onSwipeSettle});
  useEffect(() => { latest.current = {open, onSwipeBegin, onSwipeSettle}; });
  useEffect(() => {
    const id = offset.addListener(({value}) => { position.current = value; });
    return () => offset.removeListener(id);
  }, [offset]);
  // The finger drives the offset with setValue on the JS thread, so the settle runs on the JS driver too: one driver,
  // one truth. A native-driven spring leaves the JS value at the last finger position until its end event arrives, and
  // the sidebar re-renders constantly (the clock, Task states), so a row could commit that stale offset and stay half
  // open (the same stranding chat/MessageTimeSeparator's time reveal had). It ends at its target exactly.
  const settleTo = useCallback((toOpen: boolean) => {
    const toValue = toOpen ? -SWIPE_OPEN_WIDTH : 0;
    Animated.spring(offset, {toValue, useNativeDriver: false, speed: 22, bounciness: 0}).start(({finished}) => {
      if (finished) offset.setValue(toValue);
    });
  }, [offset]);
  // Closed or opened from outside: follow, unless a finger is moving it right now.
  useEffect(() => { if (!dragging.current) settleTo(open); }, [open, settleTo]);
  const endDrag = useCallback((dx: number, vx: number) => {
    dragging.current = false;
    const toOpen = settleSwipe(swipeOffset(base.current, dx), vx);
    settleTo(toOpen);
    latest.current.onSwipeSettle(toOpen);
  }, [settleTo]);
  // The responder's callbacks read the refs only while a gesture runs, never during render.
  // eslint-disable-next-line react-hooks/refs
  const responder = useMemo(() => PanResponder.create({
    onMoveShouldSetPanResponder: (_event, gesture) => isRowSwipe(gesture.dx, gesture.dy, latest.current.open),
    onPanResponderGrant: () => {
      dragging.current = true;
      base.current = position.current;
      offset.stopAnimation();
      latest.current.onSwipeBegin();
    },
    onPanResponderMove: (_event, gesture) => offset.setValue(swipeOffset(base.current, gesture.dx)),
    // Once sideways, the drag finishes as the row's: the list (or a drawer gesture) never takes it back mid-way.
    onPanResponderTerminationRequest: () => false,
    onShouldBlockNativeResponder: () => true,
    onPanResponderRelease: (_event, gesture) => endDrag(gesture.dx, gesture.vx),
    onPanResponderTerminate: (_event, gesture) => endDrag(gesture.dx, gesture.vx),
  }), [offset, endDrag]);
  const actions = useMemo(() => [
    {name: 'togglePin', label: pinned ? t.unpin : t.pin},
    {name: 'archive', label: t.archive},
  ], [pinned, t]);
  const act = (name: string) => { if (name === 'togglePin') onTogglePin(); else if (name === 'archive') onArchive(); };
  // Built once per row: new animated nodes on every render would re-attach to the value mid-slide.
  const reveal = useMemo(() => offset.interpolate({inputRange: [-SWIPE_OPEN_WIDTH, -12, 0], outputRange: [1, 0.35, 0], extrapolate: 'clamp'}), [offset]);
  const trail = useMemo(() => Animated.add(offset, SWIPE_OPEN_WIDTH), [offset]);
  return <View testID={`bot-swipe-${row.project.id}`} style={styles.swipeClip} {...responder.panHandlers}>
    <Animated.View style={{transform: [{translateX: offset}]}}>
      <BotRow {...row} accessibilityActions={actions} onAccessibilityAction={act}/>
    </Animated.View>
    {/* The buttons trail the row in from its right edge, so nothing ever sits under the row's text. */}
    <Animated.View testID={`bot-actions-${row.project.id}`} pointerEvents={open ? 'box-none' : 'none'}
      accessibilityElementsHidden={!open} importantForAccessibility={open ? 'auto' : 'no-hide-descendants'}
      style={[styles.swipeActions, {opacity: reveal, transform: [{translateX: trail}]}]}>
      <SwipeAction testID={`bot-action-pin-${row.project.id}`} label={pinned ? t.unpin : t.pin} zh={zh} onPress={onTogglePin}
        icon={<PinGlyph size={18} color={chatColors.textPrimary} struck={pinned}/>} color={chatColors.textPrimary}/>
      <SwipeAction testID={`bot-action-archive-${row.project.id}`} label={t.archive} zh={zh} onPress={onArchive}
        icon={<ArchiveGlyph size={18} color={chatColors.textSecondary}/>} color={chatColors.textSecondary}/>
    </Animated.View>
  </View>;
}

function SwipeAction({label, icon, color, zh, onPress, testID}: {
  label: string; icon: React.ReactNode; color: string; zh: boolean; onPress: () => void; testID: string;
}) {
  return <Pressable testID={testID} accessibilityRole="button" accessibilityLabel={label} onPress={onPress}
    style={({pressed}) => [styles.swipeAction, pressed && styles.swipeActionPressed]}>
    {icon}
    <Text numberOfLines={1} style={[chatType.bodySm(zh), {color}]}>{label}</Text>
  </Pressable>;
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
  pinMark: {marginLeft: 4, justifyContent: 'center'},
  // The row keeps its own 8 dp corner; the clip hides the buttons waiting past its right edge.
  swipeClip: {overflow: 'hidden', borderRadius: 8},
  swipeActions: {position: 'absolute', top: 0, bottom: 0, right: 0, width: SWIPE_OPEN_WIDTH, flexDirection: 'row', alignItems: 'stretch',
    paddingVertical: 6, paddingLeft: SWIPE_ACTION_GAP, gap: SWIPE_ACTION_GAP},
  swipeAction: {width: SWIPE_ACTION_WIDTH, borderRadius: 14, alignItems: 'center', justifyContent: 'center', gap: 4,
    backgroundColor: chatColors.fillControl, borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  swipeActionPressed: {opacity: 0.6},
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
