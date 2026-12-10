// SPDX-License-Identifier: Apache-2.0
/**
 * The Fusion -1 page (contract §3.6, board `.m1`): the notch's panel. From the top: the run strip (nothing when no
 * task has anything to say), the four tabs, then the tab's body. MinusOneFeedRoot hands the conversation in as
 * `chat`; it is the Chat tab and stays mounted under the other three, so switching tabs never drops its draft, its
 * reading position or its controller.
 *
 * Layout. The header (strip + tabs) sits at the top of the page; every body, the chat included, takes the rectangle
 * under it. The chat is confined there on purpose: its own sheets (a Task's run, a long-press menu's blur) are sized
 * and dimmed against the rectangle it is given, so they never run under the strip and can always be closed. Its list
 * starts `BODY_TOP` dp down, the same place any other tab's content starts.
 *
 * Restraint. The page only shows what the user comes to read: no badge, no unread count, no suggestion, no motion
 * of its own. The other tabs are mounted only while they show, so a tab that is not on screen holds no listener, no
 * timer and no request.
 */
import React, {useCallback, useEffect, useMemo, useState} from 'react';
import {Keyboard, Platform, StatusBar, StyleSheet, View, useWindowDimensions} from 'react-native';
import {useLocales} from 'expo-localization';
import {AllTasksSheet} from '../../chat/AllTasksSheet';
import {useChatHost} from '../../chat/ChatHostContext';
import {chatColors, useChatAppearance} from '../../chat/chatTheme';
import {languageFor} from '../../i18n';
import {fusionTextFor, type FusionText} from '../../i18n/fusion';
import {AgentGatewayError} from '../../native/agent';
import {fusionCall} from '../actions';
import type {FusionSnapshot} from '../feed';
import type {FusionPageProps} from '../fusionPage';
import type {FusionTab, PageState} from '../pageState';
import {
  NO_ANSWERS, allTaskRows, answerBegan, answerSettled, foldRows, nextAnswerDeadline, reconcileAnswers, resultExpiry, runRows,
  type AnswerMarks, type RunRow,
} from '../runStrip';
import {fusionTokens, type FusionTheme} from '../tokens';
import {AppsTab} from './AppsTab';
import {ChatTab} from './ChatTab';
import {FusionRunStrip} from './FusionRunStrip';
import {FusionTabs} from './FusionTabs';
import {SavedTab} from './SavedTab';
import {SettingsTab} from './SettingsTab';
import {useFusionSnapshot, usePageState, usePageThemeName} from './pageBinding';
import {BODY_TOP, bodyTop, estimateHeaderBottom, pageTop, underChatColor} from './pageLayout';
import {PageThemeProvider, usePageTheme} from './pageTheme';

const page = fusionTokens.size.page;
type Language = 'en' | 'zh';

/** Room under a scrolling body: the navigation bar Home measured, and a little air. */
export const bodyBottom = (navigationBarBottom: number | undefined): number =>
  (typeof navigationBarBottom === 'number' && Number.isFinite(navigationBarBottom) && navigationBarBottom > 0 ? Math.round(navigationBarBottom) : 0) + 24;

/**
 * The page as pure presentation: everything it shows comes in as props, so the shots (page/shots) and the device
 * render the same tree. [body] is the tab that shows when it is not the chat; the chat itself is always there.
 */
