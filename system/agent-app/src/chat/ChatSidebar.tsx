/**
 * The chat sidebar ("Single Chat Flow" 0-0 1725:3008 while Taku works, 0-1 1725:2919 with a new
 * message): Settings and Close in the title row, Taku Bot (the main conversation) above Panels and
 * Plugins, then the Tasks with their own New task button, and a search field along the bottom.
 * It holds no chat state; the host passes the threads, the main conversation's state and the
 * actions, and slides it in and out.
 *
 * With computers connected the Tasks also list their delegated runs and the conversations imported from them, newest
 * first among this phone's own; a computer's row carries a small glyph and number (`🖥①`), an imported one not yet
 * taken over a small mark of its tool (chat/TaskDevices). There is no legend row: the filter button left of New task
 * opens a light panel that names each device and filters by device and origin or changes the order
 * (chat/TaskFilterMenu). Without computers the list is exactly this phone's Tasks.
 *
 * With `projects` (the v2.0 workspace, the chat screen's sidebar) everything above stays where it is: the title row,
 * Taku Bot, Panels and Plugins, and the search along the bottom. Only the list changes: the Tasks become the Bots
 * (chat/BotRows: each gateway project is one Bot, with its own face, memory and one-on-one conversation; Bots never
 * share a group chat) with a `+` that opens the new-Bot form, and the search finds Bots. A conversation's own Tasks
 * then live in the strip under its title row (chat/TopTaskStrip).
 *
 * The Bots list has one order, with no sort control: pinned Bots first, then each group by its real last activity
 * (model/projects compareProjects over chat/botRowState botActivityAt, the same moment each row's time shows). With
 * `togglePinProject` and `archiveProject` a Bot row slides left to show Pin / Unpin and Archive (chat/BotRows
 * SwipeableBotRow); at most one row is open (chat/botSwipe), and it closes when another row is swiped, the list scrolls,
 * anything in the sidebar is tapped (a tap then only closes it), or Back is pressed.
 */
import React, {useCallback, useEffect, useMemo, useReducer, useRef, useState} from 'react';
import {Alert, BackHandler, FlatList, Keyboard, Platform, Pressable, StyleSheet, Text, TextInput, View} from 'react-native';
import {EdgeBlur} from '../native/EdgeBlur';
import {orderLinkedProjects, type LiveOrderReceipt} from '../model/liveThreadOrder';
import {DirectoryRow, useDirectoryGesture} from './LiveDirectory';
import {useMotionAllowed} from './useMotionAllowed';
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
import {remoteMatches, type Computer} from '../model/computers';
import type {Delegation} from '../model/delegation';
import {pendingSessions, sessionMatches, type ExternalSession} from '../model/externalSessions';
import {
  DEFAULT_VIEW, effectiveView, extendRoster, filterEntries, mergeAllEntries, sortEntries, type GroupRow, type TaskListRow, type TaskListView,
} from '../model/taskListView';
import {taskListTextFor} from '../i18n/taskList';
import {ExternalSessionRow, RemoteTaskRow, TaskRowFrame, type RowEnd} from './TaskDevices';
import {FilterButton, TaskFilterPanel} from './TaskFilterMenu';
import {DeviceBadge} from './TaskGlyphs';
import {BotRow, NewBotForm, SwipeableBotRow} from './BotRows';
import {botActivityAt} from './botRowState';
import {rowTapAction, SWIPE_IDLE, swipeReducer} from './botSwipe';
import {projectsTextFor} from '../i18n/projects';
import {sortProjects, type ProjectDraft, type ProjectSummary} from '../model/projects';

type Language = 'en' | 'zh';

