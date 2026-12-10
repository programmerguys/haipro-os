// SPDX-License-Identifier: Apache-2.0
/**
 * The run strip at the top of the -1 page (board `.m1-run`, contract §3.6): what the notch stands for, spelled out.
 * One card; a row per task (state word with its dot, who runs it, what it is, then the one thing a row may carry: an
 * answer, its steps, or when it ended). A tap on the card shows more rows or fewer; a tap on a row's button answers
 * in place or opens that conversation. With no rows it draws nothing and takes no height.
 *
 * It only shows what the snapshot says. It has no badge, no count and no motion of its own: the notch is the part
 * that calls for attention, this is the part the user comes to read.
 */
import React from 'react';
import {Platform, Pressable, StyleSheet, Text, View} from 'react-native';
import {fill, type FusionText} from '../../i18n/fusion';
import {answerPhase, resultAge, type AnswerMarks, type FoldedRows, type RunRow, type RunSteps} from '../runStrip';
import {fusionTokens} from '../tokens';
import {STATE_DOT_GAP, cardShadow, typeStyle} from './pageLayout';
import {CHROME_FONT_SCALE, FText, PageButton, PageIcon, lineFamily, spans, usePageTheme} from './pageTheme';

const spec = fusionTokens.size.runStrip;
/** An en space: half an em, so 6 dp at the source's 12 sp (board `.run-r p small{margin-right:6px}`). */
const GAP = ' ';

type Language = 'en' | 'zh';

function StateWord({kind, text}: {kind: RunRow['kind']; text: FusionText}) {
  const {color} = usePageTheme();
  const word = kind === 'needs' ? text.stateNeeds : kind === 'running' ? text.stateRunning : kind === 'done' ? text.stateDone : text.stateFailed;
  // Orange says "look here" (waiting on you, at work); green says done; anything else stays grey.
  const dot = kind === 'needs' || kind === 'running' ? color.brand : kind === 'done' ? color.green : color.text3;
  return <View style={styles.state}>
    <View style={[styles.dot, {backgroundColor: dot}]}/>
    <FText type="runState" color={kind === 'needs' ? color.text : color.text2} chrome numberOfLines={1}>{word}</FText>
  </View>;
}

function Steps({steps, label}: {steps: RunSteps; label: string}) {
  const {color} = usePageTheme();
  return <View accessible accessibilityRole="progressbar" accessibilityLabel={label} style={styles.steps}>
    {Array.from({length: steps.total}, (_, index) =>
      <View key={index} style={[styles.step, {backgroundColor: index < steps.done ? color.green : index < steps.done + steps.current ? color.brand : color.control}]}/>)}
  </View>;
}

function Row({row, first, text, language, now, marks, onAnswer, onView}: {
  row: RunRow; first: boolean; text: FusionText; language: Language; now: number; marks: AnswerMarks;
  onAnswer: (row: RunRow) => void; onView: (row: RunRow) => void;
}) {
  const {color} = usePageTheme();
  const phase = answerPhase(marks, row);
  const source = `${row.node || text.thisPhone} · ${row.agent || text.defaultAgent}`;
  const title = typeStyle('runTitle', 'latin');
  const failed = phase === 'failed';
  return <View testID={`fusion-run-row-${row.id}`} style={styles.row}>
    {!first && <View style={[styles.divider, {backgroundColor: color.line}]}/>}
    <StateWord kind={row.kind} text={text}/>
    <Text numberOfLines={1} ellipsizeMode="tail" maxFontSizeMultiplier={CHROME_FONT_SCALE}
      style={[styles.what, {fontFamily: lineFamily('runTitle'), fontSize: title.fontSize, lineHeight: title.lineHeight}]}>
      {failed ? spans({type: 'runTitle', color: color.error, children: text.answerFailed}, 'e')
        : <>{spans({type: 'runMeta', color: color.text3, children: source}, 's')}{GAP}{spans({type: 'runTitle', color: color.text, children: row.title}, 't')}</>}
    </Text>
    {row.action?.kind === 'answer' && <PageButton testID={`fusion-run-answer-${row.id}`} kind="ink" label={row.action.label} busy={phase === 'busy'}
      accessibilityLabel={phase === 'busy' ? text.answering : `${row.action.label}, ${row.title}`} onPress={() => onAnswer(row)}/>}
    {row.action?.kind === 'view' && <PageButton testID={`fusion-run-view-${row.id}`} kind="quiet" label={text.view}
      accessibilityLabel={`${text.view}, ${row.title}`} onPress={() => onView(row)}/>}
    {row.steps && <Steps steps={row.steps} label={fill(text.stepsLabel, {current: Math.min(row.steps.total, row.steps.done + row.steps.current), total: row.steps.total})}/>}
    {row.endedAt !== null && <FText type="runMeta" color={color.text3} chrome numberOfLines={1} style={styles.time}>{resultAge(now, row.endedAt, language)}</FText>}
  </View>;
}

