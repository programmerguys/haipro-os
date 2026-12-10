// SPDX-License-Identifier: Apache-2.0
/**
 * The Fusion -1 page's theme and its small drawing parts: the colour set of the active appearance, text set per
 * script (Hanken or Space Grotesk for Latin, Noto Sans SC for Chinese, as the board's font stack does), icons, the
 * press feedback every control shares, the switch and the pill button. All values are `fusionTokens`
 * (spec/fusion/tokens.json); nothing here knows about tasks, rules or saved items.
 */
import React, {createContext, useContext, useEffect, useMemo, useRef, useState} from 'react';
import {AccessibilityInfo, Animated, Easing, Platform, Pressable, StyleSheet, Text, View, type GestureResponderEvent, type Insets, type StyleProp, type TextStyle, type ViewStyle} from 'react-native';
import Svg, {Path} from 'react-native-svg';
import {fusionColors, fusionTokens, type FusionColorName, type FusionTheme, type FusionTypeName} from '../tokens';
import {PAGE_ICONS, type PageIconName} from './pageIcons';
import {RUN_BUTTON, SWITCH_KNOB_INSET, splitRuns, typeStyle} from './pageLayout';

export interface PageTheme {
  name: FusionTheme;
  color: Record<FusionColorName, string>;
}

export const themeOf = (name: FusionTheme): PageTheme => ({name, color: fusionColors(name)});

const PageThemeContext = createContext<PageTheme>(themeOf('light'));

export function PageThemeProvider({theme, children}: {theme: FusionTheme; children: React.ReactNode}) {
  const value = useMemo(() => themeOf(theme), [theme]);
  return <PageThemeContext.Provider value={value}>{children}</PageThemeContext.Provider>;
}

export const usePageTheme = (): PageTheme => useContext(PageThemeContext);

export const pageEase = Easing.bezier(...fusionTokens.motion.ease);
const ease = pageEase;
const timing = fusionTokens.timing;

/**
 * Whether the system asks for less motion (Android: animation scale 0). The page's motion is all in answer to a
 * touch, so unlike the chat's looping motion it does not wait for `AppState`: on the -1 page the app's own Activity
 * is not in front, and `AppState` there says background while the page is plainly on screen.
 */
export function useReducedMotion(): boolean {
  const [reduced, setReduced] = useState(false);
  useEffect(() => {
    let mounted = true;
    void AccessibilityInfo.isReduceMotionEnabled().then(value => { if (mounted) setReduced(value); }).catch(() => {});
    const subscription = AccessibilityInfo.addEventListener('reduceMotionChanged', setReduced);
    return () => { mounted = false; subscription.remove(); };
  }, []);
  return reduced;
}
/** Text in fixed-height chrome (tabs, strip rows, buttons) grows with the system font size up to here. */
export const CHROME_FONT_SCALE = 1.3;

// ---------------------------------------------------------------- text

type SpanProps = {type: FusionTypeName; color: string; children: string};

/**
 * One type token's text as nested spans, a font per script. Use inside a parent `Text` to put two tokens on one
 * line (the strip's source and title); [FText] is the standalone form.
 */
export function spans({type, color, children}: SpanProps, keyPrefix = ''): React.ReactNode {
  return splitRuns(children).map((run, index) => {
    const style = typeStyle(type, run.script);
    return <Text key={`${keyPrefix}${index}`} style={[{color, fontFamily: style.fontFamily, fontSize: style.fontSize, letterSpacing: style.letterSpacing}, INLINE]}>{run.text}</Text>;
  });
}

/**
 * On the web a nested span is an inline box of its own, and two fonts on one line push the line taller than its
 * line height; a zero line height on the span leaves the line to its parent, as one font stack would. Android sets
 * the line height for the whole paragraph, so there is nothing to undo there.
 */
const INLINE = Platform.OS === 'web' ? {lineHeight: 0} : null;

/**
 * The family a line is measured in: the token's Latin face, whatever the text. The board's font stack puts Hanken
 * (or Space Grotesk) first, so its metrics place the baseline even of an all-Chinese line; the Chinese glyphs come
 * from the spans. Android takes a line's metrics from the faces actually drawn, so there this only names a default.
 */
export const lineFamily = (type: FusionTypeName): string => typeStyle(type, 'latin').fontFamily;

