// SPDX-License-Identifier: Apache-2.0
import React, {useState} from 'react';
import {Animated, Pressable, StyleSheet, Text, View} from 'react-native';
import Svg, {Circle, Path} from 'react-native-svg';

// A single rounded stroke on a 24-unit grid. The check in the status dot
// stays separate from the symbol, so a label never depends on its picture.
const outlines = {
  id: 'M5 4.5h14a2.5 2.5 0 0 1 2.5 2.5v10a2.5 2.5 0 0 1-2.5 2.5H5A2.5 2.5 0 0 1 2.5 17V7A2.5 2.5 0 0 1 5 4.5Z M10.4 10.2a2 2 0 1 1-4 0 2 2 0 1 1 4 0Z M5.4 16c.6-2.9 5.4-2.9 6 0 M14 9.5h4.4 M14 13.5h3',
  phone: 'M8 2h8a2.8 2.8 0 0 1 2.8 2.8v14.4A2.8 2.8 0 0 1 16 22H8a2.8 2.8 0 0 1-2.8-2.8V4.8A2.8 2.8 0 0 1 8 2Z M10.5 5h3 M10 18.9h4',
  cable: 'M2.8 5.8h6.4v3.1A2.1 2.1 0 0 1 7.1 11H4.9a2.1 2.1 0 0 1-2.1-2.1Z M4.5 2.5v3.3 M7.5 2.5v3.3 M6 11v4.4a6 6 0 0 0 12 0v-3.1 M15.4 7.5h5.2v3.3a1.5 1.5 0 0 1-1.5 1.5h-2.2a1.5 1.5 0 0 1-1.5-1.5Z M16.5 7.5V5h3v2.5',
  bag: 'M7 6.5h10a3 3 0 0 1 3 3v8a3 3 0 0 1-3 3H7a3 3 0 0 1-3-3v-8a3 3 0 0 1 3-3Z M9 6.5V3a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v3.5 M8 10v7 M16 10v7 M7 20.5v1.4 M17 20.5v1.4',
  check: 'M4 12.5 9.5 18 20 6',
  key: 'M8.9 11.3A6.6 6.6 0 1 1 13 15.3l-2 2H8.4v2.6H5.8V22H2.3v-3.8Z M17.7 7.1a1 1 0 1 1-2 0 1 1 0 1 1 2 0Z',
  star: 'M12 2.7 15 8.8 21.8 9.7 16.9 14.5 18 21.2 12 18 6 21.2 7.1 14.5 2.2 9.7 9 8.8Z',
  camera: 'M5 6.8h2.3l1.5-2.5a1 1 0 0 1 .9-.5h4.6a1 1 0 0 1 .9.5l1.5 2.5H19a2.6 2.6 0 0 1 2.6 2.6v8A2.6 2.6 0 0 1 19 20H5a2.6 2.6 0 0 1-2.6-2.6v-8A2.6 2.6 0 0 1 5 6.8Z M16 13.2a4 4 0 1 1-8 0 4 4 0 1 1 8 0Z M18.3 9.6h.1',
  headphones: 'M3 15v-3a9 9 0 0 1 18 0v3 M3 14.5a2.5 2.5 0 0 1 2.5-2.5h1a1.5 1.5 0 0 1 1.5 1.5v6A1.5 1.5 0 0 1 6.5 21h-1A2.5 2.5 0 0 1 3 18.5Z M21 14.5a2.5 2.5 0 0 0-2.5-2.5h-1a1.5 1.5 0 0 0-1.5 1.5v6a1.5 1.5 0 0 0 1.5 1.5h1a2.5 2.5 0 0 0 2.5-2.5Z',
  card: 'M5 4.8h14a2.5 2.5 0 0 1 2.5 2.5v9.4a2.5 2.5 0 0 1-2.5 2.5H5a2.5 2.5 0 0 1-2.5-2.5V7.3A2.5 2.5 0 0 1 5 4.8Z M2.5 9.6h19 M6.2 15.2h4.1',
} as const;

type ChoiceProps = {
  label: string;
  icon?: keyof typeof outlines;
  selected: boolean;
  onPress?: () => void;
};

const navy = '#14253A';
const mint = '#8FE6CC';

