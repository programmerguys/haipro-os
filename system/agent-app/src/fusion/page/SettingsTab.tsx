// SPDX-License-Identifier: Apache-2.0
/**
 * The Settings tab (board `.met` / `.set`, contract §3.6): who may interrupt me. Two counts for today, the owner's
 * rules with a switch each, what happens to everything no rule names, the notch's hourly budget, whether long tasks
 * reach the notch, and the wake word. Everything comes from `fusion/rules/get` and goes back through
 * `fusion/rules/set`, one change at a time (src/fusion/rules.ts).
 *
 * A change shows at once. When the broker refuses it the control goes back and one line under the cards says why;
 * there is no dialog. A control this phone cannot change is drawn, dimmed, with the reason in place of its subtitle:
 * it is never a switch that does nothing.
 */
import React, {useCallback, useEffect, useReducer, useRef, useState} from 'react';
import {Platform, ScrollView, StyleSheet, View} from 'react-native';
import Svg, {Circle, Defs, Pattern, Rect} from 'react-native-svg';
import {AgentGatewayError} from '../../native/agent';
import {fill, type FusionText} from '../../i18n/fusion';
import {fusionCall} from '../actions';
import {
  HOUR_LIMIT_CHOICES, REST_PRESETS, RULES_LOADING, changeAllowed, changeArgs, fusionGroupAbsent, notchSettings, parseRules, reduceRules,
  type RestPreset, type RuleMode, type RulesChange, type RulesModel, type RulesState,
} from '../rules';
import {fusionTokens} from '../tokens';
import {LcdNumber} from './LcdNumber';
import {BODY_TOP, METRIC_UNIT_BELOW, METRIC_VALUE, SETTINGS_BLOCK_GAP, SETTINGS_HEAD_PADDING, SETTINGS_ROW, boxShadow, lcdLayout, metricText} from './pageLayout';
import {FText, PageButton, PageSwitch, PressScale, usePageTheme} from './pageTheme';

const spec = fusionTokens.size.settings;
const page = fusionTokens.size.page;
const decorative = Platform.OS === 'web' ? {'aria-hidden': true} : {accessibilityElementsHidden: true, importantForAccessibility: 'no' as const};

/** The tile's dot ground (board `radial-gradient(var(--lcd) .8px, transparent 1.1px)` every 4.5 dp), one SVG pattern. */
function LcdGround({width, height, color}: {width: number; height: number; color: string}) {
  if (!(width > 0 && height > 0)) return null;
  // Between the gradient's solid 0.8 dp and its clear 1.1 dp edge.
  const radius = spec.lcdDot + 0.15;
  return <View pointerEvents="none" style={StyleSheet.absoluteFill} {...decorative}>
    <Svg width={width} height={height}>
      <Defs>
        <Pattern id="fusion-lcd" x={0} y={0} width={spec.lcdPitch} height={spec.lcdPitch} patternUnits="userSpaceOnUse">
          <Circle cx={spec.lcdPitch / 2} cy={spec.lcdPitch / 2} r={radius} fill={color}/>
        </Pattern>
      </Defs>
      <Rect x={0} y={0} width={width} height={height} fill="url(#fusion-lcd)"/>
    </Svg>
  </View>;
}

function Metric({label, value, unit, testID}: {label: string; value: number; unit: string; testID: string}) {
  const {name, color} = usePageTheme();
  const [box, setBox] = useState({width: 0, height: 0});
  const digits = metricText(value);
  const numeral = fusionTokens.type.metricNum.size;
  const layout = lcdLayout(digits, numeral);
  return <View testID={testID} accessible accessibilityLabel={`${label} ${digits} ${unit}`}
    onLayout={event => setBox({width: event.nativeEvent.layout.width, height: event.nativeEvent.layout.height})}
    style={[styles.metric, {backgroundColor: color.card, boxShadow: boxShadow(fusionTokens.shadow[name].card)}]}>
    <LcdGround width={box.width} height={box.height} color={color.lcd}/>
    <FText type="metricLabel" color={color.text3} numberOfLines={1}>{label}</FText>
    <View style={styles.metricValue}>
      <LcdNumber value={digits} size={numeral} color={color.text}/>
      {/* The unit rests on the digits' baseline, as the board's `align-items: baseline` does. */}
      <FText type="metricUnit" color={color.text2} numberOfLines={1} style={{marginBottom: Math.max(0, layout.height - layout.baseline - METRIC_UNIT_BELOW)}}>{unit}</FText>
    </View>
  </View>;
}

