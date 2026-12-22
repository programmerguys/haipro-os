// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';
import Svg, {Circle, Line, Path} from 'react-native-svg';
import {text, touch} from '../liveshell/designTokens';

type TrailProps = {
  icon?: 'plane' | 'arrow' | 'dot' | 'none';
  color?: string;
  width?: number;
};

// The wings, tail and nose share one continuous outline. Only the dotted
// segments stretch, so neither the end rings nor the glyph become elliptical.
const plane = 'M30.5 16C30.5 14.7 27.6 13.9 25.5 13.9H20L13.3 3.4Q12.7 2.5 11.6 2.5H9.9L13.6 14L6.7 14.6L3.5 10.8H1.7L3.2 16L1.7 21.2H3.5L6.7 17.4L13.6 18L9.9 29.5H11.6Q12.7 29.5 13.3 28.6L20 18.1H25.5C27.6 18.1 30.5 17.3 30.5 16Z';

export function Trail({icon = 'plane', color = '#F9FAFC', width}: TrailProps) {
  const ring = <Svg width={10} height={10}>
    <Circle cx={5} cy={5} r={3.4} stroke={color} strokeWidth={1.4} fill="none" />
  </Svg>;
  const line = <View style={s.line}>
    <Svg width="100%" height={4}>
      <Line x1={0} x2="100%" y1={2} y2={2} stroke={color} strokeOpacity={0.72}
        strokeWidth={1.35} strokeLinecap="round" strokeDasharray={[0.8, 4]} />
    </Svg>
  </View>;
  return <View accessible={false} accessibilityElementsHidden importantForAccessibility="no-hide-descendants"
    pointerEvents="none" style={[s.trail, width != null && Number.isFinite(width) ? {width: Math.max(64, width)} : s.fill]}>
    {ring}
    {line}
    {icon !== 'none' && <Svg width={icon === 'dot' ? 14 : 30} height={30} viewBox="0 0 32 32">
      {icon === 'plane' ? <Path d={plane} fill={color} />
        : icon === 'arrow' ? <Path d="M4 16H28M18 6L28 16L18 26" fill="none"
          stroke={color} strokeWidth={2.3} strokeLinecap="round" strokeLinejoin="round" />
          : <Circle cx={16} cy={16} r={8} fill={color} />}
    </Svg>}
    {icon !== 'none' && line}
    {ring}
  </View>;
}

type AppMenuProps = {
  label?: string;
  onPress: () => void;
  size?: number;
  tone?: 'light' | 'dark';
};

/** Match Shortcut's footprint and feedback while the program decides its placement. */
export function AppMenu({label = '全部应用', onPress, size = 52, tone = 'dark'}: AppMenuProps) {
  const side = Number.isFinite(size) ? Math.max(40, Math.min(64, Math.round(size))) : 52;
  const name = label.trim() || '全部应用';
  return <Pressable accessible accessibilityLabel={name} accessibilityRole="button" onPress={onPress}
    style={({pressed}) => [s.button, {width: side + 16}, pressed && s.pressed]}>
    <View style={[s.plate, {width: side, height: side, borderRadius: Math.round(side * 0.3)}]}>
      <Svg width={side} height={side} viewBox="0 0 48 48" accessible={false}>
        {Array.from({length: 9}, (_, i) => <Circle key={i} cx={14 + i % 3 * 10} cy={14 + Math.floor(i / 3) * 10}
          r={3.15} fill="#14253A" />)}
      </Svg>
    </View>
    <Text numberOfLines={1} style={[s.caption, tone === 'dark' ? s.dark : s.light]}>{name}</Text>
  </Pressable>;
}

const colors = {
  warm: ['#FADFCB', '#713314'],
  mint: ['#8FE6CC', '#07382E'],
  neutral: ['#E8EEF5', '#14253A'],
} as const;

type BadgeProps = {tone?: keyof typeof colors} & (
  {label: string | number; children?: never} | {label?: never; children: string | number}
);

export function Badge({label, children, tone = 'neutral'}: BadgeProps) {
  const [backgroundColor, color] = colors[tone];
  return <View style={[s.badge, {backgroundColor}]}>
    <Text style={[s.badgeText, {color}]}>{label ?? children}</Text>
  </View>;
}

const s = StyleSheet.create({
  trail: {flexDirection: 'row', alignItems: 'center', minWidth: 64, height: 44, gap: 2},
  fill: {flex: 1},
  line: {flex: 1, height: 4},
  button: {alignItems: 'center', paddingVertical: 3, gap: 6, minHeight: touch},
  pressed: {opacity: 0.76, transform: [{scale: 0.96}]},
  plate: {overflow: 'hidden', alignItems: 'center', justifyContent: 'center', backgroundColor: 'rgba(248,250,253,0.92)'},
  caption: {fontSize: 13, lineHeight: 18, includeFontPadding: false, fontWeight: '500'},
  dark: {color: text.onLight.primary},
  light: {color: text.onDark.primary, textShadowColor: 'rgba(0,0,0,0.35)', textShadowOffset: {width: 0, height: 1}, textShadowRadius: 3},
  badge: {alignSelf: 'flex-start', flexShrink: 1, maxWidth: '100%', borderRadius: 8, paddingHorizontal: 10, paddingVertical: 5},
  badgeText: {fontSize: 13, lineHeight: 18, fontWeight: '600', includeFontPadding: false},
});
