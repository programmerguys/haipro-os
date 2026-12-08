import React, {useCallback, useEffect, useRef, useState} from 'react';
import {ActivityIndicator, BackHandler, Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import {useFocusEffect, useRouter} from 'expo-router';
import {useLocales} from 'expo-localization';
import {SafeAreaView} from 'react-native-safe-area-context';
import {languageFromLocales} from '../i18n';
import {assistantScreensTextFor, type AssistantScreensText} from '../i18n/assistantScreens';
import {AgentGatewayError, callAgent, closeAgent} from '../native/agent';
import {colors, layout, typography} from '../theme';

type CaptureState = 'capturing' | 'analyzing' | 'ready' | 'no_suggestion' | 'no_screenshot' | 'expired' | 'dismissed' | 'accepted' | 'failed';
interface CaptureSnapshot {
  captureId: string;
  state: CaptureState;
  manual: boolean;
  title: string;
  suggestion: string;
  message: string;
  expiresAt: number;
  job?: {id: string; threadId: string; taskId: string; state: string; result: string};
}

function failure(error: unknown, t: AssistantScreensText): string {
  const code = error instanceof AgentGatewayError ? error.code : '';
  switch (code) {
    case 'CAPTURE_EXPIRED': return t.errCaptureExpired;
    case 'CAPTURE_NOT_ACTIONABLE': return t.errCaptureNotActionable;
    case 'BACKGROUND_TASK_LIMIT': return t.errBackgroundTaskLimit;
    case 'USER_LOCKED': return t.errCaptureUserLocked;
    case 'USER_UNAVAILABLE': return t.errCaptureUserUnavailable;
    case 'THREAD_UNAVAILABLE': return t.errCaptureThreadUnavailable;
    case 'AGENT_UI_UNAVAILABLE': return t.errCaptureUiUnavailable;
    default: return t.errCaptureLoadFailed;
  }
}

export function AssistantSuggestionScreen({captureId}: {captureId: string}) {
  const router = useRouter();
  const t = assistantScreensTextFor(languageFromLocales(useLocales()));
  const [snapshot, setSnapshot] = useState<CaptureSnapshot | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const mutation = useRef(0);
  const inFlight = useRef(false);
  const activeCapture = useRef(captureId);
  useEffect(() => { activeCapture.current = captureId; }, [captureId]);
  const valid = /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/.test(captureId);
  const current = snapshot?.captureId === captureId ? snapshot : null;

  const refresh = useCallback(async () => {
    if (!valid || inFlight.current) return;
    const version = mutation.current;
    try {
      const value = await callAgent<CaptureSnapshot>('capture/read', {captureId});
      if (activeCapture.current === captureId && mutation.current === version) {
        setSnapshot(value);
        setError('');
      }
    } catch (problem) {
      if (activeCapture.current === captureId && mutation.current === version) setError(failure(problem, t));
    }
  }, [captureId, valid, t]);

  const close = useCallback(async () => {
    if (inFlight.current) return;
    inFlight.current = true;
    mutation.current++;
    setBusy(true);
    try {
      if (valid) await callAgent('capture/dismiss', {captureId});
      if (activeCapture.current !== captureId) return;
      if (router.canGoBack()) router.back();
      else await closeAgent();
    } catch (problem) {
      if (activeCapture.current === captureId) setError(failure(problem, t));
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }, [captureId, router, valid, t]);

  useFocusEffect(useCallback(() => {
    let active = true;
    let cancelPoll = () => {};
    const poll = async () => {
      await refresh();
      if (active) {
        const timer = setTimeout(() => { void poll(); }, 1_000);
        cancelPoll = () => clearTimeout(timer);
      }
    };
    void poll();
    const back = BackHandler.addEventListener('hardwareBackPress', () => { void close(); return true; });
    return () => {
      active = false;
      mutation.current++;
      cancelPoll();
      back.remove();
    };
  }, [close, refresh]));

  const accept = async () => {
    if (inFlight.current || current?.state !== 'ready') return;
    inFlight.current = true;
    mutation.current++;
    setBusy(true);
    setError('');
    try {
      const value = await callAgent<CaptureSnapshot>('capture/accept', {captureId});
      if (activeCapture.current === captureId) setSnapshot(value);
    } catch (problem) {
      if (activeCapture.current === captureId) setError(failure(problem, t));
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  };

  const waiting = current?.state === 'capturing' || current?.state === 'analyzing';
  const accepted = current?.state === 'accepted';
  const job = current?.job;
  const ready = current?.state === 'ready';
  const jobStateLabel = (state: string): string => {
    switch (state) {
      case 'queued': return t.stateQueued;
      case 'running': return t.stateRunning;
      case 'completed': return t.stateCompleted;
      case 'failed': return t.stateFailed;
      case 'cancelled': return t.stateCancelled;
      case 'needs_user': return t.stateNeedsUser;
      default: return state.replace(/_/g, ' ');
    }
  };
  return <SafeAreaView style={styles.screen}>
    <View style={styles.header}>
      <Text style={styles.brand}>Taku</Text>
      <Pressable accessibilityRole="button" accessibilityLabel={t.closeSuggestions} disabled={busy}
        onPress={() => { void close(); }} style={styles.close}>
        <Text style={styles.secondary}>{t.close}</Text>
      </Pressable>
    </View>
    <ScrollView contentContainerStyle={styles.content}>
      <View style={styles.card}>
        <Text accessibilityRole="header" style={styles.title}>
          {!valid ? t.suggestionUnavailable : current?.title || t.loadingSuggestion}
        </Text>
        {current?.suggestion ? <Text style={styles.body}>{current.suggestion}</Text> : null}
        <Text style={styles.secondary}>
          {!valid ? t.invalidSuggestionLink : current?.message || t.readingScreenshot}
        </Text>
        {waiting || valid && !current && !error ? <ActivityIndicator color={colors.brand} accessibilityLabel={t.readingSuggestion}/> : null}
        {ready ? <>
          <Text style={styles.secondary}>{t.backgroundHint}</Text>
          <Pressable accessibilityRole="button" accessibilityLabel={t.acceptA11y} disabled={busy}
            onPress={() => { void accept(); }} style={[styles.primary, busy && styles.disabled]}>
            <Text style={styles.primaryLabel}>{busy ? t.accepting : t.acceptSuggestion}</Text>
          </Pressable>
          <Pressable accessibilityRole="button" disabled={busy} onPress={() => { void close(); }} style={styles.button}>
            <Text style={styles.label}>{t.noThanks}</Text>
          </Pressable>
        </> : null}
        {accepted && job ? <>
          <Text style={styles.label}>{job.state === 'starting' ? t.startingBackgroundTask : t.taskStatusPrefix.replace('{state}', jobStateLabel(job.state))}</Text>
          {job.result ? <Text style={styles.body}>{job.result}</Text> : null}
          {job.taskId ? <Pressable accessibilityRole="button" onPress={() => router.push({pathname: '/task-detail', params: {taskId: job.taskId}})} style={styles.primary}>
            <Text style={styles.primaryLabel}>{t.openTask}</Text>
          </Pressable> : null}
          {job.threadId ? <Pressable accessibilityRole="button" onPress={() => {
            void callAgent('capture/openConversation', {captureId}).catch(problem => setError(failure(problem, t)));
          }} style={styles.button}>
            <Text style={styles.label}>{t.openConversation}</Text>
          </Pressable> : null}
        </> : null}
        {current?.state === 'no_screenshot' ? <Pressable accessibilityRole="button" onPress={() => router.push('/system-ai')} style={styles.button}>
          <Text style={styles.label}>{t.systemAiSettings}</Text>
        </Pressable> : null}
        {error ? <View accessibilityLiveRegion="polite" style={styles.problem}>
          <Text style={styles.error}>{error}</Text>
          <Pressable accessibilityRole="button" disabled={busy} onPress={() => { void refresh(); }} style={styles.button}>
            <Text style={styles.label}>{t.refreshStatus}</Text>
          </Pressable>
        </View> : null}
      </View>
    </ScrollView>
  </SafeAreaView>;
}

const styles = StyleSheet.create({
  screen: {flex: 1, backgroundColor: colors.page},
  header: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', paddingHorizontal: layout.gutter},
  brand: {...typography('context')},
  close: {minHeight: layout.touch, minWidth: layout.touch, alignItems: 'center', justifyContent: 'center'},
  content: {flexGrow: 1, justifyContent: 'center', padding: layout.gutter},
  card: {backgroundColor: colors.surface, borderRadius: layout.radius, padding: 24, gap: layout.gap},
  title: {...typography('heading')},
  body: {...typography('body')},
  secondary: {...typography('meta'), color: colors.secondary},
  label: {...typography('label')},
  button: {minHeight: layout.touch, borderRadius: layout.buttonRadius, padding: 12, alignItems: 'center', justifyContent: 'center', backgroundColor: colors.control},
  primary: {minHeight: layout.touch, borderRadius: layout.buttonRadius, padding: 12, alignItems: 'center', justifyContent: 'center', backgroundColor: colors.brand},
  primaryLabel: {...typography('label'), color: colors.white},
  disabled: {opacity: 0.5},
  problem: {gap: layout.gap},
  error: {...typography('meta'), color: colors.error},
});
