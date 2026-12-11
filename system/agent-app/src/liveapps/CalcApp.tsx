/**
 * Live Calculator: a keypad over ./calcEngine (closed grammar, no eval), plus unit and currency
 * conversion of the current result. Rates are the offline reference table unless the host bridge
 * hands in fresher ones; the page says which.
 */
import React, {useEffect, useMemo, useState} from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';
import {
  REFERENCE_RATES, REFERENCE_RATES_AS_OF, UNITS, convertCurrency, convertUnit, evaluate, formatNumber, pressKey, type UnitCategory,
} from './calcEngine';
import {fill, type LiveCopy} from './liveCopy';
import type {LiveTokens} from './liveTokens';
import type {SysAppsBridge} from './SysAppsBridge';

type Mode = 'calculator' | 'units' | 'currency';
const KEYS = [
  ['C', '(', ')', '÷'],
  ['7', '8', '9', '×'],
  ['4', '5', '6', '−'],
  ['1', '2', '3', '+'],
  ['%', '0', '.', '='],
];
const CATEGORIES: UnitCategory[] = ['length', 'mass', 'temperature', 'data'];
export default function CalcApp({t, text, bridge}: {t: LiveTokens; text: LiveCopy; bridge: SysAppsBridge}) {
  const [mode, setMode] = useState<Mode>('calculator');
  const [expr, setExpr] = useState('');
  const [category, setCategory] = useState<UnitCategory>('length');
  const [pair, setPair] = useState<Record<UnitCategory | 'currency', [string, string]>>({
    length: ['km', 'mi'], mass: ['kg', 'jin'], temperature: ['C', 'F'], data: ['MB', 'GB'], currency: ['USD', 'CNY'],
  });
  const [rates, setRates] = useState<Record<string, number> | null>(null);

  useEffect(() => {
    let live = true;
    bridge.getRates().then(r => { if (live) setRates(r); }).catch(() => undefined);
    return () => { live = false; };
  }, [bridge]);

  const result = useMemo(() => evaluate(expr), [expr]);
  const value = result.ok ? result.value : expr ? NaN : 0;
  const key = mode === 'currency' ? 'currency' : category;
  const [from, to] = pair[key];
  const table = rates ?? REFERENCE_RATES;
  const converted = mode === 'units' ? convertUnit(value, category, from, to) : mode === 'currency' ? convertCurrency(value, from, to, table) : null;
  const options = mode === 'currency' ? Object.keys(table) : Object.keys(UNITS[category]);
  const cycle = (side: 0 | 1) => setPair(p => {
    const current = p[key];
    const next = options[(options.indexOf(current[side]) + 1) % options.length];
    return {...p, [key]: side === 0 ? [next, current[1]] : [current[0], next]};
  });

  return <View style={styles.root}>
    <View style={[styles.segments, {borderColor: t.hairline}]}>
      {(['calculator', 'units', 'currency'] as Mode[]).map(m => <Pressable key={m} accessibilityRole="tab" accessibilityState={{selected: mode === m}}
        onPress={() => setMode(m)} style={[styles.segment, mode === m && {backgroundColor: t.ink}]}>
        <Text style={[styles.segmentText, {color: mode === m ? t.page : t.secondary}]}>{text[m]}</Text>
      </Pressable>)}
    </View>

    <View style={styles.display}>
      <Text style={[styles.expr, {color: t.secondary}]} numberOfLines={2} testID="calc-expr">{expr || '0'}</Text>
      <Text style={[styles.result, {color: result.ok || !expr ? t.ink : t.danger, fontWeight: t.displayWeight}]} numberOfLines={1} adjustsFontSizeToFit testID="calc-result">
        {result.ok ? result.display : expr ? text[`err_${result.error}`] : '0'}
      </Text>
    </View>

    {mode !== 'calculator' ? <View style={[styles.convert, {borderColor: t.hairline}]}>
      {mode === 'units' ? <View style={styles.chips}>
        {CATEGORIES.map(c => <Pressable key={c} onPress={() => setCategory(c)} style={[styles.chip, {borderColor: c === category ? t.ink : t.hairline, borderRadius: t.radius}]}>
          <Text style={[styles.chipText, {color: t.ink}]}>{text[`cat_${c}`]}</Text>
        </Pressable>)}
      </View> : <Text style={[styles.note, {color: t.secondary}]}>{rates ? text.ratesLive : fill(text.ratesReference, {date: REFERENCE_RATES_AS_OF})}</Text>}
      <View style={styles.convertRow}>
        <Pressable onPress={() => cycle(0)} style={styles.unit}><Text style={[styles.unitText, {color: t.ink}]}>{from}</Text></Pressable>
        <Pressable accessibilityLabel={text.swap} onPress={() => setPair(p => ({...p, [key]: [to, from]}))}><Text style={[styles.unitText, {color: t.accent}]}>⇄</Text></Pressable>
        <Pressable onPress={() => cycle(1)} style={styles.unit}><Text style={[styles.unitText, {color: t.ink}]}>{to}</Text></Pressable>
      </View>
      <Text style={[styles.converted, {color: t.ink}]} testID="calc-converted">{converted === null || !Number.isFinite(converted) ? '—' : `${formatNumber(converted)} ${to}`}</Text>
    </View> : null}

    <View style={styles.pad}>
      {KEYS.map(row => <View key={row.join('')} style={styles.padRow}>
        {row.map(k => {
          const op = '÷×−+='.includes(k);
          return <Pressable key={k} accessibilityRole="button" accessibilityLabel={k === 'C' ? text.clear : k}
            onPress={() => setExpr(e => pressKey(e, k))} onLongPress={k === 'C' ? undefined : () => setExpr(e => pressKey(e, '⌫'))}
            style={({pressed}) => [styles.key, {backgroundColor: op ? t.ink : t.surface, borderRadius: t.radius}, pressed && styles.pressed]}>
            <Text style={[styles.keyText, {color: op ? t.page : t.ink}]}>{k}</Text>
          </Pressable>;
        })}
      </View>)}
    </View>
  </View>;
}

