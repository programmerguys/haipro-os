// SPDX-License-Identifier: Apache-2.0
import React, {createContext, useContext, useEffect, useState, type ReactNode} from 'react';
import {AppState, Pressable, StyleSheet, Text, View,
  type StyleProp, type TextStyle, type ViewStyle} from 'react-native';
import {MaterialBackdrop, type Material} from './material';
import {radius, spacing, text, touch} from '../liveshell/designTokens';

type Flow = {
  children: ReactNode;
  gap?: number;
  wrap?: boolean;
  align?: 'start' | 'center' | 'end' | 'stretch';
  spread?: boolean | 'between' | 'evenly' | 'around';
  grow?: boolean;
  style?: StyleProp<ViewStyle>;
};

const alignment = {start: 'flex-start', center: 'center', end: 'flex-end', stretch: 'stretch'} as const;

function flow({gap = spacing.sm, align, spread, grow, wrap}: Omit<Flow,'children'>, row = false): ViewStyle {
  return {
    flexDirection: row ? 'row' : 'column',
    alignItems: alignment[align ?? (row ? 'center' : 'stretch')],
    justifyContent: typeof spread === 'string' ? `space-${spread}` : spread ? 'space-between' : 'flex-start',
    // Use the measured children as the basis, including when an ancestor has
    // intrinsic height. flex: 1 alone starts from zero on Android.
    flexGrow: grow ? 1 : undefined,
    flexBasis: grow ? 'auto' : undefined,
    flexWrap: row ? (wrap===false ? 'nowrap' : 'wrap') : undefined,
    maxWidth: '100%',
    gap,
  };
}

// RN's positive flex shorthand can force a zero basis in an unmeasured
// column even when flexBasis is 'auto'. In intrinsic grow mode preserve the
// requested growth factor without losing the child's measured content.
function flowStyle({grow, style}: Omit<Flow,'children'>) {
  if (!grow) return style;
  const flat = StyleSheet.flatten(style);
  if (!flat?.flex || flat.flex <= 0 || flat.flexBasis != null) return style;
  const {flex, ...rest} = flat;
  return {...rest, flexGrow: rest.flexGrow ?? flex};
}

export function Stack(props: Flow) {
  return <View style={[flow(props), flowStyle(props)]}>{props.children}</View>;
}

export function Row(props: Flow) {
  return <View style={[flow(props, true), flowStyle(props)]}>{props.children}</View>;
}

export const MaterialContext = createContext<Material>('paper');
type TileProps = Omit<Flow, 'children'> & {material?: Material; pad?: number; radius?: number;
  onPress?: () => void; onLongPress?: () => void; disabled?: boolean; accessibilityLabel?: string} &
  ({children: ReactNode; label?: ReactNode} | {children?: ReactNode; label: ReactNode});

export function Tile(props: TileProps) {
  const {children, material = 'paper', pad = material === 'glass' ? 12 : 20, label, onPress} = props;
  const caption = typeof label === 'string' || typeof label === 'number';
  const body = <MaterialContext.Provider value={material}>
    {material === 'night' && <MaterialBackdrop material={material}/>}
    {label!=null && (caption ? <Ink weight="medium" size={children==null ? 16 : 18}>{label}</Ink> : label)}
    {children}
  </MaterialContext.Provider>;
  const style = [styles.tile, material === 'night' && styles.night, material === 'glass' && styles.glass, flow(props), {padding: pad, borderRadius: props.radius ?? radius.card}, flowStyle(props)];
  if (!onPress && !props.onLongPress) return <View style={style}>{body}</View>;
  return <Pressable accessibilityRole="button" accessibilityLabel={props.accessibilityLabel ?? (caption ? String(label) : undefined)}
    onPress={onPress} onLongPress={props.onLongPress} disabled={props.disabled}
    style={({pressed}) => [styles.target, style, pressed && styles.pressed]}>
    {body}
  </Pressable>;
}

const weights = {regular: '400', medium: '500', bold: '700'} as const;
type InkProps = {
  children: ReactNode;
  size?: number;
  color?: string;
  tone?: 'primary'|'muted'|'accent'|'mint'|'warm';
  weight?: keyof typeof weights;
  style?: StyleProp<TextStyle>;
};

export function Ink({children, size = 16, color, tone='primary', weight = 'regular', style}: InkProps) {
  const dark=useContext(MaterialContext)==='night';
  const ink=dark ? {primary:'#F9FCFF', muted:'#C1D4E5', accent:'#8FE6CC'}
    : {primary:text.onLight.primary, muted:'#526476', accent:'#146555'};
  const fontSize = StyleSheet.flatten(style)?.fontSize ?? size;
  const lineHeight = Math.ceil(fontSize * (fontSize >= 32 ? 1.2 : 1.4));
  const display=fontSize>=30 && typeof children==='string' && /^[0-9:.]+$/.test(children);
  return <Text style={[styles.text, {fontSize, color:color ?? (tone==='warm' ? (dark?'#FADFCB':'#8D391F') : ink[tone==='mint'?'accent':tone]), lineHeight, fontWeight: weights[weight]},
    display && {fontFamily:'TakuDisplay',fontWeight:'400',letterSpacing:-.032*fontSize},style]}>
    {children}
  </Text>;
}

type NowProps = {date?: boolean; size?: number; color?: string; style?: StyleProp<TextStyle>};
const pad2 = (value: number) => String(value).padStart(2, '0');

/** Schedule against local time boundaries so sleep and delayed ticks never accumulate drift. */
export function Now({date = false, style, size = date ? 16 : 48, color}: NowProps) {
  const [time, setTime] = useState(Date.now);
  useEffect(() => {
    let timer: ReturnType<typeof setTimeout> | undefined;
    function sync() {
      clearTimeout(timer);
      const now = Date.now();
      setTime(now);
      const delay = date ? new Date(now).setHours(24, 0, 0, 0) - now : 60_000 - now % 60_000;
      timer = setTimeout(sync, delay);
    }
    if (!AppState.currentState || AppState.currentState === 'active') sync();
    const subscription = AppState.addEventListener('change', state => {
      if (state === 'active') sync();
      else clearTimeout(timer);
    });
    return () => {
      clearTimeout(timer);
      subscription.remove();
    };
  }, [date]);

  const now = new Date(time);
  const value = date
    ? `${now.getMonth() + 1}月${now.getDate()}日 周${'日一二三四五六'[now.getDay()]}`
    : pad2(now.getHours()) + ':' + pad2(now.getMinutes());
  return <Ink size={size} color={color} weight="medium" style={[styles.clock, style]}>{value}</Ink>;
}

const styles = StyleSheet.create({
  tile: {backgroundColor: 'rgba(255,255,255,0.92)',overflow:'hidden',borderColor:'rgba(255,255,255,.55)',borderWidth:1},
  night: {backgroundColor:'#14253A',borderColor:'rgba(255,255,255,.15)'},
  glass: {backgroundColor:'rgba(255,255,255,.57)',borderColor:'rgba(255,255,255,.7)' },
  target: {minWidth: touch, minHeight: touch},
  pressed: {opacity: 0.8},
  text: {includeFontPadding: false, flexShrink: 1, minWidth: 0},
  clock: {fontVariant: ['tabular-nums']},
});