export function FusionPageView({state, rows, marks, now, top, text, language, chat, body, sheet, underChat, onTab, onToggleStrip, onAnswer, onView, onMore}: {
  state: PageState;
  /** Every row the strip may show, in order (src/fusion/runStrip.ts). */
  rows: readonly RunRow[];
  marks: AnswerMarks;
  now: number;
  /** The page's top padding: the status bar and 2 dp. */
  top: number;
  text: FusionText;
  language: Language;
  chat: React.ReactNode;
  body: React.ReactNode;
  /** A sheet over the whole page (the list of every task). */
  sheet?: React.ReactNode;
  /** The colour under the chat that its own tint turns into the page colour. */
  underChat: string;
  onTab: (tab: FusionTab) => void;
  onToggleStrip: () => void;
  onAnswer: (row: RunRow) => void;
  onView: (row: RunRow) => void;
  onMore: () => void;
}) {
  const {color} = usePageTheme();
  const folded = useMemo(() => foldRows(rows, state.stripOpen), [rows, state.stripOpen]);
  // The header's height follows from its rows; onLayout only corrects it should the real header differ.
  const layoutKey = `${top}/${folded.rows.length}/${folded.more > 0 ? 1 : 0}`;
  const estimate = estimateHeaderBottom(top, folded.rows.length, folded.more > 0);
  const [measured, setMeasured] = useState<{key: string; bottom: number} | null>(null);
  const headerBottom = measured?.key === layoutKey ? measured.bottom : estimate;
  const bodyStart = bodyTop(headerBottom);
  const chatShown = state.tab === 'chat';
  return <View testID="fusion-page" style={[styles.root, {backgroundColor: color.page}]}>
    <View testID="fusion-chat-layer" collapsable={false} pointerEvents={chatShown ? 'auto' : 'none'}
      importantForAccessibility={chatShown ? 'auto' : 'no-hide-descendants'} accessibilityElementsHidden={!chatShown}
      style={[styles.body, {top: bodyStart, backgroundColor: underChat}, !chatShown && styles.hidden]}>
      <ChatTab topInset={BODY_TOP}>{chat}</ChatTab>
    </View>
    {!chatShown && <View testID={`fusion-body-${state.tab}`} style={[styles.body, {top: bodyStart, backgroundColor: color.page}]}>{body}</View>}
    <View pointerEvents="box-none" style={[styles.header, {paddingTop: top}]}
      onLayout={event => {
        const bottom = Math.round((event.nativeEvent.layout.y + event.nativeEvent.layout.height) * 100) / 100;
        setMeasured(current => current && current.key === layoutKey && current.bottom === bottom ? current : {key: layoutKey, bottom});
      }}>
      <FusionRunStrip folded={folded} total={rows.length} open={state.stripOpen} text={text} language={language} now={now} marks={marks}
        onToggle={onToggleStrip} onAnswer={onAnswer} onView={onView} onMore={onMore}/>
      <FusionTabs tab={state.tab} text={text} onSelect={onTab}/>
    </View>
    {sheet}
  </View>;
}

const codeOf = (error: unknown): string | undefined => error instanceof AgentGatewayError ? error.code : undefined;

/** The rows, the clock they are read against and the answers in flight, for one snapshot. */
function useRunStrip(snapshot: FusionSnapshot | null) {
  const [now, setNow] = useState(() => Date.now());
  const [sent, setSent] = useState<AnswerMarks>(NO_ANSWERS);
  const rows = useMemo(() => runRows(snapshot, now), [snapshot, now]);
  // What the rows show: the answers given, minus the ones a snapshot has since confirmed or time has run out on.
  const marks = useMemo(() => reconcileAnswers(sent, snapshot, now), [sent, snapshot, now]);
  // One timer for whatever comes next: an answer running out, a result leaving the strip, the minute its age changes.
  const finished = rows.some(row => row.endedAt !== null);
  useEffect(() => {
    const due = [nextAnswerDeadline(marks), resultExpiry(rows), finished ? now + 30_000 : null].filter((at): at is number => at !== null);
    if (!due.length) return;
    const timer = setTimeout(() => {
      const at = Date.now();
      setNow(at);
      setSent(current => reconcileAnswers(current, snapshot, at));
    }, Math.max(250, Math.min(...due) - Date.now()));
    return () => clearTimeout(timer);
  }, [marks, rows, finished, now, snapshot]);
  const answer = useCallback((row: RunRow) => {
    const action = row.action;
    if (action?.kind !== 'answer') return;
    setSent(current => answerBegan(current, row.id, action.askId, Date.now()));
    fusionCall('task/answer', {taskId: row.id, askId: action.askId, optionId: action.optionId})
      .then(() => setSent(current => answerSettled(current, row.id, action.askId, true, undefined, Date.now())))
      .catch(error => setSent(current => answerSettled(current, row.id, action.askId, false, codeOf(error), Date.now())));
  }, []);
  return {rows, marks, now, answer};
}

