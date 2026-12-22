// SPDX-License-Identifier: Apache-2.0
import React, {useContext, useId, useState} from 'react';
import {Pressable, StyleSheet, Text, View, type LayoutChangeEvent} from 'react-native';
import Svg, {Circle, Defs, Line, LinearGradient, Path, Rect, Stop} from 'react-native-svg';
import {touch} from '../liveshell/designTokens';
import {MaterialContext} from './composition';

type Series = {
  values: readonly number[];
  active?: number;
  color?: string;
  height?: number;
  labels?: readonly string[];
  onSelect?: (index: number) => void;
};

const clamp = (n: number, low: number, high: number) => Math.min(high, Math.max(low, n));
const dimension = (n: number | undefined, fallback: number, min: number, max: number) =>
  n != null && Number.isFinite(n) ? clamp(n, min, max) : fallback;

function usePlot(color?: string) {
  return useContext(MaterialContext) === 'night'
    ? {accent: color ?? '#8FE6CC', paper: '#14253A', ink: '#F9FCFF', soft: '#C1D4E5'}
    : {accent: color ?? '#146555', paper: '#FFFFFF', ink: '#14253A', soft: '#526476'};
}

type Point = {x: number; y: number};

// Cubic Hermite interpolation. The harmonic mean of adjacent slopes stays
// monotone between samples and gives a horizontal tangent at a local extreme.
function curve(points: Point[]) {
  const slopes = points.slice(1).map((p, i) => p.y - points[i].y);
  const tangents = points.map((_, i) => {
    if (!i) return slopes[0];
    if (i === slopes.length) return slopes[i - 1];
    const a = slopes[i - 1], b = slopes[i];
    return a * b > 0 ? 2 * a * b / (a + b) : 0;
  });
  let d = 'M' + points[0].x + ' ' + points[0].y;
  for (let i = 1; i < points.length; ++i) {
    const a = points[i - 1], b = points[i], step = (b.x - a.x) / 3;
    d += 'C' + [a.x + step, a.y + tangents[i - 1] / 3, b.x - step, b.y - tangents[i] / 3, b.x, b.y].join(' ');
  }
  return d;
}

function chartPoints(values: readonly number[], width: number, height: number) {
  // Scale first to preserve very large positive and negative data in the same series.
  const scale = values.reduce((m, n) => Math.max(m, Math.abs(n)), 0) || 1;
  const samples = values.map(v => v / scale);
  const high = samples.reduce((a, b) => Math.max(a, b));
  const low = samples.reduce((a, b) => Math.min(a, b));
  const pad = Math.min(10, width / 3, height / 3);
  return samples.map((v, i) => ({
    x: samples.length === 1 ? width / 2 : pad + (width - 2 * pad) * i / (samples.length - 1),
    y: high === low ? height / 2 : pad + (height - 2 * pad) * (high - v) / (high - low),
  }));
}

/** A smooth series. Invalid or missing data never becomes an invented zero. */
export function Spark(props: Series) {
  return <Plot {...props} kind="line"/>;
}

/** Actual positive proportions; a zero has no width and no target. */
export function Segments(props: Series) {
  return <Plot {...props} kind="segments"/>;
}

// Preserve the current point before fitting endpoints and interior captions.
// Only text can be elided, never samples or accessible selection indices.
function axisLabels(labels: readonly string[], positions: number[], centres: number[], index: number, width: number) {
  const w = Math.min(width, 52);
  const placed: {i: number; left: number; w: number; label: string}[] = [];
  const place = (i: number) => {
    const label = labels[positions[i]];
    if (!label) return;
    const left = clamp(centres[i] - w / 2, 0, width - w);
    if (placed.some(item => Math.abs(item.left - left) < w + 4)) return;
    placed.push({i, left, w, label});
  };
  place(index);
  place(0);
  place(positions.length - 1);
  for (let i = 1; i < centres.length - 1; i++) place(i);
  return placed.sort((a, b) => a.left - b.left);
}

