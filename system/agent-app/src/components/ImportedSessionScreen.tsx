/**
 * The page a conversation imported from a computer opens to (`/imported-session?nodeId&source&sessionId`): its
 * history in full, a quiet note under the title saying where it came from and that the first message moves it to
 * HaiPro, and a composer that is never locked. Sending adopts the conversation (hooks/importedConversation); from
 * then on it is a HaiPro Task: the note goes, the history stays, and the HaiPro turn streams and folds below it.
 */
import React, {useCallback, useEffect, useMemo, useRef, useState, useSyncExternalStore} from 'react';
import {AppState, ScrollView, StyleSheet, Text, View} from 'react-native';
import {useLocalSearchParams, useRouter} from 'expo-router';
import {useLocales} from 'expo-localization';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {GlassBackdropHost} from '../chat/GlassBackdrop';
import {PageHeader} from '../chat/ChatOverlays';
import {AdoptedTurn, ImportedBanner, ImportedComposer, ImportedHistory} from '../chat/ImportedSession';
import {chatColors, chatType, themedStyles, useChatAppearance} from '../chat/chatTheme';
import {useChatBackdrop} from '../chat/useChatBackdrop';
import {useImeBottom} from '../chat/useImeBottom';
import {ImportedConversation} from '../hooks/importedConversation';
import {externalSessionFeed, sessionClient, useExternalSessions} from '../hooks/useExternalSessions';
import {useRemoteTasks} from '../hooks/useRemoteTasks';
import {languageFor} from '../i18n';
import {taskListTextFor} from '../i18n/taskList';
import {isOpen} from '../model/delegation';
import {parseExternalSession, sessionKey, originSource, type ExternalSession} from '../model/externalSessions';
import {parseRemoteStatus, type RemoteRead} from '../model/remoteTask';
import {extendRoster} from '../model/taskListView';
import {callAgent} from '../native/agent';
import {retryWhileBusy} from '../native/gatewayLoad';
import {useTakuFonts} from '../theme/useTakuFonts';

export const ADOPTED_STATUS_MS = 4000;