const styles = StyleSheet.create({
  root: {flex: 1},
  segments: {flexDirection: 'row', borderWidth: StyleSheet.hairlineWidth, marginBottom: 12},
  segment: {flex: 1, alignItems: 'center', paddingVertical: 10},
  segmentText: {fontSize: 14, fontWeight: '600'},
  display: {alignItems: 'flex-end', paddingVertical: 12, minHeight: 112, justifyContent: 'flex-end'},
  expr: {fontSize: 20, fontVariant: ['tabular-nums']},
  result: {fontSize: 56, letterSpacing: -1.5, fontVariant: ['tabular-nums']},
  convert: {borderTopWidth: StyleSheet.hairlineWidth, borderBottomWidth: StyleSheet.hairlineWidth, paddingVertical: 10, marginBottom: 8},
  chips: {flexDirection: 'row', gap: 8},
  chip: {borderWidth: 1, paddingHorizontal: 10, paddingVertical: 4},
  chipText: {fontSize: 13},
  note: {fontSize: 12},
  convertRow: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', marginTop: 8},
  unit: {paddingVertical: 6, paddingHorizontal: 8},
  unitText: {fontSize: 18, fontWeight: '600'},
  converted: {fontSize: 24, textAlign: 'right', fontVariant: ['tabular-nums']},
  pad: {flex: 1, justifyContent: 'flex-end', gap: 8},
  padRow: {flexDirection: 'row', gap: 8},
  key: {flex: 1, aspectRatio: 1.25, alignItems: 'center', justifyContent: 'center'},
  keyText: {fontSize: 24, fontWeight: '500'},
  pressed: {opacity: 0.6},
});
