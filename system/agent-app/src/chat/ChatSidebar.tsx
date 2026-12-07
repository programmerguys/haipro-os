/**
 * The chat sidebar ("Single Chat Flow" 0-0 1725:3008 while Taku works, 0-1 1725:2919 with a new
 * message): Settings and Close in the title row, Taku Bot (the main conversation) above Panels and
 * Plugins, then the Tasks with their own New task button, and a search field along the bottom.
 * It holds no chat state; the host passes the threads, the main conversation's state and the
 * actions, and slides it in and out.
 *
 * With computers connected the Tasks also list their delegated runs, newest first among this phone's own, under a
 * one-line legend that numbers each computer (`🖥① Mac mini`, `💻② Air`) and filters the list on a tap; each row
 * carries the same glyph and number (chat/TaskDevices). Without computers the list is exactly this phone's Tasks.
 */
import React, {useEffect, useMemo, useRef, useState} from 'react';
import {BackHandler, FlatList, Keyboard, Pressable, StyleSheet, Text, TextInput, View} from 'react-native';
import {EdgeBlur} from '../native/EdgeBlur';
import {GlassRim} from './ChatSurfaces';
import {ChromeIcon, type ChromeIconName} from './ChromeIcon';
import {RoundButton} from './ChatOverlays';
import {chatBlur, chatColors, chatMetrics, chatType, themedStyles} from './chatTheme';
import {chatText} from './chatText';
import {latestRequest, listTime, matchingChats, type TakuHomeThread} from './homeModel';
import {TakuBotAvatar, type TakuBotState} from './TakuBotAvatar';
import {AVATAR_BUBBLE_HEIGHT, AvatarLineCapsule} from './AvatarBubble';
import {takuFace, type AvatarMood} from './avatarExpression';
import {taskStatusLabel} from './TaskStrip';
import {partitionThreads} from '../model/singleChat';
import type {TaskBoard, TaskStatus} from '../model/taskStatus';
import {containsChinese} from '../theme';
import {
  effectiveFilter, filterTaskEntries, mergeTaskEntries, remoteMatches, toggleDeviceFilter, type Computer, type DeviceFilter, type TaskEntry,
} from '../model/computers';
import type {Delegation} from '../model/delegation';
import {ComputerLegend, RemoteTaskRow} from './TaskDevices';
import {DeviceIcon} from './TaskGlyphs';

type Language = 'en' | 'zh';

export type ChatSidebarActions = {
  openThread: (threadId: string) => void;
  openMainChat?: () => void;
  newChat: () => void;
  openSettings: () => void;
  openPanels: () => void;
  openPlugins: () => void;
  close: () => void;
  /** Opens a computer's delegated run (its taskId); absent where the host has no remote Task page. */
  openRemoteTask?: (taskId: string) => void;
};

/** The computers' delegated runs and their numbered roster, as the host last read them. */
export interface SidebarRemote {
  delegations: readonly Delegation[];
  roster: readonly Computer[];
}

/** The search field: 48 dp, 16 dp above the gesture bar (or the keyboard). */
const SEARCH_HEIGHT = 48;