/** The page bound to the phone: the feed, the `fusion.page` cell, the chat's appearance and the broker's actions. */
function BoundPage({chat, navigationBarBottom}: FusionPageProps) {
  const language = languageFor(useLocales()[0]?.languageTag);
  const text = fusionTextFor(language);
  const host = useChatHost();
  const {height} = useWindowDimensions();
  const snapshot = useFusionSnapshot();
  const [state, dispatch] = usePageState();
  const theme: FusionTheme = usePageThemeName(state.tab);
  const appearance = useChatAppearance();
  const strip = useRunStrip(snapshot);
  const [allTasks, setAllTasks] = useState(false);
  const top = pageTop(Platform.OS === 'android' ? StatusBar.currentHeight : null);
  const bottom = bodyBottom(navigationBarBottom);

  const selectTab = useCallback((tab: FusionTab) => {
    // The composer is not on screen under another tab: its keyboard goes with it, and comes back only by a tap.
    Keyboard.dismiss();
    dispatch({type: 'tab', tab});
  }, [dispatch]);
  const toChat = useCallback(() => selectTab('chat'), [selectTab]);
  const openTask = useCallback((taskId: string) => {
    // `task/open` (FM-1) only notes that the task was looked at, so an ended one never lights the notch again, and
    // names its conversation; it opens nothing. Showing the conversation is this page's part: the app opens on its
    // chat. The chat host cannot name a thread yet, so a task that lives in another conversation is one tap further.
    fusionCall('task/open', {taskId}).catch(() => undefined);
    host.openConversation();
  }, [host]);
  // `chatColors` reads the chat's active palette, so the tint is asked for again whenever its appearance changes.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const underChat = useMemo(() => underChatColor(fusionTokens.color[theme].page, chatColors.backdropTint), [theme, appearance]);
  // The settings tab reads again when the notch's budget moved while it is up.
  const budget = snapshot?.budget;
  const settingsKey = budget ? `${budget.hourLimit}/${budget.hourUsed}/${budget.dayGrown}/${budget.daySilenced}` : '';
  // The saved tab reads again when the store says something was just kept.
  const savedKey = snapshot?.saved ? `${snapshot.saved.count}/${snapshot.saved.latestAt}` : '';

  const body = state.tab === 'apps' ? <AppsTab text={text} language={language} bottom={bottom} onMake={toChat}/>
    : state.tab === 'saved' ? <SavedTab text={text} language={language} bottom={bottom} refreshKey={savedKey}/>
      : state.tab === 'settings' ? <SettingsTab text={text} bottom={bottom} refreshKey={settingsKey} onTellTaku={toChat}/> : null;
  const sheet = allTasks ? <AllTasksSheet tasks={allTaskRows(snapshot)} language={language} hostHeight={height} bottomInset={bottom - 24}
    onOpen={task => { setAllTasks(false); openTask(task.id); }} onClose={() => setAllTasks(false)}/> : null;

  return <PageThemeProvider theme={theme}>
    <FusionPageView state={state} rows={strip.rows} marks={strip.marks} now={strip.now} top={top} text={text} language={language}
      chat={chat} body={body} sheet={sheet} underChat={underChat} onTab={selectTab}
      onToggleStrip={() => dispatch({type: 'strip'})} onAnswer={strip.answer} onView={row => openTask(row.id)} onMore={() => setAllTasks(true)}/>
  </PageThemeProvider>;
}

/**
 * If the page's own drawing fails, the −1 page goes back to what it was before Fusion: the conversation alone, with
 * its own title row. A fault in the strip or a tab must never take the chat away. (MinusOneFeedRoot's boundary is
 * the next line of defence, and would replace the chat too.)
 */
class PageBoundary extends React.Component<{chat: React.ReactNode; children: React.ReactNode}, {failed: boolean}> {
  state = {failed: false};

  static getDerivedStateFromError() { return {failed: true}; }

  componentDidCatch(error: unknown) { console.warn('FusionPage: the page failed to render; showing the conversation alone', error); }

  render() { return this.state.failed ? this.props.chat : this.props.children; }
}

/** The −1 page MinusOneFeedRoot renders around the chat (registered in ./index.ts). */
export function FusionPage(props: FusionPageProps) {
  return <PageBoundary chat={props.chat}><BoundPage {...props}/></PageBoundary>;
}

const styles = StyleSheet.create({
  root: {flex: 1},
  header: {position: 'absolute', left: 0, right: 0, top: 0, paddingHorizontal: page.sideInset, gap: page.gap},
  body: {position: 'absolute', left: 0, right: 0, bottom: 0, overflow: 'hidden'},
  hidden: {opacity: 0},
});