/** Controlled checkbox. The caller owns both the selection and its lifetime. */
export function Choice({label, icon, selected, onPress}: ChoiceProps) {
  const [scale] = useState(() => new Animated.Value(1));
  const ink = selected ? '#FFFFFF' : '#141E2C';
  const content = <Animated.View style={[styles.plate, selected && styles.selected, {transform: [{scale}]}]}>
      <View style={styles.header}>
        {icon ? <Svg width={26} height={26} viewBox="0 0 24 24" accessible={false}>
          <Path d={outlines[icon]} fill="none" stroke={ink} strokeWidth={1.7} strokeLinecap="round" strokeLinejoin="round"/>
        </Svg> : null}
        <View style={[styles.mark, selected && styles.checked]}>
          {selected ? <Svg width={12} height={12} viewBox="0 0 12 12" accessible={false}>
            <Path d="M2.2 6.1 4.9 8.7 9.9 3.4" fill="none" stroke={navy} strokeWidth={1.9} strokeLinecap="round" strokeLinejoin="round"/>
          </Svg> : null}
        </View>
      </View>
      <Text numberOfLines={2} style={[styles.caption, {color: ink}]}>{label}</Text>
    </Animated.View>;
  if (!onPress) return <View style={styles.choice}>{content}</View>;
  return <Pressable accessible accessibilityRole="checkbox" accessibilityLabel={label}
    accessibilityState={{checked: selected}} onPress={onPress} style={styles.choice}
    onPressIn={() => scale.setValue(0.945)}
    onPressOut={() => Animated.spring(scale, {toValue: 1, stiffness: 340, damping: 21, mass: 0.8, useNativeDriver: true}).start()}>
    {content}
  </Pressable>;
}

/** A value in the caller's units. Use an empty track for unavailable data. */
export function Gauge({value, max, size = 48}: {value: number; max: number; size?: number}) {
  const side = Number.isFinite(size) ? Math.max(24, size) : 48;
  const valid = Number.isFinite(value) && Number.isFinite(max) && max > 0;
  const current = valid ? Math.max(0, Math.min(max, value)) : 0;
  const fraction = valid ? current / max : 0;
  const caption = valid ? String(value) + '/' + max : '—';
  const radius = 21;
  const circumference = 2 * Math.PI * radius;
  return <View accessible accessibilityRole="progressbar" accessibilityLabel={caption}
    accessibilityValue={valid ? {min: 0, max, now: current, text: caption} : {text: caption}}
    style={[styles.dial, {width: side, height: side}]}>
    <Svg width={side} height={side} viewBox="0 0 48 48" style={StyleSheet.absoluteFill} accessible={false}>
      <Circle cx={24} cy={24} r={radius} fill="none" stroke="#DCEBE9" strokeWidth={3}/>
      {fraction > 0 && <Circle cx={24} cy={24} r={radius} fill="none" stroke="#10665D" strokeWidth={3}
        strokeLinecap="round" strokeDasharray={fraction < 1 ? [circumference * fraction, circumference] : undefined}
        transform="rotate(-90 24 24)"/>}
    </Svg>
    <Text numberOfLines={1} adjustsFontSizeToFit style={[styles.counter, {fontSize: side * 0.302}]}>{caption}</Text>
  </View>;
}

const styles = StyleSheet.create({
  choice: {flexBasis: 0, flexGrow: 1, flexShrink: 1, minWidth: 76, minHeight: 86, alignSelf: 'stretch'},
  plate: {flexGrow: 1, minHeight: 86, backgroundColor: '#F0F3F7', borderRadius: 17, padding: 12, gap: 10, justifyContent: 'space-between'},
  selected: {backgroundColor: navy},
  header: {flexDirection: 'row', minHeight: 26, gap: 6, alignItems: 'flex-start'},
  mark: {marginLeft: 'auto', width: 18, height: 18, alignItems: 'center', justifyContent: 'center', borderRadius: 9, borderWidth: 1.5, borderColor: '#8C9AA9'},
  checked: {borderColor: mint, backgroundColor: mint},
  caption: {fontSize: 15, fontWeight: '600', lineHeight: 21, includeFontPadding: false},
  dial: {justifyContent: 'center', alignItems: 'center'},
  counter: {maxWidth: '76%', fontVariant: ['tabular-nums'], fontWeight: '600', includeFontPadding: false, color: '#114F4A'},
});