export function ChatSidebar({language, threads, threadId, primaryThreadId = '', isMainChat = false, mainState = 'idle', mainMood, mainLine = '', taskStates, historyError = '', remote, insets, imeBottom, actions}: {
  language: Language; threads: readonly TakuHomeThread[]; threadId: string; primaryThreadId?: string; isMainChat?: boolean;
  /** What the main conversation is doing, shown by Taku Bot's badge. */
  mainState?: TakuBotState;
  /** TAKU's face as the title row shows it (takuFace), so both show the same one of the twelve. */
  mainMood?: AvatarMood | null;
  /** TAKU's first-person line as the title row's bubble says it, '' when it has none. */
  mainLine?: string;
  taskStates?: TaskBoard['states']; historyError?: string;
  /** Connected computers' runs; their absence (or a failed read) leaves the phone's own list as it was. */
  remote?: SidebarRemote;
  insets: {top: number; bottom: number}; imeBottom: number; actions: ChatSidebarActions;
}) {
  const t = chatText(language);
  const [searching, setSearching] = useState(false);
  const [query, setQuery] = useState('');
  const [height, setHeight] = useState(0);
  const field = useRef<React.ComponentRef<typeof TextInput>>(null);
  // Times are read when the sidebar opens; it is short-lived.
  const [now] = useState(() => Date.now());
  const leaveSearch = () => { setSearching(false); setQuery(''); field.current?.blur(); Keyboard.dismiss(); };
  useEffect(() => {
    if (!searching) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { leaveSearch(); return true; });
    return () => back.remove();
  }, [searching]);
  const singleChat = Boolean(actions.openMainChat);
  const listThreads = useMemo(() => singleChat ? partitionThreads(threads, primaryThreadId).taskThreads : threads, [singleChat, threads, primaryThreadId]);
  const chats = useMemo(() => matchingChats(listThreads, query), [listThreads, query]);
  const roster = useMemo(() => singleChat ? remote?.roster ?? [] : [], [singleChat, remote]);
  const runs = useMemo(() => singleChat && roster.length ? remote?.delegations ?? [] : [], [singleChat, roster, remote]);
  const [chosenFilter, setFilter] = useState<DeviceFilter>('all');
  const filter = effectiveFilter(chosenFilter, roster);
  const entries = useMemo(() => {
    if (searching) {
      return mergeTaskEntries(chats, runs.filter(run => remoteMatches(run, query)), roster, now);
    }
    return filterTaskEntries(mergeTaskEntries(listThreads, runs, roster, now), filter);
  }, [searching, chats, runs, query, roster, now, listThreads, filter]);
  const devices = roster.length > 0;
  const headerBottom = insets.top + chatMetrics.header;
  const top = searching ? insets.top + 16 : headerBottom;
  const fieldBottom = searching ? imeBottom + 16 : insets.bottom + 16;
  const bottomSpace = fieldBottom + SEARCH_HEIGHT;
  const empty = <Text style={[chatType.bodyMd(language === 'zh'), styles.tertiary, styles.empty]}>
    {historyError || (query.trim() ? t(singleChat ? 'noMatchingTasks' : 'noResults') : t(singleChat ? 'noTasks' : 'noChats'))}
  </Text>;
  const face = takuFace(mainState, mainMood);
  const botLabel = [t('openMainChat'), mainState === 'idle' ? '' : t(mainState === 'working' ? 'botWorking' : 'botMessage'), mainLine]
    .filter(Boolean).join(', ');
  const header = <View style={styles.listHeader}>
    {!searching && <>
      {actions.openMainChat && <Pressable testID="sidebar-main" accessibilityRole="button" accessibilityLabel={botLabel}
        accessibilityState={{selected: isMainChat}} onPress={actions.openMainChat} style={({pressed}) => [styles.bot, pressed && styles.pressedOpacity]}>
        <TakuBotAvatar state={mainState} expression={face.expression}/>
        {/* Taku's line takes the name's place while it speaks, in a slot of the capsule's height, so the
            list below never jumps as the line comes and goes. */}
        <View style={styles.botCaption}>
          {mainLine ? <AvatarLineCapsule text={mainLine} testID="sidebar-main-line"/>
            : <Text numberOfLines={1} style={[chatType.bodyLg(language === 'zh'), styles.primary]}>{t('takuBot')}</Text>}
        </View>
      </Pressable>}
      <View>
        <NavRow icon="panels" label={t('panels')} testID="sidebar-panels" onPress={actions.openPanels}/>
        <NavRow icon="plugins" label={t('attachPlugins')} testID="sidebar-plugins" onPress={actions.openPlugins}/>
      </View>
    </>}
    <View style={styles.sectionHead}>
      <Text accessibilityRole="header" numberOfLines={1} style={[chatType.bodyMd(language === 'zh'), styles.tertiary]}>{t(singleChat ? 'tasks' : 'recents')}</Text>
      {!searching && <Pressable testID="sidebar-new-chat" accessibilityRole="button" accessibilityLabel={t(singleChat ? 'newTask' : 'newChat')}
        onPress={actions.newChat} hitSlop={15} style={({pressed}) => pressed && styles.pressedOpacity}>
        <ChromeIcon name="newTask" size={18}/>
      </Pressable>}
    </View>
    {devices && !searching && <View style={styles.legendRow}>
      <ComputerLegend roster={roster} filter={filter} onFilter={next => setFilter(toggleDeviceFilter(filter, next))} language={language}/>
    </View>}
  </View>;
  return <View style={styles.root} onLayout={event => setHeight(event.nativeEvent.layout.height)}>
    {/* The list blurs and fades progressively under the title row and the search field. */}
    <EdgeBlur style={StyleSheet.absoluteFill} topSharp={top + 8} topFull={0}
      bottomSharp={height > 0 ? height - bottomSpace - 24 : -1} bottomFull={height} sigma={chatBlur.edgeSigma} fade>
      <FlatList<TaskEntry<TakuHomeThread>> testID={searching ? 'sidebar-search-results' : 'chat-sidebar'} data={entries} keyExtractor={entry => entry.id}
        removeClippedSubviews={false} keyboardShouldPersistTaps="handled" keyboardDismissMode="on-drag" extraData={taskStates}
        // Android flashes a scrollbar when the list appears; at the sidebar's edge the top blur would
        // smear it across the chat as it slides in (a light band, then a fading line at the right edge).
        showsVerticalScrollIndicator={false}
        contentContainerStyle={[styles.list, {paddingTop: top, paddingBottom: bottomSpace + 24}]}
        ListHeaderComponent={header}
        ListEmptyComponent={empty}
        renderItem={({item}) => item.kind === 'remote'
          ? <RemoteTaskRow delegation={item.delegation} computer={item.computer} language={language} now={now}
            onPress={() => actions.openRemoteTask?.(item.delegation.taskId)}/>
          : <TaskRow thread={item.thread} language={language} current={item.id === threadId} now={now} onThisPhone={devices}
            status={taskStates?.[item.id]?.status} onPress={() => actions.openThread(item.id)}/>}/>
    </EdgeBlur>
    {!searching && <View style={[styles.header, {paddingTop: insets.top, height: headerBottom}]} pointerEvents="box-none">
      <RoundButton icon="sidebarSettings" iconSize={18} label={t('settings')} testID="sidebar-settings" onPress={actions.openSettings}/>
      <RoundButton icon="chevronRight" iconSize={18} label={t('closeSidebar')} testID="sidebar-close" onPress={actions.close}/>
    </View>}
    <View style={[styles.searchBar, {bottom: fieldBottom}]}>
      <View style={styles.searchField}>
        <GlassRim radius={SEARCH_HEIGHT / 2}/>
        <View style={styles.searchGlyph}><ChromeIcon name="searchField" size={18}/></View>
        <TextInput ref={field} testID="sidebar-search-input" value={query} onChangeText={setQuery} onFocus={() => setSearching(true)}
          placeholder={t('searchPlaceholder')} placeholderTextColor={chatColors.placeholder}
          accessibilityLabel={t(singleChat ? 'searchTasks' : 'searchChats')} returnKeyType="search"
          style={[chatType.bodyLg(containsChinese(query)), styles.primary, styles.searchInput]}/>
      </View>
      {searching && <RoundButton icon="close" label={t('closeSearch')} size={SEARCH_HEIGHT} testID="sidebar-search-close" onPress={leaveSearch}/>}
    </View>
  </View>;
}

