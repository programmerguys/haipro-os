/**
 * The live desktop's streaming board (./streamModel.ts): the blocks an agent's reply streamed in, one card each, in
 * registry order, on a page one swipe from the icons. LiveHomeRoot adds the page only while ./registry.ts has blocks;
 * with none, the desktop is the stock one, exactly.
 *
 * Every hot cut reloads the React runtime. The board makes that invisible: blocks the user has already seen are drawn
 * in the very first frame where they were (no entrance, no blank), and only new ones enter, a frame later, with a short
 * spring (opacity 0→1, 14 dp up), while LayoutAnimation glides the others to their new places. While the agent is
 * still writing a block, a quiet breathing card holds its place (the broker's progress on the live data bus, no cut).
 *
 * Each block has its own error boundary: a block that throws becomes a one-line card; the board, the other blocks and
 * the desktop keep working. Nothing here ever reaches LiveHomeRoot's own boundary.
 */
import React, {useEffect, useMemo, useRef, useState} from 'react';
import {Animated, LayoutAnimation, Platform, ScrollView, StyleSheet, Text, UIManager, View, type LayoutChangeEvent} from 'react-native';
import type {Language} from '../../i18n';
import {hotCutState} from '../../native/hotCutInstall';
import {useLiveData} from '../../liveshell/useLiveData';
import type {LiveValue} from '../../liveshell/liveDataStore';
import {tone, type} from '../liveHomeTheme';
import type {LiveSubpageProps} from '../subpages/subpageModel';
import {
  BREATH, ENTRANCE, IDLE, STREAM_TOPIC, blockKey, parseStatus, placeholder, readMemory, rememberSeen, revealPlan, writeMemory,
  type StreamBlock, type StreamMemory, type StreamSnapshot, type StreamStatus,
} from './streamModel';
// Bundled with the board on purpose: a streamed block imports these, and the phone can only link what the base has.
import './kit';

// Android needs this once for LayoutAnimation on the old architecture (a no-op on the new one).
if (Platform.OS === 'android' && typeof UIManager.setLayoutAnimationEnabledExperimental === 'function') {
  UIManager.setLayoutAnimationEnabledExperimental(true);
}

const snapshot: StreamSnapshot = hotCutState;

const boardCopy = {
  en: {
    failed: (id: string) => `Block “${id}” stopped working`, hint: 'The rest of the board is fine.', writing: 'Writing…',
    title: 'Live', board: 'Live board',
  },
  zh: {
    failed: (id: string) => `界面块「${id}」出错了`, hint: '其余部分不受影响。', writing: '正在生成…',
    title: '实时', board: '实时界面',
  },
} as const satisfies Record<Language, unknown>;

export function streamBoardTitle(language: Language): string {
  return (boardCopy[language] ?? boardCopy.en).board;
}

/** The broker's progress, checked (anything odd reads as idle). */
export function useStreamStatus(): StreamStatus {
  return parseStatus(useLiveData<LiveValue>(STREAM_TOPIC, null) ?? IDLE);
}

/** The board page (a live subpage, ./subpages/LiveSubpagePager.tsx). */
export function StreamingBlocksHost({blocks, width, topInset, bottomInset, language, active}: LiveSubpageProps & {blocks: readonly StreamBlock[]}) {
  const status = useStreamStatus();
  const text = boardCopy[language] ?? boardCopy.en;
  // Decided once per mount (= once per hot cut): what was already on screen before the reload.
  const memory = useRef<StreamMemory>(readMemory(snapshot));
  const plan = useMemo(() => revealPlan(blocks, memory.current), [blocks]);
  const [shown, setShown] = useState<ReadonlySet<string>>(() => new Set(plan.settled));
  const entering = useRef<ReadonlySet<string>>(new Set(plan.incoming));

  useEffect(() => {
    const ids = blocks.map(block => block.id);
    if (plan.incoming.length === 0) {
      memory.current = rememberSeen(memory.current, ids);
      writeMemory(snapshot, memory.current);
      return;
    }
    // One frame after the settled blocks drew: the new ones join, and the others glide to their places.
    const frame = requestAnimationFrame(() => {
      LayoutAnimation.configureNext({
        duration: 320,
        create: {type: LayoutAnimation.Types.easeInEaseOut, property: LayoutAnimation.Properties.opacity},
        update: {type: LayoutAnimation.Types.spring, springDamping: 0.82},
        delete: {type: LayoutAnimation.Types.easeInEaseOut, property: LayoutAnimation.Properties.opacity},
      });
      setShown(new Set(ids));
      memory.current = rememberSeen(memory.current, ids);
      writeMemory(snapshot, memory.current);
    });
    return () => cancelAnimationFrame(frame);
  }, [blocks, plan]);

  const [inner, setInner] = useState(Math.max(0, width - 2 * PAD));
  const onLayout = (event: LayoutChangeEvent) => {
    const w = event.nativeEvent.layout.width;
    setInner(was => (was === w ? was : w));
  };
  const waiting = placeholder(status, blocks);

  return <ScrollView testID="live-stream-board" style={styles.fill} contentContainerStyle={[styles.content, {paddingTop: topInset, paddingBottom: bottomInset}]}
    showsVerticalScrollIndicator={false} keyboardShouldPersistTaps="handled" accessibilityLabel={text.board}>
    <View onLayout={onLayout} collapsable={false}>
      {blocks.filter(block => shown.has(block.id)).map(block => <StreamBlockFrame key={blockKey(block)} enter={entering.current.has(block.id)}>
        <StreamBlockBoundary id={block.id} language={language}>
          <block.component width={inner} language={language} active={active}/>
        </StreamBlockBoundary>
      </StreamBlockFrame>)}
      {waiting ? <Breathing key={`waiting:${waiting.id}`} label={text.writing}/> : null}
    </View>
  </ScrollView>;
}