function Plot({kind, values, active, labels, onSelect, color, height}: Series & {kind: 'line' | 'segments'}) {
  const [width, setWidth] = useState(320);
  const id = 'fade' + useId().replace(/[^a-zA-Z0-9]/g, '');
  const {ink, accent, soft, paper} = usePlot(color);
  const line = kind === 'line';
  const h = line ? dimension(height, 92, 32, 260) : dimension(height, 12, 4, 48);
  if (!values.length || values.some(n => !Number.isFinite(n) || (!line && n < 0))) return null;
  const positions = values.map((_, i) => i).filter(i => line || values[i] > 0);
  if (!positions.length) return null;
  const selected = positions.indexOf(active ?? -1);
  const index = selected < 0 ? (line ? positions.length - 1 : 0) : selected;
  const describe = (i: number) => [labels?.[i], String(values[i])].filter(Boolean).join(' · ');
  const readout = describe(positions[index]);
  const measure = ({nativeEvent}: LayoutChangeEvent) => {
    if (nativeEvent.layout.width > 0) setWidth(nativeEvent.layout.width);
  };
  let marks: React.ReactNode;
  let centres: number[];
  let pick: (x: number) => number;
  if (line) {
    const points = chartPoints(values, width, h);
    const focus = points[index];
    const first = points[0].x, last = points[points.length - 1].x;
    const path = curve(points);
    centres = points.map(p => p.x);
    pick = x => first === last ? 0 : clamp(Math.round((x - first) / (last - first) * (points.length - 1)), 0, points.length - 1);
    marks = <>
      <Defs>
        <LinearGradient id={id} x1="0%" x2="0%" y1="0%" y2="100%">
          <Stop offset="0" stopColor={accent} stopOpacity={0.26}/>
          <Stop offset="1" stopColor={accent} stopOpacity={0.01}/>
        </LinearGradient>
      </Defs>
      {points.length > 1 && <>
        <Path d={path + 'L' + last + ' ' + h + 'H' + first + 'Z'} fill={'url(#' + id + ')'}/>
        <Path d={path} stroke={accent} strokeWidth={2.5} strokeLinecap="round" strokeLinejoin="round" fill="none"/>
      </>}
      <Line x1={focus.x} x2={focus.x} y1={focus.y} y2={h} stroke={accent} strokeOpacity={0.56} strokeDasharray={[2, 3]}/>
      <Circle cx={focus.x} cy={focus.y} r={9} fill={accent} fillOpacity={0.15}/>
      <Circle cx={focus.x} cy={focus.y} r={4.6} fill={accent} stroke={paper} strokeWidth={2}/>
    </>;
  } else {
    const peak = values.reduce((a, b) => Math.max(a, b));
    const weights = positions.map(i => values[i] / peak);
    const sum = weights.reduce((a, b) => a + b, 0);
    const gap = Math.min(3, width / positions.length / 5);
    const usable = width - (positions.length - 1) * gap;
    const parts: {x: number; w: number}[] = [];
    let x = 0;
    for (const weight of weights) {
      const w = usable * weight / sum;
      parts.push({x, w});
      x += w + gap;
    }
    centres = parts.map(p => p.x + p.w / 2);
    pick = pos => {
      const i = parts.findIndex(p => pos < p.x + p.w + gap / 2);
      return i < 0 ? parts.length - 1 : i;
    };
    marks = parts.map((p, i) => (
      <Rect key={positions[i]} x={p.x} y={0} width={p.w} height={h} rx={Math.min(p.w / 2, h / 2)}
        fill={accent} fillOpacity={selected < 0 ? [1, .68, .43, .8][i % 4] : i === selected ? 1 : .24}/>
    ));
  }

  // A single adjustable target remains usable for dense data and tiny segments.
  // VoiceOver/TalkBack can reach every sample regardless of its pixel width.
  const axis = labels?.length ? <View style={styles.axis}>
    {axisLabels(labels, positions, centres, index, width).map(({i, left, w, label}) =>
      <Text key={positions[i]} numberOfLines={1} style={[styles.label, {left, width: w,
        textAlign: left === 0 ? 'left' : left === width - w ? 'right' : 'center',
        color: i === index && (line || selected >= 0) ? ink : soft}]}>{label}</Text>)}
  </View> : null;
  const drawing = <View pointerEvents="none" importantForAccessibility="no-hide-descendants" accessibilityElementsHidden>
    <Svg width="100%" height={h} viewBox={'0 0 ' + width + ' ' + h} preserveAspectRatio="none">{marks}</Svg>
    {axis}
  </View>;
  if (!onSelect) {
    return <View accessible accessibilityRole="image" accessibilityLabel={positions.map(describe).join(', ')}
      onLayout={measure} style={styles.frame}>{drawing}</View>;
  }
  return <Pressable accessible accessibilityRole="adjustable" accessibilityLabel={readout}
    accessibilityValue={{min: 1, now: index + 1, max: positions.length, text: readout}}
    accessibilityActions={[{name: 'increment'}, {name: 'decrement'}]}
    onAccessibilityAction={({nativeEvent: {actionName}}) => {
      const next = index + (actionName === 'increment' ? 1 : actionName === 'decrement' ? -1 : 0);
      if (next !== index && next >= 0 && next < positions.length) onSelect(positions[next]);
    }}
    onLayout={measure} onPress={e => onSelect(positions[pick(e.nativeEvent.locationX)])}
    style={({pressed}) => [styles.frame, styles.target, pressed && styles.pressed]}>{drawing}</Pressable>;
}

