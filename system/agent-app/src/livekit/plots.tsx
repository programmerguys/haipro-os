// SPDX-License-Identifier: Apache-2.0
import React, {useState} from 'react';
import {Platform, Pressable, ScrollView, StyleSheet, Text, useWindowDimensions, View, type StyleProp, type ViewStyle} from 'react-native';
import Svg, {Line, Path} from 'react-native-svg';
import {touch} from '../liveshell/designTokens';
import {containsCjk, textStyle} from '../ui/tokens';
import {useInk} from './core';
import {barHeights, fraction, gridRows, ringPaths, rulerLabels, rulerPaths, rulerStops} from './plotGeometry';

type Frame = {style?: StyleProp<ViewStyle>};
type RulerProps = Frame & {
  value: number; max: number; marks?: readonly number[]; labels?: readonly string[]; height?: number;
};

/** Marks use the same units as value. Labels alone are evenly spaced. Height excludes the labels. */
export function Ruler({value, max, marks, labels, height = 34, style}: RulerProps) {
  const ink = useInk();
  const {fontScale} = useWindowDimensions();
  const [width, setWidth] = useState(0);
  if (!Number.isFinite(max) || max <= 0 || !Number.isFinite(value)) return null;
  const stops = rulerStops(max, marks, labels);
  const progress = fraction(value, max);
  const h = Math.max(8, height);
  const paths = rulerPaths(stops, progress, width, h);
  const rows = rulerLabels(stops, width, fontScale);
  return <View style={[s.stretch, style]} accessible accessibilityRole="progressbar" accessibilityValue={{min: 0, max, now: progress * max}}>
    <View style={{height: h}} onLayout={({nativeEvent}) => setWidth(nativeEvent.layout.width)}>
      {width >= 4 && <Svg width={width} height={h}>
        {!!paths.past && <Path d={paths.past} stroke={ink.accent} strokeLinecap="round" strokeWidth={1.8}/>}
        {!!paths.future && <Path d={paths.future} stroke={ink.muted} strokeOpacity={0.78} strokeLinecap="round" strokeWidth={1.8}/>}
        <Line x1={paths.cursor} y1={2} x2={paths.cursor} y2={h - 2} stroke={ink.accent} strokeLinecap="round" strokeWidth={3.5}/>
      </Svg>}
    </View>
    {rows.length > 0 && <View style={s.scale}>
      {width > 0 && rows.map((row, i) => <View key={i} style={s.row}>
        {row.map((box, j) => {
          const previous = row[j - 1];
          const marginLeft = box.left - (previous ? previous.left + previous.width : 0);
          return <Text key={j} style={[textStyle('body-sm', containsCjk(box.text)), s.digits,
            {color: ink.secondary, textAlign: box.align, width: box.width, marginLeft}]}>{box.text}</Text>;
        })}
      </View>)}
    </View>}
  </View>;
}

type BarsProps = Frame & {
  values: readonly number[]; labels?: readonly string[]; captions?: readonly string[];
  selected?: number; onSelect?: (index: number) => void; height?: number;
};

/** Nonnegative samples. Labels sit on the axis, captions follow each bar. Pass captions=[] to omit them. */
export function Bars({values, labels, captions, selected, onSelect, height = 52, style}: BarsProps) {
  const ink = useInk();
  const [available, setAvailable] = useState(0);
  if (!values.length) return null;
  const peak = Math.max(0, height);
  const heights = barHeights(values, peak);
  const columns = values.map((value, i) => {
    const active = selected === i;
    const color = active ? (heights[i] > 0 ? ink.ink : ink.accent) : ink.secondary;
    const label = labels?.[i] ?? '';
    const number = Number.isFinite(value) ? String(value) : '—';
    const caption = captions?.[i] ?? number;
    const description = [label, caption || number].filter(Boolean).join(', ');
    const body = <>
      {captions?.length !== 0 && <Text numberOfLines={1} adjustsFontSizeToFit minimumFontScale={0.78} style={[s.digits, s.center, textStyle('body-sm-medium', containsCjk(caption)),
        {color, marginBottom: 4}]}>{caption || '\u00a0'}</Text>}
      <View style={[s.bar, {height: heights[i], backgroundColor: active ? ink.accent : ink.muted, opacity: active ? 1 : 0.65}]}/>
      {!!labels?.length && <Text numberOfLines={1} style={[s.center, textStyle(active ? 'body-sm-medium' : 'body-sm', containsCjk(label)),
        {color, marginTop: 4}]}>{label || '\u00a0'}</Text>}
    </>;
    const inset = {paddingTop: peak - heights[i]};
    if (!onSelect) return <View key={i} accessible accessibilityLabel={description} style={[s.column, inset]}>{body}</View>;
    return <Pressable key={i} accessibilityRole="button" accessibilityLabel={description} accessibilityState={{selected: active}}
      aria-pressed={Platform.OS === 'web' ? active : undefined} hitSlop={{left: 4, right: 4}}
      onPress={() => onSelect(i)} style={({pressed}) => [s.column, s.target, inset, pressed && s.pressed]}>{body}</Pressable>;
  });
  // Android measures a horizontal scroll container without a bounded width.
  // Use an ordinary flexible row whenever all interactive columns fit.
  const scroll = !!onSelect && available > 0 && available < values.length * (touch - 8);
  return <View style={[s.stretch, style]} onLayout={e => setAvailable(e.nativeEvent.layout.width)}>
    {scroll ? <ScrollView horizontal showsHorizontalScrollIndicator={false} style={s.scroll} contentContainerStyle={s.series}>
      {columns}
    </ScrollView> : <View style={s.row}>{columns}</View>}
  </View>;
}