function Group({head, testID, children}: {head?: string; testID: string; children: React.ReactNode}) {
  const {name, color} = usePageTheme();
  return <View testID={testID} style={[styles.group, {backgroundColor: color.card, boxShadow: boxShadow(fusionTokens.shadow[name].card)}]}>
    {!!head && <FText type="setHead" color={color.text3} accessibilityRole="header" numberOfLines={1} style={styles.groupHead}>{head}</FText>}
    {children}
  </View>;
}

function RowText({title, sub, dim}: {title: string; sub?: string; dim?: boolean}) {
  const {color} = usePageTheme();
  return <View style={[styles.rowText, dim && styles.dim]}>
    <FText type="setRow" color={color.text}>{title}</FText>
    {!!sub && <FText type="setSub" color={color.text3}>{sub}</FText>}
  </View>;
}

/** A row with a switch: the whole row is the control. */
function SwitchRow({first, title, sub, on, enabled, testID, onChange}: {
  first: boolean; title: string; sub?: string; on: boolean; enabled: boolean; testID: string; onChange: (next: boolean) => void;
}) {
  const {color} = usePageTheme();
  return <View>
    {!first && <View style={[styles.divider, {backgroundColor: color.line}]}/>}
    <PressScale testID={testID} onPress={enabled ? () => onChange(!on) : undefined} disabled={!enabled} accessibilityRole="switch"
      accessibilityLabel={sub ? `${title}, ${sub}` : title} accessibilityState={{checked: on, disabled: !enabled}} style={styles.row}>
      <RowText title={title} sub={sub} dim={!enabled}/>
      <PageSwitch on={on} disabled={!enabled}/>
    </PressScale>
  </View>;
}

/** A row with a value: a tap opens its choices in place, under the row; picking one closes them. */
function ChoiceRow<T extends string | number>({first, title, sub, value, enabled, open, choices, selected, text, testID, onToggle, onChoose}: {
  first: boolean; title: string; sub?: string; value: string; enabled: boolean; open: boolean;
  choices: readonly {key: T; label: string}[]; selected: T | null; text: FusionText; testID: string;
  onToggle: () => void; onChoose: (key: T) => void;
}) {
  const {color} = usePageTheme();
  return <View>
    {!first && <View style={[styles.divider, {backgroundColor: color.line}]}/>}
    <PressScale testID={testID} onPress={enabled ? onToggle : undefined} disabled={!enabled} accessibilityRole="button"
      accessibilityLabel={`${title}, ${value}`} accessibilityHint={enabled ? text.choose : undefined}
      accessibilityState={{expanded: open, disabled: !enabled}} style={styles.row}>
      <RowText title={title} sub={sub} dim={!enabled}/>
      <FText type="setValue" color={color.text2} numberOfLines={1} style={!enabled && styles.dim}>{value}</FText>
    </PressScale>
    {open && enabled && <View style={styles.choices}>
      {choices.map(choice => <PageButton key={String(choice.key)} testID={`${testID}-${choice.key}`} kind={choice.key === selected ? 'ink' : 'quiet'}
        label={choice.label} onPress={() => onChoose(choice.key)}/>)}
    </View>}
  </View>;
}

const modeText = (mode: RuleMode, text: FusionText): string =>
  mode === 'wake_agent' ? text.modeWake : mode === 'inject_only' ? text.modeInject : mode === 'record' ? text.modeRecord : text.modeDrop;
const presetLabel = (preset: RestPreset | 'custom', text: FusionText): string =>
  preset === 'silent' ? text.presetSilent : preset === 'context' ? text.presetContext : preset === 'wake' ? text.presetWake : text.presetCustom;
const presetSub = (preset: RestPreset | 'custom', text: FusionText): string =>
  preset === 'silent' ? text.presetSilentSub : preset === 'context' ? text.presetContextSub : preset === 'wake' ? text.presetWakeSub : text.presetCustomSub;
export const budgetLabel = (limit: number, text: FusionText): string =>
  limit === 0 ? text.budgetNone : limit === 1 ? text.budgetOne : fill(text.budgetValue, {count: limit});