export type ChatSidebarActions = {
  /** A Task row and New task (the Task list); a sidebar with projects lists none. */
  openThread?: (threadId: string) => void;
  openMainChat?: () => void;
  newChat?: () => void;
  /** A Bot row, and a Bot just made with `+` (the Bots list); each opens that Bot's own one-on-one conversation. */
  openProject?: (project: ProjectSummary) => void;
  /** Resolves once the Bot's project exists (on the system, or on this phone); rejects when it was refused. */
  createProject?: (draft: ProjectDraft) => Promise<ProjectSummary>;
  /** A Bot row's swipe: pins or unpins it (the list reorders at once). With archiveProject, the rows slide. */
  togglePinProject?: (project: ProjectSummary) => void;
  /** A Bot row's swipe, once confirmed: archives it (it leaves the list; its conversation stays). */
  archiveProject?: (project: ProjectSummary) => void;
  openSettings: () => void;
  openPlugins: () => void;
  openScreens: () => void;
  openConnect?: () => void;
  close: () => void;
  /** Opens a computer's delegated run (its taskId); absent where the host has no remote Task page. */
  openRemoteTask?: (taskId: string) => void;
  /** Opens a conversation imported from a computer; absent where the host has no page for one. */
  openImported?: (session: ExternalSession) => void;
};

/** The computers' delegated runs and their numbered roster, as the host last read them. */
export interface SidebarRemote {
  delegations: readonly Delegation[];
  roster: readonly Computer[];
}

/** Conversations imported from the computers, and those this phone has taken over since they were read. */
export interface SidebarImported {
  sessions: readonly ExternalSession[];
  adoptedHere?: ReadonlyMap<string, string>;
}

/** The Bots (the gateway's projects) that take the Tasks' place, as the host last read them. */
export interface SidebarProjects {
  list: readonly ProjectSummary[];
  /** False on a system without projects: the Bots are this phone's own, said in one quiet line. */
  supported?: boolean;
  /** Connected computers, offered as a new Bot's default. */
  computers?: readonly Computer[];
  /** The Bot whose conversation is on screen, '' for none. */
  currentProjectId?: string;
  /** The live mood of the currently open Bot conversation, if any. */
  currentBotMood?: AvatarMood | null;
  /** Opens with the new-Bot form showing (the gallery). */
  initialCreate?: boolean;
}

type SidebarRow = TaskListRow<TakuHomeThread> | {kind: 'project'; id: string; project: ProjectSummary};

const projectMatches = (project: ProjectSummary, query: string, thread?: TakuHomeThread) => {
  const needle = query.trim().toLowerCase();
  return !needle || [
    project.name, project.lastMessagePreview ?? '', project.latestSummary ?? '', project.systemPrompt ?? '',
    thread?.lastReplyText ?? '', thread?.lastUserText ?? '', thread?.preview ?? '',
  ].some(text => text.toLowerCase().includes(needle));
};

/** The search field: 48 dp, 16 dp above the gesture bar (or the keyboard). */
const SEARCH_HEIGHT = 48;