export function FusionRunStrip({folded, total, open, text, language, now, marks, onToggle, onAnswer, onView, onMore}: {
  folded: FoldedRows;
  /** Every row there is, for the card's spoken label. */
  total: number;
  open: boolean;
  text: FusionText;
  language: Language;
  now: number;
  marks: AnswerMarks;
  onToggle: () => void;
  onAnswer: (row: RunRow) => void;
  onView: (row: RunRow) => void;
  onMore: () => void;
}) {
  const {name, color} = usePageTheme();
  if (folded.rows.length === 0) return null;
  const expanded = open && folded.expandable;
  return <Pressable testID="fusion-run-strip" onPress={folded.expandable ? onToggle : undefined} disabled={!folded.expandable} android_disableSound
    accessibilityRole={folded.expandable && Platform.OS !== 'web' ? 'button' : 'none'} accessibilityLabel={fill(text.stripLabel, {count: total})}
    accessibilityHint={folded.expandable ? (expanded ? text.stripCollapse : text.stripExpand) : undefined}
    accessibilityState={folded.expandable ? {expanded} : undefined}
    style={[styles.card, {backgroundColor: color.card, boxShadow: cardShadow(name)}]}>
    {folded.rows.map((row, index) => <Row key={row.id} row={row} first={index === 0} text={text} language={language} now={now} marks={marks}
      onAnswer={onAnswer} onView={onView}/>)}
    {folded.more > 0 && <Pressable testID="fusion-run-more" onPress={onMore} android_disableSound accessibilityRole="button"
      accessibilityLabel={fill(text.more, {count: folded.more})} style={styles.row}>
      <View style={[styles.divider, {backgroundColor: color.line}]}/>
      <FText type="runState" color={color.text2} chrome numberOfLines={1} style={styles.moreLabel}>{fill(text.more, {count: folded.more})}</FText>
      <PageIcon name="chevron_right" size={16} color={color.text3}/>
    </Pressable>}
  </Pressable>;
}

const styles = StyleSheet.create({
  card: {borderRadius: spec.radius, paddingVertical: spec.paddingY, paddingHorizontal: spec.paddingX},
  row: {flexDirection: 'row', alignItems: 'center', gap: spec.rowGap, minHeight: spec.rowMinHeight, paddingVertical: spec.rowPaddingY, paddingHorizontal: spec.rowPaddingX},
  // On the row's top edge, outside it (board `.run-r+.run-r{box-shadow:0 -1px 0 var(--line)}`): it takes no height.
  divider: {position: 'absolute', left: 0, right: 0, top: -spec.divider, height: spec.divider},
  state: {flexDirection: 'row', alignItems: 'center', gap: STATE_DOT_GAP, flexShrink: 0},
  dot: {width: spec.dot, height: spec.dot, borderRadius: spec.dot / 2},
  what: {flex: 1, minWidth: 0, includeFontPadding: false, textAlignVertical: 'center'},
  steps: {flexDirection: 'row', width: spec.stepsWidth, gap: spec.stepGap, flexShrink: 0},
  step: {flex: 1, height: spec.stepHeight, borderRadius: spec.stepHeight / 2},
  time: {flexShrink: 0},
  moreLabel: {flex: 1, minWidth: 0},
});