export function SettingsTabView({state, text, bottom, onChange, onTellTaku}: {
  state: RulesState;
  text: FusionText;
  bottom: number;
  onChange: (change: RulesChange) => void;
  /** "No rules yet. Tell Taku one": back to the chat. */
  onTellTaku: () => void;
}) {
  const {color} = usePageTheme();
  const [open, setOpen] = useState<'rest' | 'budget' | null>(null);
  const model: RulesModel | null = state.shown;
  const toggle = (which: 'rest' | 'budget') => setOpen(current => current === which ? null : which);
  if (!model) {
    return <ScrollView testID="fusion-settings" style={styles.fill} contentContainerStyle={[styles.content, {paddingBottom: bottom}]}>
      {state.status === 'absent' && <View style={styles.note}><FText type="setSub" color={color.text3}>{text.settingsAbsent}</FText></View>}
    </ScrollView>;
  }
  const seconds = model.longTasks.afterMs !== null ? Math.round(model.longTasks.afterMs / 1000) : null;
  // The notch's two settings say what this phone really does: changeable, shown as the notch uses them, or not there.
  const notch = notchSettings(model);
  const budgetSub = model.budget.writable ? text.budgetSub : notch === 'absent' ? text.notchAbsent : text.budgetFixed;
  const longSub = notch === 'absent' ? text.notchAbsent
    : model.longTasks.writable ? (seconds !== null ? fill(text.longTasksSub, {seconds}) : text.longTasksSubPlain)
      : seconds !== null ? fill(text.longTasksFixed, {seconds}) : text.longTasksFixedPlain;
  return <ScrollView testID="fusion-settings" style={styles.fill} contentContainerStyle={[styles.content, {paddingBottom: bottom}]} showsVerticalScrollIndicator={false}>
    {model.today && <View style={styles.metrics}>
      <Metric testID="fusion-metric-released" label={text.metricReleased} value={model.today.released} unit={text.metricReleasedUnit}/>
      <Metric testID="fusion-metric-silenced" label={text.metricSilenced} value={model.today.silenced} unit={text.metricSilencedUnit}/>
    </View>}
    {model.available && <Group testID="fusion-group-rules" head={text.rulesHead}>
      {model.rules.map((rule, index) => <SwitchRow key={rule.id} testID={`fusion-rule-${rule.id}`} first={index === 0} title={rule.label}
        sub={modeText(rule.mode, text)} on={rule.enabled} enabled onChange={enabled => onChange({kind: 'rule', id: rule.id, enabled})}/>)}
      {model.rules.length === 0 && <PressScale testID="fusion-rules-none" onPress={onTellTaku} accessibilityRole="button" accessibilityLabel={text.rulesNone} style={styles.row}>
        <View style={styles.rowText}><FText type="setSub" color={color.text3}>{text.rulesNone}</FText></View>
      </PressScale>}
      <ChoiceRow testID="fusion-rest" first={false} title={text.restTitle} sub={presetSub(model.rest, text)} value={presetLabel(model.rest, text)} enabled
        open={open === 'rest'} text={text} selected={model.rest === 'custom' ? null : model.rest}
        choices={REST_PRESETS.map(preset => ({key: preset, label: presetLabel(preset, text)}))}
        onToggle={() => toggle('rest')} onChoose={preset => { setOpen(null); if (preset !== model.rest) onChange({kind: 'rest', preset}); }}/>
    </Group>}
    <Group testID="fusion-group-notch">
      <ChoiceRow testID="fusion-budget" first title={text.budgetTitle} sub={budgetSub}
        value={budgetLabel(model.budget.hourLimit, text)} enabled={model.budget.writable} open={open === 'budget'} text={text} selected={model.budget.hourLimit}
        choices={HOUR_LIMIT_CHOICES.map(limit => ({key: limit, label: budgetLabel(limit, text)}))}
        onToggle={() => toggle('budget')} onChoose={value => { setOpen(null); if (value !== model.budget.hourLimit) onChange({kind: 'hourLimit', value}); }}/>
      <SwitchRow testID="fusion-long-tasks" first={false} title={text.longTasksTitle} sub={longSub}
        on={model.longTasks.enabled && notch !== 'absent'} enabled={model.longTasks.writable}
        onChange={enabled => onChange({kind: 'longTasks', enabled})}/>
      <SwitchRow testID="fusion-wake-word" first={false} title={text.wakeWordTitle} sub={model.wakeWord.writable ? undefined : text.wakeWordAbsent}
        on={model.wakeWord.enabled && model.wakeWord.writable} enabled={model.wakeWord.writable}
        onChange={enabled => onChange({kind: 'wakeWord', enabled})}/>
    </Group>
    {state.failure && <View testID="fusion-settings-failure" accessibilityLiveRegion="polite" style={styles.note}>
      <FText type="setSub" color={color.error}>{text[state.failure]}</FText>
    </View>}
  </ScrollView>;
}