export function ChatSidebar({language, threads, liveOrder, threadId, primaryThreadId = '', isMainChat = false, mainState = 'idle', mainMood, mainLine = '', taskStates, historyError = '', remote, imported, projects, initialView = DEFAULT_VIEW, initialFilterOpen = false, now: fixedNow, insets, imeBottom, actions}: {
  liveOrder?: LiveOrderReceipt;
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
  /** Imported conversations; their absence (an older system) leaves the list as it was. */
  imported?: SidebarImported;
  /** The Bots in the Tasks' place (with actions.openProject and createProject); absent, the list is the Tasks. */
  projects?: SidebarProjects;
  /** A fixed clock (the gallery); absent, read when the sidebar opens. */
  now?: number;
  /** How the Task list first shows, and whether its filter panel starts open (the gallery's shots). */
  initialView?: TaskListView; initialFilterOpen?: boolean;
  insets: {top: number; bottom: number}; imeBottom: number; actions: ChatSidebarActions;
}) {
  const t = chatText(language);
  const [searching, setSearching] = useState(false);
  const [query, setQuery] = useState('');
  const [height, setHeight] = useState(0);
  const field = useRef<React.ComponentRef<typeof TextInput>>(null);
  // Times are read when the sidebar opens; it is short-lived.
  const [now] = useState(() => fixedNow ?? Date.now());
  const projectMode = Boolean(projects && actions.openProject && actions.createProject);
  const pt = projectsTextFor(language);
  const [creating, setCreating] = useState(projectMode && !!projects?.initialCreate);
  const leaveSearch = () => { setSearching(false); setQuery(''); field.current?.blur(); Keyboard.dismiss(); };
  useEffect(() => {
    if (!searching) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { leaveSearch(); return true; });
    return () => back.remove();
  }, [searching]);
  useEffect(() => {
    // Android's back puts the new-Bot form away before it closes the sidebar.
    if (!creating) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { setCreating(false); return true; });
    return () => back.remove();
  }, [creating]);
  const singleChat = Boolean(actions.openMainChat) && !projectMode;
  const threadsById = useMemo(() => new Map(threads.map(thread => [thread.id, thread])), [threads]);
  const listThreads = useMemo(() => singleChat ? partitionThreads(threads, primaryThreadId).taskThreads : threads, [singleChat, threads, primaryThreadId]);
  const chats = useMemo(() => matchingChats(listThreads, query), [listThreads, query]);
  const externals = useMemo(() => singleChat && imported ? pendingSessions(imported.sessions, remote?.delegations ?? [], imported.adoptedHere) : [],
    [singleChat, imported, remote]);
  const roster = useMemo(() => singleChat ? extendRoster(remote?.roster ?? [], externals) : [], [singleChat, remote, externals]);
  const runs = useMemo(() => singleChat && roster.length ? remote?.delegations ?? [] : [], [singleChat, roster, remote]);
  const [chosenView, setView] = useState<TaskListView>(initialView);
  const [filterOpen, setFilterOpen] = useState(initialFilterOpen);
  const [panelTop, setPanelTop] = useState(0);
  const hasImported = externals.some(session => !session.adopted);
  const view = effectiveView(chosenView, roster, hasImported);
  const localActive = useCallback((id: string) => {
    const status = taskStates?.[id]?.status;
    return status === 'inProgress' || status === 'needsYou';
  }, [taskStates]);
  const threadOf = useCallback((project: ProjectSummary) => project.conversationId ? threadsById.get(project.conversationId) : undefined, [threadsById]);
  const entries = useMemo<SidebarRow[]>(() => {
    if (projectMode) {
      // Pinned first, then the most recently active (the phone's live view of a conversation counts too).
      const normal = sortProjects(projects?.list ?? [], project => botActivityAt(project, threadOf(project)));
      const ordered = orderLinkedProjects(normal, threads, liveOrder, primaryThreadId);
      return ordered.filter(project => !searching || projectMatches(project, query, threadOf(project)))
        .map(project => ({kind: 'project', id: project.id, project}));
    }
    if (searching) {
      return mergeAllEntries(chats, runs.filter(run => remoteMatches(run, query)), externals.filter(session => sessionMatches(session, query)), roster, now);
    }
    return sortEntries(filterEntries(mergeAllEntries(listThreads, runs, externals, roster, now), view), view.sort, roster, localActive);
  }, [projectMode, projects, threads, liveOrder, primaryThreadId, searching, threadOf, chats, runs, externals, query, roster, now, listThreads, view, localActive]);
  // The Bot rows' swipe: one open row at most, forgotten when its Bot leaves the list.
  const swipeable = projectMode && Boolean(actions.togglePinProject && actions.archiveProject);
  const [swipe, dispatchSwipe] = useReducer(swipeReducer, SWIPE_IDLE);
  const {shown, onScrollBeginDrag, ...gesture} = useDirectoryGesture(entries,
    swipe.draggingId !== null || swipe.openId !== null);
  const motion = useMotionAllowed();
  const entryIds = useMemo(() => entries.map(entry => entry.id), [entries]);
  useEffect(() => { dispatchSwipe({type: 'prune', ids: entryIds}); }, [entryIds]);
  useEffect(() => {
    // Android's back (the key, or an edge swipe that began on a row) closes the open row before anything else.
    if (swipe.openId === null) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { dispatchSwipe({type: 'close'}); return true; });
    return () => back.remove();
  }, [swipe.openId]);
  // The rows read both the Tasks' states and the swipe; either changing re-renders them.
  const listExtra = useMemo(() => ({taskStates, swipe}), [taskStates, swipe]);
  const closeSwipe = useCallback(() => { if (swipe.openId !== null) dispatchSwipe({type: 'close'}); }, [swipe.openId]);
  const confirmArchive = useCallback((project: ProjectSummary) => {
    Alert.alert(pt.archiveTitle, pt.archiveBody, [
      {text: pt.cancel, style: 'cancel'},
      {text: pt.archive, style: 'destructive', onPress: () => { dispatchSwipe({type: 'close'}); actions.archiveProject?.(project); }},
    ]);
  }, [actions, pt]);
  const sectionHead = useRef<React.ComponentRef<typeof View>>(null);
  const rootView = useRef<React.ComponentRef<typeof View>>(null);
  const toggleFilter = () => setFilterOpen(open => !open);
  // The panel hangs just under the Tasks heading, wherever the list has scrolled it to (measured once it opens).
  useEffect(() => {
    if (!filterOpen) return;
    const frame = requestAnimationFrame(() => sectionHead.current?.measureInWindow((_x, y, _w, h) =>
      rootView.current?.measureInWindow((_rx, ry) => setPanelTop(Math.max(0, y - ry + h + 8)))));
    return () => cancelAnimationFrame(frame);
  }, [filterOpen]);
  useEffect(() => {
    // Android's back closes the panel; the browser gallery has no back button.
    if (!filterOpen || Platform.OS === 'web') return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { setFilterOpen(false); return true; });
    return () => back.remove();
  }, [filterOpen]);
  const headerBottom = insets.top + chatMetrics.header;
  const top = searching ? insets.top + 16 : headerBottom;
  const fieldBottom = searching ? imeBottom + 16 : insets.bottom + 16;
  const bottomSpace = fieldBottom + SEARCH_HEIGHT;
  const empty = projectMode
    ? <Text testID="bots-empty" style={[chatType.bodyMd(language === 'zh'), styles.tertiary, styles.empty]}>
      {query.trim() ? pt.noMatchingBots : pt.noBots}
    </Text>
    : <Text style={[chatType.bodyMd(language === 'zh'), styles.tertiary, styles.empty]}>
      {historyError || (query.trim() ? t(singleChat ? 'noMatchingTasks' : 'noResults') : t(singleChat ? 'noTasks' : 'noChats'))}
    </Text>;
  const footer = projectMode && projects?.supported === false && !searching
    ? <Text testID="bots-local-note" style={[chatType.bodySm(language === 'zh'), styles.placeholder, styles.empty]}>{pt.botsOlder}</Text> : undefined;
  const face = takuFace(mainState, mainMood);
  const botLabel = [t('openMainChat'), mainState === 'idle' ? '' : t(mainState === 'working' ? 'botWorking' : 'botMessage'), mainLine]
    .filter(Boolean).join(', ');
  const header = <View style={styles.listHeader} onTouchStart={closeSwipe}>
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
        <NavRow icon="plugins" label={t('attachPlugins')} testID="sidebar-plugins" onPress={actions.openPlugins}/>
        <NavRow icon="screens" label={t('screens')} testID="sidebar-screens" onPress={actions.openScreens}/>
        {actions.openConnect && <NavRow icon="connect" label={t('connect')} testID="sidebar-connect" onPress={actions.openConnect}/>}
      </View>
    </>}
    <View ref={sectionHead} collapsable={false} style={styles.sectionHead}>
      <Text accessibilityRole="header" numberOfLines={1} style={[chatType.bodyMd(language === 'zh'), styles.tertiary]}>
        {projectMode ? pt.bots : t(singleChat ? 'tasks' : 'recents')}
      </Text>
      {!searching && projectMode && <View testID="sidebar-section-actions" style={styles.sectionActions}>
        <Pressable testID="bots-new" accessibilityRole="button" accessibilityLabel={pt.newBot}
          onPress={() => setCreating(true)} hitSlop={15} style={({pressed}) => pressed && styles.pressedOpacity}>
          <ChromeIcon name="plus" size={18}/>
        </Pressable>
      </View>}
      {!searching && !projectMode && <View testID="sidebar-section-actions" style={styles.sectionActions}>
        {singleChat && <FilterButton view={view} open={filterOpen} language={language} onPress={toggleFilter}/>}
        <Pressable testID="sidebar-new-chat" accessibilityRole="button" accessibilityLabel={t(singleChat ? 'newTask' : 'newChat')}
          onPress={() => actions.newChat?.()} hitSlop={15} style={({pressed}) => pressed && styles.pressedOpacity}>
          <ChromeIcon name="newTask" size={18}/>
        </Pressable>
      </View>}
    </View>
  </View>;
  return <View ref={rootView} collapsable={false} style={styles.root} onLayout={event => setHeight(event.nativeEvent.layout.height)}>
    {/* The list blurs and fades progressively under the title row and the search field. */}
    <EdgeBlur style={StyleSheet.absoluteFill} topSharp={top + 8} topFull={0}
      bottomSharp={height > 0 ? height - bottomSpace - 24 : -1} bottomFull={height} sigma={chatBlur.edgeSigma} fade>
      <FlatList<SidebarRow> testID={searching ? 'sidebar-search-results' : 'chat-sidebar'} data={shown} keyExtractor={entry => entry.id}
        removeClippedSubviews={false} keyboardShouldPersistTaps="handled" keyboardDismissMode="on-drag" extraData={listExtra}
        // A row being dragged sideways holds the list still; a vertical scroll closes the open row.
        scrollEnabled={swipe.draggingId === null} {...gesture}
        maintainVisibleContentPosition={{minIndexForVisible: 0}}
        onScrollBeginDrag={() => { onScrollBeginDrag(); if (swipeable) dispatchSwipe({type: 'scroll'}); }}
        // Android flashes a scrollbar when the list appears; at the sidebar's edge the top blur would
        // smear it across the chat as it slides in (a light band, then a fading line at the right edge).
        showsVerticalScrollIndicator={false}
        contentContainerStyle={[styles.list, {paddingTop: top, paddingBottom: bottomSpace + 24}]}
        ListHeaderComponent={header}
        ListEmptyComponent={empty}
        ListFooterComponent={footer}
        renderItem={({item, index}) => <DirectoryRow index={index} animate={motion && !searching}>{item.kind === 'project'
          ? swipeable
            ? <SwipeableBotRow project={item.project} thread={threadOf(item.project)}
              taskState={item.project.conversationId ? taskStates?.[item.project.conversationId] : undefined}
              liveMood={!isMainChat && item.id === (projects?.currentProjectId ?? '') ? projects?.currentBotMood : undefined}
              language={language} now={now} current={!isMainChat && item.id === (projects?.currentProjectId ?? '')}
              open={swipe.openId === item.id}
              onSwipeBegin={() => dispatchSwipe({type: 'begin', id: item.id})}
              onSwipeSettle={open => dispatchSwipe({type: 'settle', id: item.id, open})}
              onTogglePin={() => { dispatchSwipe({type: 'close'}); actions.togglePinProject?.(item.project); }}
              onArchive={() => confirmArchive(item.project)}
              onPress={() => { if (rowTapAction(swipe) === 'close') dispatchSwipe({type: 'close'}); else actions.openProject?.(item.project); }}/>
            : <BotRow project={item.project} thread={threadOf(item.project)}
              taskState={item.project.conversationId ? taskStates?.[item.project.conversationId] : undefined}
              liveMood={!isMainChat && item.id === (projects?.currentProjectId ?? '') ? projects?.currentBotMood : undefined}
              language={language} now={now}
              current={!isMainChat && item.id === (projects?.currentProjectId ?? '')} onPress={() => actions.openProject?.(item.project)}/>
          : item.kind === 'group' ? <GroupLabel group={item} language={language}/>
          : item.kind === 'remote'
            ? <RemoteTaskRow delegation={item.delegation} computer={item.computer} language={language} now={now}
              onPress={() => actions.openRemoteTask?.(item.delegation.taskId)}/>
            : item.kind === 'external'
              ? <ExternalSessionRow session={item.session} computer={item.computer} language={language} now={now}
                onPress={() => actions.openImported?.(item.session)}/>
              : <TaskRow thread={item.thread} language={language} current={item.id === threadId} now={now}
                status={taskStates?.[item.id]?.status} onPress={() => actions.openThread?.(item.id)}/>}</DirectoryRow>}/>
    </EdgeBlur>
    {filterOpen && !searching && <>
      <Pressable testID="task-filter-scrim" accessibilityLabel={taskListTextFor(language).done} onPress={() => setFilterOpen(false)} style={StyleSheet.absoluteFill}/>
      <View style={[styles.panelHost, {top: panelTop || headerBottom}]} pointerEvents="box-none">
        <TaskFilterPanel roster={roster} view={view} showOrigin={hasImported || view.origin !== 'all'} language={language} onChange={setView}/>
      </View>
    </>}
    {!searching && <View style={[styles.header, {paddingTop: insets.top, height: headerBottom}]} pointerEvents="box-none">
      <RoundButton icon="sidebarSettings" iconSize={18} label={t('settings')} testID="sidebar-settings" onPress={actions.openSettings}/>
      <RoundButton icon="chevronRight" iconSize={18} label={t('closeSidebar')} testID="sidebar-close" onPress={actions.close}/>
    </View>}
    <View style={[styles.searchBar, {bottom: fieldBottom}]} onTouchStart={closeSwipe}>
      <View style={styles.searchField}>
        <GlassRim radius={SEARCH_HEIGHT / 2}/>
        <View style={styles.searchGlyph}><ChromeIcon name="searchField" size={18}/></View>
        <TextInput ref={field} testID="sidebar-search-input" value={query} onChangeText={setQuery} onFocus={() => setSearching(true)}
          placeholder={t('searchPlaceholder')} placeholderTextColor={chatColors.placeholder}
          accessibilityLabel={projectMode ? pt.searchBots : t(singleChat ? 'searchTasks' : 'searchChats')} returnKeyType="search"
          style={[chatType.bodyLg(containsChinese(query)), styles.primary, styles.searchInput]}/>
      </View>
      {searching && <RoundButton icon="close" label={t('closeSearch')} size={SEARCH_HEIGHT} testID="sidebar-search-close" onPress={leaveSearch}/>}
    </View>
    {creating && projectMode && <NewBotForm language={language} computers={projects?.computers ?? []} top={headerBottom}
      onCancel={() => setCreating(false)}
      onCreate={async draft => {
        if (!actions.createProject) return;
        const project = await actions.createProject(draft);
        setCreating(false);
        actions.openProject?.(project);
      }}/>}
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
 * 0-0 / 0-1 Task rows: the title (generated from the first request) with its time, then the user's latest message,
 * with an orange dot while a reply is unread. A Task at work shows a small blue dot in place of the time; one that
 * needs the user says so in a word.
 */