/** 0-0 entry rows: 48 dp, 24 dp icon, Body/lg. */
function NavRow({icon, label, onPress, testID}: {icon: ChromeIconName; label: string; onPress: () => void; testID: string}) {
  return <Pressable testID={testID} accessibilityRole="button" onPress={onPress}
    style={({pressed}) => [styles.navRow, pressed && styles.pressed]}>
    <ChromeIcon name={icon}/>
    <Text numberOfLines={1} style={[chatType.bodyLg(containsChinese(label)), styles.primary]}>{label}</Text>
  </Pressable>;
}

/**
 * 0-0 / 0-1 Task rows: the title (generated from the first request) with its time, then the
 * user's latest message, with an orange dot while a reply is unread. A Task that needs the user
 * or is at work shows that status in place of the time.
 */
function TaskRow({thread, language, current, now, status, onThisPhone = false, onPress}: {thread: TakuHomeThread; language: Language; current: boolean; now: number; status?: TaskStatus;
  /** Computers are listed too, so this phone's Task carries a light phone glyph to tell it apart. */
  onThisPhone?: boolean; onPress: () => void}) {
  const t = chatText(language);
  const title = thread.title || thread.preview || t('newTask');
  const request = latestRequest(thread);
  const badge = status === 'needsYou' || status === 'inProgress' ? taskStatusLabel(status, language) : null;
  const time = badge ? '' : listTime(thread.activityAt || thread.updatedAt, now, language);
  const unread = !!thread.unread && !current;
  const label = [title, badge?.text ?? time, request !== title ? request : '', unread ? t('unread') : ''].filter(Boolean).join(', ');
  return <Pressable accessibilityRole="button" accessibilityState={{selected: current}} accessibilityLabel={label} onPress={onPress}
    style={({pressed}) => [styles.task, current && styles.current, pressed && styles.pressed]}>
    <View style={[styles.taskLine, onThisPhone && styles.taskLineDevice]}>
      {onThisPhone && <View testID={`local-badge-${thread.id}`}><DeviceIcon kind="phone" size={15} color={chatColors.textPlaceholder}/></View>}
      <Text numberOfLines={1} style={[chatType.bodyLg(containsChinese(title)), styles.primary, styles.grow]}>{title}</Text>
      {badge ? <Text numberOfLines={1} style={[chatType.bodySm(language === 'zh'), {color: badge.color}]}>{badge.text}</Text>
        : !!time && <Text numberOfLines={1} style={[chatType.bodySm(language === 'zh'), styles.time]}>{time}</Text>}
    </View>
    {(!!request && request !== title || unread) && <View style={styles.requestLine}>
      <Text numberOfLines={1} style={[chatType.bodyMd(containsChinese(request)), styles.tertiary, styles.grow]}>{request !== title ? request : ''}</Text>
      {unread && <View testID={`unread-${thread.id}`}><ChromeIcon name="unreadDot" size={8}/></View>}
    </View>}
  </Pressable>;
}