export function FText({type, color, children, numberOfLines, style, center, chrome = false, ...rest}: {
  type: FusionTypeName;
  color: string;
  children: string;
  numberOfLines?: number;
  style?: StyleProp<TextStyle>;
  center?: boolean;
  /** Fixed-height chrome: natural line height, capped font scale. */
  chrome?: boolean;
  accessibilityLabel?: string;
  accessibilityRole?: 'header' | 'text';
  testID?: string;
}) {
  const base = typeStyle(type, 'latin');
  // A token whose line height is the control's own height (tab 36, button 32) is centred by its control instead:
  // a line box that tall would grow past the control with the system font size.
  const lineHeight = base.lineHeight > base.fontSize * 2 ? Math.round(base.fontSize * 1.42 * 100) / 100 : base.lineHeight;
  return <Text {...rest} numberOfLines={numberOfLines} ellipsizeMode="tail" maxFontSizeMultiplier={chrome ? CHROME_FONT_SCALE : undefined}
    style={[styles.text, {color, fontFamily: base.fontFamily, fontSize: base.fontSize, lineHeight}, center && styles.center, style]}>
    {spans({type, color, children})}
  </Text>;
}

// ---------------------------------------------------------------- icon

const decorative = Platform.OS === 'web' ? {'aria-hidden': true} : {accessibilityElementsHidden: true, importantForAccessibility: 'no' as const};

export function PageIcon({name, size, color}: {name: PageIconName; size: number; color: string}) {
  const icon = PAGE_ICONS[name];
  return <Svg width={size} height={size} viewBox={icon.viewBox} {...decorative}>
    {icon.paths.map((path, index) => <Path key={index} {...path} fill={path.fill === 'currentColor' ? color : 'none'}
      stroke={'stroke' in path && path.stroke === 'currentColor' ? color : undefined}/>)}
  </Svg>;
}

// ---------------------------------------------------------------- press

/**
 * A pressable that sinks to 0.97 in 120 ms while held (contract §2.4 "所有按钮按下：缩到 0.97"), with no sound and no
 * vibration (red line R5). With reduced motion it does not move.
 */
export function PressScale({onPress, disabled, style, outerStyle, children, hitSlop, ...a11y}: {
  onPress?: (event: GestureResponderEvent) => void;
  disabled?: boolean;
  /** The pressed surface (it is what scales). */
  style?: StyleProp<ViewStyle>;
  /** The touch target around it, when it has to take part in its parent's layout (stretch, grow). */
  outerStyle?: StyleProp<ViewStyle>;
  children: React.ReactNode;
  /** Touch area beyond the surface: one number for all four sides, or per side when a neighbour is close. */
  hitSlop?: number | Insets;
  accessibilityRole?: 'button' | 'tab' | 'switch' | 'none';
  accessibilityLabel?: string;
  accessibilityHint?: string;
  accessibilityState?: {selected?: boolean; checked?: boolean; disabled?: boolean; expanded?: boolean; busy?: boolean};
  testID?: string;
}) {
  const reduced = useReducedMotion();
  const [scale] = useState(() => new Animated.Value(1));
  const to = (value: number) => {
    if (reduced) return;
    Animated.timing(scale, {toValue: value, duration: timing.pressScale, easing: ease, useNativeDriver: true}).start();
  };
  return <Pressable {...a11y} onPress={onPress} disabled={disabled} hitSlop={hitSlop} android_disableSound style={outerStyle}
    onPressIn={() => to(fusionTokens.size.pressScale)} onPressOut={() => to(1)}>
    <Animated.View style={[style, {transform: [{scale}]}]}>{children}</Animated.View>
  </Pressable>;
}

// ---------------------------------------------------------------- switch