/**
 * Shown on the desktop while a stream has begun and no block has reached the board yet (so there is no board page):
 * one small breathing pill under the status bar. Touches pass through; it is gone the moment the stream ends.
 */
export function StreamingPrelude({topInset, language}: {topInset: number; language: Language}) {
  const status = useStreamStatus();
  if (placeholder(status, []) === null) return null;
  const text = boardCopy[language] ?? boardCopy.en;
  return <View pointerEvents="none" style={[styles.prelude, {top: Math.max(0, topInset - 20)}]}>
    <Breathing label={text.writing} compact/>
  </View>;
}

/** One block's place on the board: drawn at once when it was seen before, else springs in. */
function StreamBlockFrame({enter, children}: {enter: boolean; children: React.ReactNode}) {
  const progress = useRef(new Animated.Value(enter ? 0 : 1)).current;
  useEffect(() => {
    if (!enter) return;
    const spring = Animated.spring(progress, {toValue: 1, ...ENTRANCE.spring, useNativeDriver: true});
    spring.start();
    return () => spring.stop();
  }, [enter, progress]);
  const style = enter ? {
    opacity: progress.interpolate({inputRange: [0, 1], outputRange: [ENTRANCE.fromOpacity, 1], extrapolate: 'clamp'}),
    transform: [{translateY: progress.interpolate({inputRange: [0, 1], outputRange: [ENTRANCE.fromY, 0]})}],
  } : null;
  return <Animated.View style={[styles.block, style]}>{children}</Animated.View>;
}

/** The placeholder card: a slow breath between two quiet opacities, on the native driver. */
function Breathing({label, compact = false}: {label: string; compact?: boolean}) {
  const breath = useRef(new Animated.Value(BREATH.low)).current;
  useEffect(() => {
    const half = BREATH.periodMs / 2;
    const loop = Animated.loop(Animated.sequence([
      Animated.timing(breath, {toValue: BREATH.high, duration: half, useNativeDriver: true}),
      Animated.timing(breath, {toValue: BREATH.low, duration: half, useNativeDriver: true}),
    ]));
    loop.start();
    return () => loop.stop();
  }, [breath]);
  return <Animated.View accessibilityLabel={label} accessibilityLiveRegion="polite" style={[compact ? styles.pill : styles.skeleton, {opacity: breath}]}>
    {compact ? <Text style={styles.pillText}>{label}</Text> : <>
      <View style={[styles.bar, {width: '42%'}]}/>
      <View style={[styles.bar, {width: '86%', marginTop: 12}]}/>
      <View style={[styles.bar, {width: '64%', marginTop: 8}]}/>
    </>}
  </Animated.View>;
}

/** One block's own error boundary: a render error degrades that block to a card, nothing else. */
export class StreamBlockBoundary extends React.Component<{id: string; language: Language; children: React.ReactNode}, {failed: boolean}> {
  state = {failed: false};

  static getDerivedStateFromError() { return {failed: true}; }

  componentDidCatch(error: unknown) {
    console.warn(`StreamingBlocksHost: block ${this.props.id} failed; only that block is replaced`, error);
  }

  render() {
    if (!this.state.failed) return this.props.children;
    const text = boardCopy[this.props.language] ?? boardCopy.en;
    return <View style={styles.failed} accessibilityRole="alert">
      <Text style={styles.failedTitle}>{text.failed(this.props.id)}</Text>
      <Text style={styles.failedHint}>{text.hint}</Text>
    </View>;
  }
}

const PAD = 16;

const styles = StyleSheet.create({
  // See-through like the desktop: Home's wallpaper stays behind the board.
  fill: {flex: 1, backgroundColor: 'transparent'},
  content: {paddingHorizontal: PAD},
  block: {marginBottom: 12},
  skeleton: {borderRadius: 24, padding: 20, backgroundColor: tone.card, marginBottom: 12},
  bar: {height: 12, borderRadius: 6, backgroundColor: 'rgba(0,0,0,0.08)'},
  prelude: {position: 'absolute', left: 0, right: 0, alignItems: 'center'},
  pill: {borderRadius: 999, paddingHorizontal: 14, paddingVertical: 6, backgroundColor: tone.card},
  pillText: {...type.bodySm, color: tone.textSecondary},
  failed: {borderRadius: 24, padding: 20, backgroundColor: tone.card},
  failedTitle: {...type.bodyLg, color: tone.textPrimary},
  failedHint: {...type.bodySm, marginTop: 6, color: tone.textSecondary},
});