const styles = themedStyles(() => StyleSheet.create({
  root: {flex: 1},
  // 16 dp sides; rows keep their own 8 dp inset (0-0 col 1725:3063).
  list: {paddingHorizontal: chatMetrics.side, gap: 8},
  listHeader: {gap: 24, paddingBottom: 0},
  bot: {alignSelf: 'center', alignItems: 'center', gap: 8, maxWidth: '100%'},
  botCaption: {height: AVATAR_BUBBLE_HEIGHT, maxWidth: '100%', alignItems: 'center', justifyContent: 'center'},
  navRow: {flexDirection: 'row', alignItems: 'center', gap: 8, height: 48, paddingHorizontal: 8, borderRadius: 8},
  sectionHead: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', paddingHorizontal: 8, minHeight: 20},
  task: {paddingHorizontal: 8, paddingVertical: 12, borderRadius: 8, gap: 4},
  taskLine: {flexDirection: 'row', alignItems: 'center', gap: 12},
  taskLineDevice: {gap: 8},
  legendRow: {marginTop: -12},
  requestLine: {flexDirection: 'row', alignItems: 'center', gap: 16},
  time: {color: chatColors.placeholder},
  current: {backgroundColor: chatColors.selection},
  empty: {paddingHorizontal: 8, paddingVertical: 8},
  header: {position: 'absolute', left: 0, right: 0, top: 0, flexDirection: 'row', alignItems: 'center',
    justifyContent: 'space-between', paddingHorizontal: chatMetrics.side},
  searchBar: {position: 'absolute', left: chatMetrics.side + 8, right: chatMetrics.side + 8, flexDirection: 'row', alignItems: 'center', gap: 12},
  searchField: {flex: 1, height: SEARCH_HEIGHT, flexDirection: 'row', alignItems: 'center', gap: 4, paddingHorizontal: 12, paddingVertical: 8,
    borderRadius: SEARCH_HEIGHT / 2, backgroundColor: chatColors.glass},
  searchGlyph: {width: 32, height: 32, alignItems: 'center', justifyContent: 'center'},
  searchInput: {flex: 1, paddingVertical: 0},
  pressed: {backgroundColor: chatColors.fillControl},
  pressedOpacity: {opacity: 0.7},
  primary: {color: chatColors.textPrimary},
  tertiary: {color: chatColors.textTertiary},
  grow: {flex: 1},
}));