/** The board's switch (`.sw2`): 40 × 24, a 16 dp knob that travels 16 dp in 200 ms while track and knob change colour. */
export function PageSwitch({on, disabled}: {on: boolean; disabled?: boolean}) {
  const {color} = usePageTheme();
  const reduced = useReducedMotion();
  const spec = fusionTokens.size.settings;
  // Two values: with reduced motion the knob does not travel (it is where it belongs at once) and only the colours fade.
  const [place] = useState(() => new Animated.Value(on ? 1 : 0));
  const [tone] = useState(() => new Animated.Value(on ? 1 : 0));
  const first = useRef(true);
  useEffect(() => {
    const target = on ? 1 : 0;
    if (first.current) { first.current = false; place.setValue(target); tone.setValue(target); return; }
    if (reduced) place.setValue(target);
    else Animated.timing(place, {toValue: target, duration: timing.tabSwitch, easing: ease, useNativeDriver: true}).start();
    Animated.timing(tone, {toValue: target, duration: reduced ? timing.reducedFade : timing.tabSwitch, easing: ease, useNativeDriver: true}).start();
  }, [on, reduced, place, tone]);
  const travel = spec.switchWidth - spec.switchKnob - SWITCH_KNOB_INSET * 2;
  return <View style={[styles.switch, {width: spec.switchWidth, height: spec.switchHeight, borderRadius: spec.switchRadius, backgroundColor: color.control}, disabled && styles.disabled]}>
    <Animated.View style={[StyleSheet.absoluteFill, {borderRadius: spec.switchRadius, backgroundColor: color.inverse, opacity: tone}]}/>
    <Animated.View style={[styles.knob, {width: spec.switchKnob, height: spec.switchKnob, borderRadius: spec.switchKnob / 2, left: SWITCH_KNOB_INSET, top: SWITCH_KNOB_INSET,
      backgroundColor: color.card, transform: [{translateX: place.interpolate({inputRange: [0, 1], outputRange: [0, travel]})}]}]}>
      <Animated.View style={[StyleSheet.absoluteFill, {borderRadius: spec.switchKnob / 2, backgroundColor: color.onInverse, opacity: tone}]}/>
    </Animated.View>
  </View>;
}

// ---------------------------------------------------------------- button

const swallow = () => {};

/** Three dots that breathe in turn while an answer is out; still with reduced motion. */
function WaitingDots({color}: {color: string}) {
  const motion = !useReducedMotion();
  const [phase] = useState(() => new Animated.Value(0));
  useEffect(() => {
    if (!motion) { phase.setValue(0.5); return; }
    const loop = Animated.loop(Animated.timing(phase, {toValue: 1, duration: 900, easing: Easing.linear, useNativeDriver: true}));
    loop.start();
    return () => loop.stop();
  }, [motion, phase]);
  return <View style={styles.dots}>
    {[0, 1, 2].map(index => {
      const at = index / 3;
      const opacity = motion ? phase.interpolate({inputRange: [0, at, Math.min(1, at + 0.33), 1], outputRange: [0.32, 1, 0.32, 0.32], extrapolate: 'clamp'}) : 0.64;
      return <Animated.View key={index} style={[styles.dot, {backgroundColor: color, opacity}]}/>;
    })}
  </View>;
}

/**
 * The strip's 32 dp pill (`.run-r .btn`): ink for the one answer a row may give, quiet for "View". While [busy] the
 * label gives way to three dots at the same width, so the row does not move.
 */
export function PageButton({label, kind, busy, onPress, accessibilityLabel, testID}: {
  label: string;
  kind: 'ink' | 'quiet';
  busy?: boolean;
  onPress: () => void;
  accessibilityLabel?: string;
  testID?: string;
}) {
  const {color} = usePageTheme();
  const ink = kind === 'ink';
  const front = ink ? color.onInverse : color.text;
  // A busy button still takes the tap, so it does not fall through to the strip under it and toggle that.
  return <PressScale testID={testID} onPress={busy ? swallow : onPress} hitSlop={6} accessibilityRole="button"
    accessibilityLabel={accessibilityLabel ?? label} accessibilityState={{busy: !!busy, disabled: !!busy}}
    style={[styles.button, {minHeight: RUN_BUTTON.height, paddingHorizontal: RUN_BUTTON.paddingX, backgroundColor: ink ? color.inverse : color.control}]}>
    <FText type="buttonSmall" color={front} chrome numberOfLines={1} style={[styles.buttonLabel, busy && styles.hidden]}>{label}</FText>
    {busy && <View style={[StyleSheet.absoluteFill, styles.centerBox]}><WaitingDots color={front}/></View>}
  </PressScale>;
}

const styles = StyleSheet.create({
  text: {includeFontPadding: false, textAlignVertical: 'center'},
  center: {textAlign: 'center'},
  switch: {flexShrink: 0, overflow: 'hidden'},
  knob: {position: 'absolute', boxShadow: '0px 1px 2px 0px rgba(0,0,0,0.2)', overflow: 'hidden'},
  disabled: {opacity: 0.48},
  button: {borderRadius: 999, alignItems: 'center', justifyContent: 'center', flexShrink: 0, maxWidth: 132},
  buttonLabel: {flexShrink: 1},
  hidden: {opacity: 0},
  centerBox: {alignItems: 'center', justifyContent: 'center'},
  dots: {flexDirection: 'row', gap: 4, alignItems: 'center'},
  dot: {width: 4, height: 4, borderRadius: 2},
});