type DialProps = {value: number; max: number; label: string; caption?: string; color?: string; size?: number};

// 270-degree sweep with a quiet opening below the central readout.
const polar = (fraction: number, radius: number) => {
  const angle = Math.PI * (.75 + 1.5 * fraction);
  return [72 + Math.cos(angle) * radius, 72 + Math.sin(angle) * radius];
};
function sweep(fraction: number) {
  return 'M' + polar(0, 54).join(' ') + 'A54 54 0 ' + (fraction > 2 / 3 ? 1 : 0) + ' 1 ' + polar(fraction, 54).join(' ');
}
const graduations = Array.from({length: 41}, (_, i) =>
  'M' + polar(i / 40, 66).join(' ') + 'L' + polar(i / 40, i % 5 === 0 ? 59 : 63).join(' ')).join('');

export function Dial({value, max, label, caption, color, size}: DialProps) {
  const {accent, ink, soft, paper} = usePlot(color);
  const side = dimension(size, 144, 72, 280);
  const [measured, setMeasured] = useState(side);
  const d = Math.min(measured, side);
  const valid = Number.isFinite(value) && Number.isFinite(max) && max > 0;
  const current = valid ? clamp(value, 0, max) : 0;
  const ratio = valid ? current / max : 0;
  const [cx, cy] = polar(ratio, 54);
  const description = [label, caption].filter(Boolean).join(' · ');
  return <View accessible accessibilityRole="progressbar" accessibilityLabel={description}
    accessibilityValue={valid ? {min: 0, now: current, max} : {text: '—'}}
    onLayout={e => setMeasured(e.nativeEvent.layout.width)}
    style={[styles.dial, {width: side}]}>
    <Svg width="100%" height="100%" viewBox="0 0 144 144" style={StyleSheet.absoluteFill} accessible={false}>
      <Path d={graduations} fill="none" stroke={soft} strokeWidth={1.4} strokeOpacity={.62} strokeLinecap="round"/>
      <Path d={sweep(1)} fill="none" stroke={soft} strokeOpacity={.17} strokeWidth={5} strokeLinecap="round"/>
      {ratio > 0 && <Path d={sweep(ratio)} fill="none" stroke={accent} strokeWidth={5} strokeLinecap="round"/>}
      {valid && <Circle cx={cx} cy={cy} r={4.5} fill={accent} stroke={paper} strokeWidth={1.7}/>}
    </Svg>
    <Text numberOfLines={1} adjustsFontSizeToFit style={[styles.metric, {color: ink, fontSize: d * .218}]}>{label}</Text>
    {!!caption && <Text numberOfLines={1} adjustsFontSizeToFit style={[styles.note,
      {color: soft, fontSize: clamp(d * .094, 10, 19)}]}>{caption}</Text>}
  </View>;
}

const styles = StyleSheet.create({
  frame: {alignSelf: 'stretch', minWidth: 0, width: '100%', maxWidth: '100%', justifyContent: 'center'},
  target: {minHeight: touch, minWidth: touch},
  pressed: {opacity: .7},
  axis: {height: 20},
  label: {position: 'absolute', top: 3, fontSize: 11, fontWeight: '500', includeFontPadding: false},
  dial: {aspectRatio: 1, maxWidth: '100%', flexShrink: 1, alignItems: 'center', justifyContent: 'center'},
  metric: {maxWidth: '64%', includeFontPadding: false, fontWeight: '600', letterSpacing: -.8, fontVariant: ['tabular-nums']},
  note: {maxWidth: '62%', includeFontPadding: false, fontWeight: '500', marginTop: 1},
});
