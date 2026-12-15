/**
 * The live desktop's side of the auto hot reload (./hotReloadModel.ts): a generic layout transition across hot cuts
 * and the small "updating" pill. Neither adds a container, a card or a layout of its own to what the agent wrote.
 */
import React, {useEffect, useState} from 'react';
import {Animated, LayoutAnimation, Platform, StyleSheet, Text, UIManager, View} from 'react-native';
import type {Language} from '../i18n';
import {hotCutState} from '../native/hotCutInstall';
import {useLiveData} from '../liveshell/useLiveData';
import type {LiveValue} from '../liveshell/liveDataStore';
import {tone, type} from './liveHomeTheme';
import {CUT_MARKER, HOT_CUT_LAYOUT, HOT_RELOAD_TOPIC, SETTLE_MS, cameFromCut, parseHotReload, pillCopy, showsPill} from './hotReloadModel';

/**
 * LayoutAnimation on Android's old architecture needs this switch once; the new architecture (Fabric) has it always
 * on and only warns when it is called, so it is called only where it exists and Fabric is absent.
 */
export function enableLayoutAnimation(): boolean {
  const fabric = (globalThis as {nativeFabricUIManager?: unknown}).nativeFabricUIManager != null;
  if (Platform.OS !== 'android' || fabric || typeof UIManager.setLayoutAnimationEnabledExperimental !== 'function') return false;
  UIManager.setLayoutAnimationEnabledExperimental(true);
  return true;
}
enableLayoutAnimation();

/** The next layout commit, anywhere in this runtime, animates: moved views glide, new ones fade in. */
export function armLayoutTransition(): void {
  try {
    LayoutAnimation.configureNext(HOT_CUT_LAYOUT as unknown as Parameters<typeof LayoutAnimation.configureNext>[0]);
  } catch {
    // An animation is never worth an error on the desktop.
  }
}

/**
 * Once per runtime that came up from a hot cut: from the frame after its first one, every layout change for
 * SETTLE_MS runs under LayoutAnimation (data that loads, sizes that settle, whatever the edited code does once it
 * runs). The first frame itself is drawn as it is, so what did not change does not blink.
 */
export function useHotCutTransition(): void {
  useEffect(() => {
    const marker = hotCutState.restorePosition(CUT_MARKER);
    if (!cameFromCut(marker, Date.now())) return;
    hotCutState.savePosition(CUT_MARKER, null);
    let frame = 0;
    let until = 0;
    const tick = () => {
      const now = Date.now();
      if (until === 0) until = now + SETTLE_MS;
      if (now > until) return;
      armLayoutTransition();
      frame = requestAnimationFrame(tick);
    };
    frame = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(frame);
  }, []);
}

/** One small pill under the status bar while a hot cut is on its way; touches pass through. */
export function HotReloadPill({topInset, language}: {topInset: number; language: Language}) {
  const status = parseHotReload(useLiveData<LiveValue>(HOT_RELOAD_TOPIC, null));
  if (!showsPill(status)) return null;
  return <Pill topInset={topInset} language={language}/>;
}

function Pill({topInset, language}: {topInset: number; language: Language}) {
  const [opacity] = useState(() => new Animated.Value(0));
  useEffect(() => {
    const fade = Animated.timing(opacity, {toValue: 1, duration: 180, useNativeDriver: true});
    fade.start();
    return () => fade.stop();
  }, [opacity]);
  const text = pillCopy[language] ?? pillCopy.en;
  return <View pointerEvents="none" style={[styles.wrap, {top: Math.max(0, topInset - 20)}]}>
    <Animated.View accessibilityLabel={text.updating} accessibilityLiveRegion="polite" style={[styles.pill, {opacity}]}>
      <View style={styles.dot}/>
      <Text style={styles.text}>{text.updating}</Text>
    </Animated.View>
  </View>;
}

const styles = StyleSheet.create({
  wrap: {position: 'absolute', left: 0, right: 0, alignItems: 'center'},
  pill: {flexDirection: 'row', alignItems: 'center', borderRadius: 999, paddingHorizontal: 12, paddingVertical: 5, backgroundColor: tone.card},
  dot: {width: 6, height: 6, borderRadius: 3, marginRight: 6, backgroundColor: '#34C759'},
  text: {...type.bodySm, color: tone.textSecondary},
});