const codeOf = (error: unknown): string => error instanceof AgentGatewayError ? error.code : '';
/** How long the one line that says why a change went back stays. */
const FAILURE_MS = 4_000;

/**
 * The tab bound to the broker. It reads when it opens and again when [refreshKey] changes (the snapshot's budget
 * moved while the tab is up); it holds no listener and no timer of its own beyond the failure line's.
 */
export function SettingsTab({text, bottom, refreshKey, onTellTaku}: {text: FusionText; bottom: number; refreshKey: string; onTellTaku: () => void}) {
  const [state, dispatch] = useReducer(reduceRules, RULES_LOADING);
  const alive = useRef(true);
  useEffect(() => { alive.current = true; return () => { alive.current = false; }; }, []);
  useEffect(() => {
    let current = true;
    fusionCall('rules/get').then(answer => {
      if (!current) return;
      const model = parseRules(answer);
      dispatch(model ? {type: 'loaded', model} : {type: 'absent'});
    }).catch(() => { if (current) dispatch({type: 'absent'}); });
    return () => { current = false; };
  }, [refreshKey]);
  useEffect(() => {
    if (!state.failure) return;
    const timer = setTimeout(() => dispatch({type: 'dismiss'}), FAILURE_MS);
    return () => clearTimeout(timer);
  }, [state.failure]);
  const held = state.held, busy = state.pending !== null;
  const onChange = useCallback((change: RulesChange) => {
    // One change at a time: the reducer ignores a second one too, so nothing is sent that the screen does not show.
    if (!held || busy || !changeAllowed(held, change)) return;
    dispatch({type: 'change', change});
    fusionCall('rules/set', changeArgs(change, held.revision)).then(answer => {
      if (alive.current) dispatch({type: 'saved', model: parseRules(answer)});
    }).catch(error => {
      if (!alive.current) return;
      const code = codeOf(error);
      dispatch({type: 'refused', code});
      // Changed elsewhere, or the group went away: show what the broker holds now.
      if (!fusionGroupAbsent(code)) {
        fusionCall('rules/get').then(answer => { const model = parseRules(answer); if (alive.current && model) dispatch({type: 'loaded', model}); }).catch(() => {});
      }
    });
  }, [held, busy]);
  return <SettingsTabView state={state} text={text} bottom={bottom} onChange={onChange} onTellTaku={onTellTaku}/>;
}

const styles = StyleSheet.create({
  fill: {flex: 1},
  content: {paddingHorizontal: page.sideInset, paddingTop: BODY_TOP},
  metrics: {flexDirection: 'row', gap: spec.countGap, marginBottom: SETTINGS_BLOCK_GAP},
  metric: {flex: 1, minWidth: 0, borderRadius: spec.countRadius, paddingVertical: spec.countPaddingY, paddingHorizontal: spec.countPaddingX, overflow: 'hidden'},
  metricValue: {flexDirection: 'row', alignItems: 'flex-end', gap: METRIC_VALUE.gap, marginTop: METRIC_VALUE.top},
  group: {borderRadius: spec.groupRadius, paddingVertical: spec.groupPaddingY, paddingHorizontal: spec.groupPaddingX, marginBottom: SETTINGS_BLOCK_GAP},
  groupHead: {paddingTop: SETTINGS_HEAD_PADDING.top, paddingBottom: SETTINGS_HEAD_PADDING.bottom},
  row: {flexDirection: 'row', alignItems: 'center', gap: SETTINGS_ROW.gap, minHeight: spec.rowMinHeight, paddingVertical: SETTINGS_ROW.paddingY},
  rowText: {flex: 1, minWidth: 0},
  // On the row's top edge, outside it and taking no height (board `.set-r+.set-r{box-shadow:0 -1px 0 var(--line)}`).
  divider: {position: 'absolute', left: 0, right: 0, top: -1, height: 1},
  dim: {opacity: 0.48},
  choices: {flexDirection: 'row', flexWrap: 'wrap', gap: 8, paddingBottom: 12},
  note: {paddingHorizontal: 4, paddingVertical: 6},
});