/** The conversation the route names: the sidebar's row when it has one, else what the link itself says. */
function useRoutedSession(): ExternalSession | null {
  const params = useLocalSearchParams<{nodeId?: string; source?: string; sessionId?: string; title?: string; nodeLabel?: string}>();
  const {sessions, adoptedHere} = useExternalSessions(false);
  const source = originSource(params.source);
  const key = source && params.nodeId && params.sessionId ? sessionKey(params.nodeId, source, params.sessionId) : '';
  return useMemo(() => {
    if (!key) return null;
    const known = sessions.find(session => session.key === key)
      ?? parseExternalSession({nodeId: params.nodeId, source: params.source, sessionId: params.sessionId, title: params.title, nodeLabel: params.nodeLabel});
    const taskId = adoptedHere.get(key);
    return known && taskId && !known.adopted ? {...known, adopted: true, taskId} : known;
  // The conversation is fixed for the page's life; a later list read must not restart it.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [key]);
}

export function ImportedSessionScreen() {
  useChatAppearance();
  useChatBackdrop();
  const router = useRouter();
  const language = languageFor(useLocales()[0]?.languageTag);
  const t = taskListTextFor(language);
  const insets = useSafeAreaInsets();
  const imeBottom = useImeBottom();
  const [fonts, fontError] = useTakuFonts();
  const session = useRoutedSession();
  const remote = useRemoteTasks(true);
  const conversation = useMemo(() => session
    ? new ImportedConversation(session, sessionClient(), (key, taskId) => externalSessionFeed().markAdopted(key, taskId)) : null, [session]);
  const empty = useCallback(() => () => {}, []);
  const state = useSyncExternalStore(conversation?.subscribe ?? empty, conversation?.snapshot ?? (() => null));
  const [draft, setDraft] = useState('');
  const [turn, setTurn] = useState<RemoteRead | null>(null);
  const [now, setNow] = useState(() => Date.now());
  const scroll = useRef<React.ComponentRef<typeof ScrollView>>(null);
  // Reads the imported history from the computer (external system) once on open.
  useEffect(() => { void conversation?.load(); }, [conversation]);
  // A message that did not go through comes back to the box.
  useEffect(() => {
    if (!state?.returned || !conversation) return;
    const text = conversation.takeReturned();
    // eslint-disable-next-line react-hooks/set-state-in-effect
    if (text) setDraft(current => current || text);
  }, [state?.returned, conversation]);
  const taskId = state?.phase === 'native' ? state.taskId : '';
  const readTurn = useCallback(async () => {
    if (!taskId) return;
    try {
      const answer = await retryWhileBusy(() => callAgent('delegates', {operation: 'status', args: {taskId, refresh: true}}));
      const next = parseRemoteStatus(answer);
      if (next) setTurn(next);
    } catch { /* the last good read stays */ }
  }, [taskId]);
  const open = !!turn && isOpen(turn.delegation.status);
  const sentCount = state?.outgoing.length ?? 0;
  // The Task's turn: read once taken over and after each message, then every few seconds while it runs.
  useEffect(() => {
    // eslint-disable-next-line react-hooks/set-state-in-effect
    void readTurn();
  }, [readTurn, sentCount]);
  useEffect(() => {
    if (!open) return;
    const poll = setInterval(() => { if (AppState.currentState === 'active') void readTurn(); }, ADOPTED_STATUS_MS);
    const tick = setInterval(() => setNow(Date.now()), 1000);
    return () => { clearInterval(poll); clearInterval(tick); };
  }, [open, readTurn]);
  const back = () => { if (router.canGoBack()) router.back(); else router.replace({pathname: '/', params: {sidebar: '1'}}); };
  const send = () => {
    if (!conversation) return;
    const text = draft;
    setDraft('');
    void conversation.send(text).then(() => scroll.current?.scrollToEnd({animated: true}));
  };
  if (!fonts && !fontError) return <View style={styles.root}/>;
  const roster = extendRoster(remote.roster, session ? [session] : []);
  const computer = session ? roster.find(item => item.nodeId === session.nodeId) ?? null : null;
  const headerBottom = insets.top + 64;
  const composerBottom = Math.max(insets.bottom, imeBottom) + 12;
  const phase = state?.phase ?? 'imported';
  const message = !session ? t.readFailed : state?.load === 'loading' ? t.loading : state?.load === 'failed' ? t.readFailed
    : state?.transcript && !state.transcript.messages.length && !state.outgoing.length ? t.empty : '';
  return <View style={styles.root}>
    <GlassBackdropHost style={StyleSheet.absoluteFill}>
      <ScrollView ref={scroll} testID="imported-session" keyboardShouldPersistTaps="handled"
        contentContainerStyle={[styles.content, {paddingTop: headerBottom + 4, paddingBottom: composerBottom + 88}]}>
        {session && state && <ImportedBanner session={session} computer={computer} phase={phase} language={language}/>}
        {state && <ImportedHistory messages={state.transcript?.messages ?? []} hasMore={!!state.transcript?.hasMore} outgoing={state.outgoing} language={language}/>}
        {turn && phase === 'native' && <AdoptedTurn read={turn} computer={computer} language={language} now={now}/>}
        {!!message && <Text accessibilityLiveRegion="polite" style={[chatType.bodyMd(language === 'zh'), styles.tertiary]}>{message}</Text>}
      </ScrollView>
    </GlassBackdropHost>
    <PageHeader top={insets.top} title={session?.title || t.importedTitle} left={{icon: 'chevron', label: t.back, onPress: back, testID: 'imported-back'}}/>
    {session && state && <View style={[styles.composer, {bottom: composerBottom}]}>
      <ImportedComposer value={draft} onChange={setDraft} onSend={send} phase={phase} notice={state.notice} language={language}/>
    </View>}
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  root: {flex: 1},
  content: {paddingHorizontal: 16, gap: 16},
  composer: {position: 'absolute', left: 16, right: 16},
  tertiary: {color: chatColors.textTertiary},
}));
