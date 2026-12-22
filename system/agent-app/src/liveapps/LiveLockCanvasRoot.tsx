/**
 * `LiveLockCanvasRoot`: the live lock-screen information canvas — big clock, date, a redacted Tako
 * status line with up to three to-do capsules, and a "swipe up to unlock" hint. Its theme (swiss / eink
 * / noir) comes from the host preference and can be restyled by any hot bundle.
 *
 * SAFETY (see ./LockCanvasBridge for the red lines): this page is information only. It never draws a
 * PIN pad, pattern grid or password field, never handles calls or the emergency dialer, and never
 * unlocks anything. The system Keyguard, Telecom and emergency UI stay the authority; swiping up (or
 * tapping the hint) only asks the host to show the system's own unlock screen. A render error hands
 * the lock screen back to the native one.
 */
import React, {useCallback, useEffect, useRef, useState} from 'react';
import {AppState, Pressable, StyleSheet, Text, View, type GestureResponderEvent} from 'react-native';
import {useLocales} from 'expo-localization';
import {languageFor, type Language} from '../i18n';
import {useHotBundleFirstFrame} from '../native/hotBundle';
import LockProgram from '../livemdx/Lock';
import {isSwipeUp, lockLines, msToNextMinute} from './clockModel';
import {LIVE_COPY} from './liveCopy';
import {lockCanvas} from './liveAppsNative';
import {DEFAULT_LOCK_THEME, EMPTY_STATUS, LOCK_THEMES, type LockCanvasBridge, type LockStatus, type LockTheme} from './LockCanvasBridge';
import {tokensFor} from './liveTokens';

/** Initial props of the `LiveLockCanvasRoot` surface, in dp. */
export interface LiveLockCanvasProps {
  /** A theme the host (or a hot bundle's default) starts with; the saved preference replaces it. */
  theme?: string;
  topInset?: number;
  bottomInset?: number;
  hour12?: boolean;
}

export default function LiveLockCanvasRoot(props: LiveLockCanvasProps) {
  useHotBundleFirstFrame();
  const language = languageFor(useLocales()[0]?.languageTag);
  return <LockCanvasBoundary bridge={lockCanvas}>
    <LockCanvas {...props} bridge={lockCanvas} language={language}/>
  </LockCanvasBoundary>;
}