function TaskRow({thread, language, current, now, status, onPress}: {thread: TakuHomeThread; language: Language; current: boolean; now: number; status?: TaskStatus;
  onPress: () => void}) {
  const t = chatText(language);
  const title = thread.title || thread.preview || t('newTask');
  const request = latestRequest(thread);
  const badge = status === 'needsYou' || status === 'inProgress' ? taskStatusLabel(status, language) : null;
  const time = badge ? '' : listTime(thread.activityAt || thread.updatedAt, now, language);
  const unread = !!thread.unread && !current;
  const label = [title, badge?.text ?? time, request !== title ? request : '', unread ? t('unread') : ''].filter(Boolean).join(', ');
  const end: RowEnd = status === 'needsYou' && badge ? {kind: 'word', text: badge.text, color: badge.color}
    : badge ? {kind: 'dot', color: badge.color, spoken: badge.text} : {kind: 'time', text: time};
  return <TaskRowFrame testID={`task-${thread.id}`} title={title} end={end} meta={request !== title ? request : ''}
    unread={unread ? {testID: `unread-${thread.id}`} : null} current={current} label={label} onPress={onPress}/>;
}

/** The quiet label above a device's rows when the list is grouped by device: `🖥① Mac mini`, or This phone. */
function GroupLabel({group, language}: {group: GroupRow; language: Language}) {
  const t = taskListTextFor(language);
  const name = group.computer?.label ?? t.thisPhone;
  return <View testID={group.id} accessibilityRole="header" style={styles.group}>
    <DeviceBadge kind={group.computer?.kind ?? 'phone'} number={group.computer?.number} size={13} color={chatColors.textPlaceholder}/>
    <Text numberOfLines={1} style={[chatType.bodySm(containsChinese(name)), styles.placeholder]}>{name}</Text>
  </View>;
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
  sectionActions: {flexDirection: 'row', alignItems: 'center', gap: 20},
  group: {flexDirection: 'row', alignItems: 'center', gap: 6, paddingHorizontal: 8, paddingTop: 8},
  panelHost: {position: 'absolute', right: chatMetrics.side, left: chatMetrics.side, alignItems: 'flex-end'},
  placeholder: {color: chatColors.textPlaceholder},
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
