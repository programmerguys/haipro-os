// SPDX-License-Identifier: Apache-2.0
import React, {createContext, useContext, useEffect, useLayoutEffect, useMemo, useState, type ReactNode} from 'react';
import {Animated, BackHandler, Easing, Platform, Pressable, StyleSheet, Text, View,
  type StyleProp, type TextStyle, type ViewStyle} from 'react-native';
import {useLocales} from 'expo-localization';
import {useMotionAllowed} from '../chat/useMotionAllowed';
import {languageFromLocales, translate} from '../i18n';
import {MaterialContext} from './composition';
import {readableInk} from './readability';
import {touch} from '../liveshell/designTokens';
import {accent, containsCjk, radii, textStyle} from '../ui/tokens';

export const dark = {
  bg: '#080809', surface: '#171719', raised: '#29292C', ink: '#FAFAFA', secondary: '#BCBCC2',
  muted: '#98989F', accent: accent.brand.toUpperCase(), line: 'rgba(255,255,255,0.10)', inverse: '#111',
};
export type Palette = Readonly<typeof dark>;
export const light: Palette = {
  bg: '#F6F5F3', surface: '#FFFFFF', raised: '#ECECEF', ink: '#171719', secondary: '#48484E',
  muted: '#65656B', accent: '#B4350A', line: 'rgba(18,18,24,0.10)', inverse: '#FFFFFF',
};

const CanvasContext = createContext({top: 0, bottom: 0});
export const EditorInset = createContext<(offset: number) => void>(() => {});

export function useInk(): Palette {
  return useContext(MaterialContext) === 'night' ? dark : light;
}

type Box = {style?: StyleProp<ViewStyle>; children: ReactNode};
type CanvasProps = Box & {top: number; bottom: number; theme?: 'dark' | 'light'};

/** The caller owns scrolling, gutters, composition and system bar appearance. */
export function Canvas({top, bottom, theme = 'dark', style, children}: CanvasProps) {
  const palette = theme === 'light' ? light : dark;
  const [lift, setLift] = useState(0);
  const context = useMemo(() => ({top, bottom}), [top, bottom]);
  return <CanvasContext.Provider value={context}>
    <EditorInset.Provider value={setLift}>
    <MaterialContext.Provider value={theme === 'light' ? 'paper' : 'night'}>
    <View collapsable={false} style={[{flex: 1, backgroundColor: palette.bg}, style,
      {paddingTop: top, paddingBottom: bottom, transform:[{translateY:-lift}]}]}>
      {children}
    </View>
    </MaterialContext.Provider>
    </EditorInset.Provider>
  </CanvasContext.Provider>;
}

type TapProps = Box & {label?: string; onPress?: () => void; disabled?: boolean; selected?: boolean};

function Tap({children, label, onPress, disabled, selected, style}: TapProps) {
  if (!onPress) return <View style={style}>{children}</View>;
  return <Pressable accessibilityRole="button" accessibilityLabel={label} accessibilityState={{disabled, selected}}
    aria-pressed={Platform.OS === 'web' ? selected : undefined}
    disabled={disabled} onPress={onPress}
    style={({pressed}) => [s.touch, style, disabled ? s.disabled : pressed && s.pressed]}>
    {children}
  </Pressable>;
}

export function Surface({children, style, onPress, padding = 16}: Box & {onPress?: () => void; padding?: number}) {
  const ink = useInk();
  return <Tap onPress={onPress} style={[s.surface, {backgroundColor: ink.surface, borderColor: ink.line, padding}, style]}>
    {children}
  </Tap>;
}

const variants = {title: 'heading-xl', heading: 'heading-lg', body: 'body-lg', meta: 'body-md', small: 'body-sm'} as const;
type LabelProps = {
  children: ReactNode; variant?: keyof typeof variants; tone?: 'ink' | 'secondary' | 'muted' | 'accent' | 'inverse';
  style?: StyleProp<TextStyle>; lines?: number; size?: number;
};

export function Label({children, variant = 'body', tone = 'ink', style, lines, size}: LabelProps) {
  const ink = useInk();
  const header = variant === 'title' || variant === 'heading';
  const cjk = React.Children.toArray(children).some(part => typeof part === 'string' && containsCjk(part));
  const font = textStyle(variants[variant], cjk);
  return <Text numberOfLines={lines} accessibilityRole={header ? 'header' : undefined}
    style={[s.shrink, font, header && {fontFamily: cjk ? 'TakuChineseMedium' : font.fontFamily,
      lineHeight: variant === 'title' ? 31 : 26}, size != null && size > 0 && {fontSize: size, lineHeight: Math.ceil(size * 1.35)}, {color: ink[tone]}, style]}>
    {children}
  </Text>;
}