/** Values are ratios, outermost first. The upper-left quadrant remains open. */
export function Rings({values, size = 120, colors, style}: Frame & {values: readonly number[]; size?: number; colors?: readonly string[]}) {
  const ink = useInk();
  if (!values.length || !(size > 0)) return null;
  const palette = [ink.accent, ink.ink, ink.secondary, ink.muted];
  const description = values.map(n => Number.isFinite(n) ? Math.round(fraction(n) * 100) + '%' : '—').join(', ');
  return <View accessible accessibilityRole="image" accessibilityLabel={description} style={[style, {width: size, height: size}]}>
    <Svg width={size} height={size}>
      {ringPaths(values, size).map(({track, fill, stroke}, i) => <React.Fragment key={i}>
        <Path d={track} fill="none" stroke={ink.line} strokeWidth={stroke} strokeLinecap="round"/>
        {!!fill && <Path d={fill} fill="none" stroke={colors?.[i] ?? palette[Math.min(i, palette.length - 1)]}
          strokeWidth={stroke} strokeLinecap="round"/>}
      </React.Fragment>)}
    </Svg>
  </View>;
}

export function Rail({value, max = 1, color, height = 8, style}: Frame & {
  value: number; max?: number; color?: string; height?: number;
}) {
  const ink = useInk();
  if (!Number.isFinite(max) || max <= 0 || !Number.isFinite(value)) return null;
  const progress = fraction(value, max);
  return <View accessible accessibilityRole="progressbar" accessibilityValue={{min: 0, max, now: progress * max}}
    style={[s.rail, {height, backgroundColor: ink.line}, style]}>
    <View style={[s.fill, {width: `${progress * 100}%`, backgroundColor: color ?? ink.accent}]}/>
  </View>;
}

type GridProps = Frame & {
  columns: number; count: number; gap?: number; aisleAfter?: number; aisleWidth?: number;
  renderCell: (index: number) => React.ReactNode;
};

/** Equal columns. An aisle after column N (1-based) uses aisleWidth in place of the ordinary gap. */
export function Grid({columns, count, gap = 8, aisleAfter, aisleWidth, renderCell, style}: GridProps) {
  const rows = gridRows(columns, count, gap, aisleAfter, aisleWidth);
  return <View style={[{gap, flexGrow: 1, flexShrink: 1, minWidth: 0}, style]}>
    {rows.map((row, r) => <View key={r} style={s.row}>
      {row.map(({index, inset}, c) => <View key={c} style={[s.cell, {marginStart: inset}]}>
        {index !== null && renderCell(index)}
      </View>)}
    </View>)}
  </View>;
}

const s = StyleSheet.create({
  stretch: {alignSelf: 'stretch'},
  row: {flexDirection: 'row'},
  scale: {minHeight: 16, marginTop: 4},
  digits: {fontVariant: ['tabular-nums']},
  center: {width: '100%', textAlign: 'center'},
  scroll: {flexGrow: 0},
  series: {flexGrow: 1, flexDirection: 'row'},
  column: {flex: 1, minWidth: 0, justifyContent: 'flex-end', alignItems: 'center'},
  target: {minWidth: touch - 8, minHeight: touch},
  pressed: {opacity: 0.55},
  bar: {width: '60%', maxWidth: 36, borderRadius: 5},
  rail: {alignSelf: 'stretch', borderRadius: 999, overflow: 'hidden'},
  fill: {height: '100%', borderRadius: 999},
  cell: {flex: 1, minWidth: 0},
});