export function LockCanvas({theme: initialTheme, topInset = 48, bottomInset = 32, hour12 = false, bridge, language}: LiveLockCanvasProps & {bridge: LockCanvasBridge; language: Language}) {
  const text = LIVE_COPY[language];
  const [theme, setTheme] = useState<LockTheme>((LOCK_THEMES as readonly unknown[]).includes(initialTheme) ? initialTheme as LockTheme : DEFAULT_LOCK_THEME);
  const [status, setStatus] = useState<LockStatus>(EMPTY_STATUS);
  const [now, setNow] = useState(() => new Date());
  const [loaded, setLoaded] = useState(false);
  const t = tokensFor(theme);

  useEffect(() => {
    let live = true;
    Promise.all([bridge.getTheme(), bridge.getStatus()]).then(([savedTheme, savedStatus]) => {
      if (!live) return;
      setTheme(savedTheme);
      setStatus(savedStatus);
    }).catch(() => undefined).finally(() => { if (live) setLoaded(true); });
    const themeSub = bridge.onThemeChanged(next => setTheme(next));
    const statusSub = bridge.onStatusChanged(next => setStatus(next));
    return () => { live = false; themeSub.remove(); statusSub.remove(); };
  }, [bridge]);

  // Minute-accurate ticker: one wake-up per minute, aligned to the boundary (also right for e-ink).
  useEffect(() => {
    let timer: ReturnType<typeof setTimeout>;
    const schedule = () => {
      timer = setTimeout(() => { setNow(new Date()); schedule(); }, msToNextMinute(Date.now()));
    };
    schedule();
    // Timers sleep with the screen; the first frame after waking must not show a stale minute.
    const wake = AppState.addEventListener('change', state => {
      if (state !== 'active') return;
      clearTimeout(timer);
      setNow(new Date());
      schedule();
    });
    return () => { clearTimeout(timer); wake.remove(); };
  }, []);

  useEffect(() => {
    if (!loaded) return;
    const frame = requestAnimationFrame(() => bridge.reportReady());
    return () => cancelAnimationFrame(frame);
  }, [bridge, loaded]);

  const handedBack = useRef(false);
  const handBack = useCallback((reason: string) => {
    if (handedBack.current) return;
    handedBack.current = true;
    bridge.handBackToUnlock(reason);
    // Allow another attempt if the host showed the bouncer and the user cancelled back to us.
    setTimeout(() => { handedBack.current = false; }, 800);
  }, [bridge]);
  // Swipe up = a mostly-vertical upward drag of SWIPE_UP_DISTANCE; plain touch events, so taps on the
  // hint still work and nothing here claims the responder from the host.
  const touchStart = useRef<{x: number; y: number} | null>(null);
  const onTouchStart = (e: GestureResponderEvent) => { touchStart.current = {x: e.nativeEvent.pageX, y: e.nativeEvent.pageY}; };
  const onTouchEnd = (e: GestureResponderEvent) => {
    const start = touchStart.current;
    touchStart.current = null;
    if (!start) return;
    const dy = e.nativeEvent.pageY - start.y, dx = e.nativeEvent.pageX - start.x;
    if (isSwipeUp(dx, dy)) handBack('swipe');
  };

  const lines = lockLines(now, language, hour12);
  const agentLabel = text[`agent_${status.agent}`];

  return <View style={[styles.root, {backgroundColor: t.page, paddingTop: topInset, paddingBottom: bottomInset}]} onTouchStart={onTouchStart} onTouchEnd={onTouchEnd} testID="live-lock-canvas">
    {LockProgram ? (
      <View style={styles.generated} pointerEvents="none" accessible
        accessibilityLabel={[lines.time, lines.date, agentLabel, status.headline, ...status.todos.map(row => row.title)].filter(Boolean).join(', ')}>
        <View style={styles.generated} accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
          <LockProgram theme={theme} tokens={t} language={language} status={status}
            agentLabel={agentLabel} time={lines.time} date={lines.date} />
        </View>
      </View>
    ) : <>
      <View style={styles.top}>
        <Text style={[styles.date, {color: t.secondary}]} accessibilityRole="header">{lines.date}</Text>
        <Text style={[styles.time, {color: t.ink, fontWeight: t.displayWeight}]} adjustsFontSizeToFit numberOfLines={1}>{lines.time}</Text>
        {theme === 'swiss' ? <View style={[styles.rule, {backgroundColor: t.accent}]}/> : <View style={[styles.rule, {backgroundColor: t.hairline}]}/>}
      </View>

      <View style={styles.middle}>
        <View style={styles.agentRow}>
          <View style={[styles.dot, {backgroundColor: status.agent === 'needs-you' ? t.accent : status.agent === 'offline' ? t.hairline : t.ink}]}/>
          <Text style={[styles.agent, {color: t.ink}]}>{agentLabel}</Text>
        </View>
        {status.headline ? <Text style={[styles.headline, {color: t.secondary}]} numberOfLines={2}>{status.headline}</Text> : null}
        <View style={styles.todos}>
          {status.todos.map((todo, i) => <View key={`${i}:${todo.title}`} style={[styles.capsule, {borderColor: t.hairline, backgroundColor: t.surface, borderRadius: t.radius ? 999 : 0}]}>
            {todo.due ? <Text style={[styles.due, {color: t.secondary}]}>{todo.due}</Text> : null}
            <Text style={[styles.todo, {color: t.ink}]} numberOfLines={1}>{todo.title}</Text>
          </View>)}
        </View>
      </View>
    </>}
    <Pressable accessibilityRole="button" accessibilityLabel={text.swipeHintA11y} testID="live-lock-unlock"
      onPress={() => handBack('tap')} hitSlop={12} style={styles.bottom}>
      <View style={[styles.handle, {backgroundColor: t.ink}]}/>
      <Text style={[styles.hint, {color: t.secondary}]}>{text.swipeHint}</Text>
    </Pressable>
  </View>;
}

/** A render error hands the lock screen back to the native one (the host trips its breaker). */
class LockCanvasBoundary extends React.Component<{bridge: LockCanvasBridge; children: React.ReactNode}, {failed: boolean}> {
  state = {failed: false};

  static getDerivedStateFromError() { return {failed: true}; }

  componentDidCatch(error: unknown) {
    console.warn('LiveLockCanvasRoot: render failed, back to the native lock screen', error);
    this.props.bridge.requestNativeFallback('render-error');
  }

  render() { return this.state.failed ? null : this.props.children; }
}

const styles = StyleSheet.create({
  root: {flex: 1, paddingHorizontal: 28, justifyContent: 'space-between'},
  generated: {flex: 1, overflow: 'hidden'},
  top: {},
  date: {fontSize: 15, letterSpacing: 0.4, fontVariant: ['tabular-nums']},
  time: {fontSize: 112, lineHeight: 120, letterSpacing: -4, fontVariant: ['tabular-nums'], includeFontPadding: false},
  rule: {height: 3, width: 48, marginTop: 8},
  middle: {flexGrow: 1, justifyContent: 'center'},
  agentRow: {flexDirection: 'row', alignItems: 'center'},
  dot: {width: 8, height: 8, borderRadius: 4, marginRight: 10},
  agent: {fontSize: 17, fontWeight: '600'},
  headline: {fontSize: 15, marginTop: 6, lineHeight: 21},
  todos: {flexDirection: 'row', flexWrap: 'wrap', marginTop: 14},
  capsule: {flexDirection: 'row', alignItems: 'center', borderWidth: StyleSheet.hairlineWidth, paddingHorizontal: 12, paddingVertical: 7, marginRight: 8, marginBottom: 8, maxWidth: '100%'},
  due: {fontSize: 12, marginRight: 6, fontVariant: ['tabular-nums']},
  todo: {fontSize: 13, flexShrink: 1},
  bottom: {alignItems: 'center', paddingTop: 12},
  handle: {width: 36, height: 4, borderRadius: 2, opacity: 0.5, marginBottom: 10},
  hint: {fontSize: 13, letterSpacing: 0.3},
});