type MetricProps = {value: string | number; unit?: string; size?: number; style?: StyleProp<TextStyle>; color?: string; tone?: LabelProps['tone']};

/** A single text run keeps the value and its smaller unit on one baseline as the column narrows. */
export function Metric({value, unit, size = 32, style, color, tone = 'ink'}: MetricProps) {
  const ink = useInk();
  const cjk = containsCjk(String(value));
  const unitSize = Math.min(16, Math.max(12, Math.round(size * 0.56)));
  return <Text numberOfLines={1} adjustsFontSizeToFit minimumFontScale={0.7}
    style={[s.shrink, s.number, {color: color ?? ink[tone], fontFamily: cjk ? 'TakuChineseMedium' : 'TakuDisplay',
      fontSize: size, lineHeight: Math.ceil(size * (cjk ? 1.3 : 1.18)), letterSpacing: cjk ? 0 : -0.03 * size}, style]}>
    {value}{unit ? <Text style={{color: ink.secondary, letterSpacing: 0, fontSize: unitSize,
      fontFamily: containsCjk(unit) ? 'TakuChinese' : 'TakuBody'}}>
      {/^[%°℃/]/.test(unit) ? '' : '\u00a0'}{unit}
    </Text> : null}
  </Text>;
}

type Control = {label: string; children?: ReactNode; style?: StyleProp<ViewStyle>};

export function Pill({label, active = false, onPress, style, disabled, children}: Control & {disabled?: boolean; active?: boolean; onPress?: () => void}) {
  const ink = useInk();
  const fill = StyleSheet.flatten(style)?.backgroundColor ?? (active ? ink.ink : ink.raised);
  return <Tap label={label} onPress={onPress} disabled={disabled} selected={active}
    style={[s.control, s.pill, !onPress && s.staticPill, {backgroundColor: active ? ink.ink : ink.raised}, style]}>
    {children}
    <Text style={[s.caption, textStyle('body-md-medium', containsCjk(label)), {color: readableInk(active ? ink.inverse : ink.ink, fill)}]}>{label}</Text>
  </Tap>;
}

type ActionProps = Control & {onPress: () => void; kind?: 'primary' | 'secondary' | 'quiet'; disabled?: boolean};

export function Action({label, onPress, kind = 'primary', disabled, style, children}: ActionProps) {
  const ink = useInk();
  const backgroundColor = StyleSheet.flatten(style)?.backgroundColor ?? (kind === 'primary' ? ink.ink : kind === 'secondary' ? ink.raised : 'transparent');
  return <Tap label={label} onPress={onPress} disabled={disabled} style={[s.control, {backgroundColor}, style]}>
    {children}
    <Text style={[s.caption, textStyle('body-lg-medium', containsCjk(label)), {color: readableInk(kind === 'primary' ? ink.inverse : ink.ink, backgroundColor)}]}>{label}</Text>
  </Tap>;
}

type StepperProps = {
  value: number; onChange: (n: number) => void; min: number; max: number; step?: number; unit?: string; style?: StyleProp<ViewStyle>;
};

export function Stepper({value, onChange, min, max, step = 1, unit, style}: StepperProps) {
  const ink = useInk();
  const language = languageFromLocales(useLocales());
  const enabled = min < max && step > 0 && Number.isFinite(step);
  function change(direction: number) {
    // Remove floating-point tails from repeated decimal steps before applying the hard limits.
    const next = Math.max(min, Math.min(max, Number((value + direction * step).toPrecision(14))));
    if (enabled && Number.isFinite(next) && value !== next) onChange(next);
  }
  function button(direction: -1 | 1) {
    const up = direction > 0;
    return <Tap label={translate(language, up ? 'increase' : 'decrease')} disabled={!enabled || (up ? value >= max : value <= min)}
      onPress={() => change(direction)} style={s.center}>
      <View style={[s.disc, s.center, {backgroundColor: ink.raised}]}>
        <View style={[s.stroke, {backgroundColor: ink.ink}]}/>
        {up && <View style={[s.stroke, s.vertical, {backgroundColor: ink.ink}]}/>}
      </View>
    </Tap>;
  }
  return <View style={[s.stepper, style]}>
    {button(-1)}
    <View accessible accessibilityRole="adjustable" accessibilityLiveRegion="polite" accessibilityState={{disabled: !enabled}}
      aria-valuemin={min} aria-valuemax={max} aria-valuenow={value} aria-valuetext={unit ? `${value} ${unit}` : String(value)}
      accessibilityActions={[{name: 'increment'}, {name: 'decrement'}]} style={[s.center, s.shrink]}
      onAccessibilityAction={({nativeEvent}) => {
        if (nativeEvent.actionName === 'increment') change(1);
        if (nativeEvent.actionName === 'decrement') change(-1);
      }}>
      <Metric value={value} unit={unit} size={22}/>
    </View>
    {button(1)}
  </View>;
}

/** Place last in Canvas, alongside the underlying content. Keep this node mounted for exit and reversal. */
export function Focus({open, onClose, children, style}: Box & {open: boolean; onClose: () => void}) {
  const {top, bottom} = useContext(CanvasContext);
  const palette = useInk();
  const language = languageFromLocales(useLocales());
  const motion = useMotionAllowed();
  const [progress] = useState(() => new Animated.Value(0));
  const scale = useMemo(() => progress.interpolate({inputRange: [0, 1], outputRange: [0.96, 1]}), [progress]);
  const [mounted, setMounted] = useState(open);
  // Mount before the first painted frame. Only an animated exit delays removal.
  if (open !== mounted && (open || !motion)) setMounted(open);

  useEffect(() => {
    if (!open || Platform.OS !== 'android') return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { onClose(); return true; });
    return () => back.remove();
  }, [open, onClose]);

  useLayoutEffect(() => {
    const toValue = open ? 1 : 0;
    if (!mounted || !motion) {
      progress.setValue(toValue);
      return;
    }
    let current = true;
    const driver = Animated.timing(progress, {
      toValue, duration: 320, easing: Easing.bezier(0.22, 1, 0.36, 1),
      useNativeDriver: Platform.OS !== 'web', isInteraction: false,
    });
    driver.start(({finished}) => {
      if (!current) return;
      // An external hot-cut stop settles to target. A reversal continues from the current frame.
      if (!finished) progress.setValue(toValue);
      if (!open) setMounted(false);
    });
    return () => { current = false; driver.stop(); };
  }, [open, mounted, motion, progress]);

  if (!mounted) return null;
  return <View pointerEvents={open ? 'auto' : 'none'} accessibilityViewIsModal={open} aria-hidden={!open}
    importantForAccessibility={open ? 'auto' : 'no-hide-descendants'} onAccessibilityEscape={onClose}
    style={[s.overlay, {paddingTop: top + 16, paddingBottom: bottom + 16}]}>
    <Animated.View style={[StyleSheet.absoluteFill, {opacity: progress}]}>
      <Pressable accessibilityRole="button" accessibilityLabel={translate(language, 'close')} onPress={onClose}
        style={[StyleSheet.absoluteFill, {backgroundColor: palette === dark ? 'rgba(0,0,0,0.76)' : 'rgba(0,0,0,0.40)'}]}/>
    </Animated.View>
    <Animated.View needsOffscreenAlphaCompositing style={[s.shrink, style, {opacity: progress, transform: [{scale}]}]}>
      {children}
    </Animated.View>
  </View>;
}

const s = StyleSheet.create({
  touch: {minWidth: touch, minHeight: touch},
  pressed: {opacity: 0.76},
  disabled: {opacity: 0.38},
  surface: {borderRadius: radii['3xl'], borderWidth: StyleSheet.hairlineWidth},
  shrink: {minWidth: 0, flexShrink: 1},
  number: {includeFontPadding: false, fontVariant: ['tabular-nums']},
  caption: {flexShrink: 1, textAlign: 'center'},
  center: {alignItems: 'center', justifyContent: 'center'},
  control: {flexDirection: 'row', alignItems: 'center', justifyContent: 'center', gap: 8, borderRadius: radii.full,
    paddingHorizontal: 16, paddingVertical: 8},
  pill: {alignSelf: 'flex-start', paddingHorizontal: 12, paddingVertical: 6, flexShrink: 1},
  staticPill: {minHeight: 32},
  stepper: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 8},
  disc: {width: 40, height: 40, borderRadius: 20},
  stroke: {width: 16, height: 2, borderRadius: 1},
  vertical: {position: 'absolute', transform: [{rotate: '90deg'}]},
  overlay: {...StyleSheet.absoluteFill, zIndex: 1, justifyContent: 'center', paddingHorizontal: 24},
});
