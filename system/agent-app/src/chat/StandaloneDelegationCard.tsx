/**
 * A standalone delegation card: one dispatch of work to one of the owner's computers, as its own item in the
 * conversation's timeline (between messages, never inside a reply; model/delegationTimeline places it). It reads,
 * top to bottom:
 *
 *  1. Who and where: the computer (its glyph, its number in a small disc, its name), the agent family's mark with the
 *     model ("Claude Opus 5.5"), and at the right how it stands: a breathing dot with a ticking clock while it runs
 *     (`Running · 1m 24s`), a tick with its total time once done (`Took 2m 18s`), a ring and the time when it failed.
 *  2. The task's title, when it has one (no empty line otherwise).
 *  3. The prompt it was given, at most three lines, behind a thin left rule.
 *  4. One quiet line: the turn, the latest step while it runs, and "View run ›". A tap opens the run sheet.
 *
 * The marks are drawn here as abstract geometric glyphs in each family's colour (a tapered starburst, a four-point
 * sparkle, a six-petal rosette, a T3 monogram), never the vendors' artwork.
 */
import React, {memo, useEffect, useState} from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';
import Svg, {Circle, Path, Rect} from 'react-native-svg';
import {friendlyModel, isOpen, modelLabel, type Delegation} from '../model/delegation';
import {brandName, cardTime, providerBrand, type CardComputer, type ProviderBrand} from '../model/delegationTimeline';
import {delegationTextFor} from '../i18n/delegation';
import {containsChinese} from '../theme';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {OutcomeGlyph, PulseDot, withAlpha} from './DelegationCard';
import {DeviceIcon} from './TaskGlyphs';

type Language = 'en' | 'zh';

const hidden = {accessibilityElementsHidden: true, importantForAccessibility: 'no-hide-descendants' as const};

export const brandColor = (brand: ProviderBrand): string => brand === 'claude' ? chatColors.markClaude
  : brand === 'gemini' ? chatColors.markGemini : brand === 'openai' ? chatColors.markCodex
    : brand === 't3' ? chatColors.textPrimary : chatColors.textTertiary;

/** Twelve tapered rays around a small hub, alternating long and short. */
const STARBURST = (() => {
  const parts: string[] = [];
  const point = (radius: number, angle: number) => `${(12 + radius * Math.cos(angle)).toFixed(2)} ${(12 + radius * Math.sin(angle)).toFixed(2)}`;
  for (let i = 0; i < 12; i++) {
    const angle = (i / 12) * Math.PI * 2 - Math.PI / 2;
    const outer = i % 2 ? 8 : 11, half = 0.27;
    parts.push(`M${point(2.2, angle - half)}L${point(outer, angle)}L${point(2.2, angle + half)}Z`);
  }
  return parts.join('');
})();

/** Six petals around the centre, each a circle through the middle: a rosette. */
const ROSETTE = Array.from({length: 6}, (_, i) => {
  const angle = (i / 6) * Math.PI * 2;
  return {cx: 12 + 4.1 * Math.cos(angle), cy: 12 + 4.1 * Math.sin(angle)};
});

/** The agent family's mark on a soft tile of its own colour. */
export function ProviderLogo({brand, size = 18}: {brand: ProviderBrand; size?: number}) {
  const color = brandColor(brand);
  const glyph = Math.round(size * 0.84);
  // A soft tile of the family's colour; an ink that is not a plain hex (T3's, the agent's) sits on the control fill.
  const tile = /^#[0-9a-f]{6}$/i.test(color) ? withAlpha(color, 0.16) : chatColors.fillControl;
  return <View testID={`provider-logo-${brand}`} style={[styles.logo, {width: size, height: size, borderRadius: size * 0.28, backgroundColor: tile}]}>
    <Svg width={glyph} height={glyph} viewBox="0 0 24 24" {...hidden}>
      {brand === 'claude' ? <><Path d={STARBURST} fill={color}/><Circle cx={12} cy={12} r={2.8} fill={color}/></>
        : brand === 'gemini' ? <><Path d="M12 2.5c.8 5 4.5 8.7 9.5 9.5-5 .8-8.7 4.5-9.5 9.5-.8-5-4.5-8.7-9.5-9.5 5-.8 8.7-4.5 9.5-9.5Z" fill={color}/>
          <Path d="M12 8.6c.3 1.8 1.6 3.1 3.4 3.4-1.8.3-3.1 1.6-3.4 3.4-.3-1.8-1.6-3.1-3.4-3.4 1.8-.3 3.1-1.6 3.4-3.4Z" fill={chatColors.assistantBubble} opacity={0.55}/></>
          : brand === 'openai' ? <>{ROSETTE.map((petal, i) => <Circle key={i} cx={petal.cx} cy={petal.cy} r={4.6} stroke={color} strokeWidth={1.6} fill="none"/>)}</>
            : brand === 't3' ? <><Rect x={2.5} y={4} width={19} height={16} rx={4} stroke={color} strokeWidth={1.7} fill="none"/>
              <Path d="M6.2 9h6M9.2 9v6.8M14.4 9h3.8l-2.3 2.7c1.5 0 2.5.9 2.5 2.1 0 1.3-1 2.1-2.4 2.1-.9 0-1.6-.3-2-.9" stroke={color} strokeWidth={1.7} strokeLinecap="round" strokeLinejoin="round" fill="none"/></>
              : <Circle cx={12} cy={12} r={6.5} stroke={color} strokeWidth={2.2} fill="none"/>}
    </Svg>
  </View>;
}

/** The computer: its glyph, its number in a small disc (none when unknown), its name. */
export function ComputerTag({computer, language}: {computer: CardComputer; language: Language}) {
  const t = delegationTextFor(language).card;
  return <View testID="standalone-computer" accessible accessibilityLabel={t.computer(computer.number, computer.label)} style={styles.computer}>
    <DeviceIcon kind={computer.kind} size={16} color={chatColors.textSecondary}/>
    {computer.number > 0 && <View testID="standalone-computer-number" style={styles.disc}>
      <Text allowFontScaling={false} style={styles.discText}>{computer.number}</Text>
    </View>}
    <Text numberOfLines={1} style={[chatType.bodySmMedium(containsChinese(computer.label)), styles.computerName]}>{computer.label}</Text>
  </View>;
}

/** The right of the top row: how the run stands and how long it has taken. */
export function statusLine(delegation: Delegation, now: number, language: Language): string {
  const t = delegationTextFor(language).card;
  const time = cardTime(delegation, now, language);
  const word = delegation.status === 'running' ? t.running : delegation.status === 'queued' ? t.queued
    : delegation.status === 'completed' ? t.took : delegation.status === 'failed' ? t.failed : t.cancelled;
  if (!time) return word;
  return delegation.status === 'completed' ? `${word} ${time}` : `${word} · ${time}`;
}

export interface StandaloneDelegationCardViewProps {
  delegation: Delegation;
  computer: CardComputer | null;
  language: Language;
  /** The clock the running time reads (ms). */
  now: number;
  onOpen?: (delegation: Delegation) => void;
}

/** The card itself, free of state. */
export function StandaloneDelegationCardView({delegation, computer, language, now, onOpen}: StandaloneDelegationCardViewProps) {
  const t = delegationTextFor(language);
  const open = isOpen(delegation.status);
  const brand = providerBrand(delegation);
  // "Claude Opus 5.5", "Gemini 4 Neon", "GPT-6.2": a GPT or o-series name already says whose it is.
  const friendly = friendlyModel(delegation.model);
  const model = !friendly ? brandName[brand] : /^(GPT|o\d)/.test(friendly) ? friendly : modelLabel(delegation);
  const status = statusLine(delegation, now, language);
  const prompt = delegation.prompt ?? '';
  const title = delegation.title && delegation.title !== prompt ? delegation.title : '';
  const zh = language === 'zh';
  const footer = [delegation.turn > 1 ? t.turn(delegation.turn) : '', open && delegation.progress ? delegation.progress : ''].filter(Boolean).join(' · ');
  const label = [computer ? t.card.computer(computer.number, computer.label) : '', model, status, title, prompt && `${t.card.prompt}: ${prompt}`]
    .filter(Boolean).join(', ');
  return <Pressable testID={`standalone-delegation-${delegation.taskId}`} onPress={() => onOpen?.(delegation)} disabled={!onOpen}
    accessibilityRole="button" accessibilityLabel={label} accessibilityHint={t.card.openHint} accessibilityState={{busy: open}}
    style={({pressed}) => [styles.card, pressed && styles.pressed]}>
    <View style={styles.head}>
      {computer && <ComputerTag computer={computer} language={language}/>}
      <View testID="standalone-provider" style={styles.provider}>
        <ProviderLogo brand={brand}/>
        <Text testID="standalone-model" numberOfLines={1} style={[chatType.bodySmMedium(false), styles.model]}>{model}</Text>
      </View>
      <View style={styles.spacer}/>
      <View style={styles.state}>
        {open ? <PulseDot color={delegation.status === 'queued' ? chatColors.textTertiary : chatColors.statusProgress}/> : <OutcomeGlyph status={delegation.status}/>}
        <Text testID="standalone-time" numberOfLines={1} style={[chatType.bodySmMedium(zh), styles.time, open ? styles.timeLive
          : delegation.status === 'failed' ? styles.timeFailed : styles.timeDone]}>{status}</Text>
      </View>
    </View>
    {!!title && <Text testID="standalone-title" numberOfLines={2} style={[chatType.bodyMdMedium(containsChinese(title)), styles.title]}>{title}</Text>}
    {!!prompt && <View testID="standalone-prompt" style={styles.prompt}>
      <Text testID="standalone-prompt-text" numberOfLines={3} style={[chatType.bodySm(containsChinese(prompt)), styles.promptText]}>{prompt}</Text>
    </View>}
    <View style={styles.foot}>
      {!!footer && <Text testID="standalone-footer" numberOfLines={1} style={[chatType.bodySm(zh || containsChinese(footer)), styles.footText, styles.footLead]}>{footer}</Text>}
      {!footer && <View style={styles.spacer}/>}
      <Text numberOfLines={1} style={[chatType.bodySm(zh), styles.footText, styles.footLink]}>{`${t.card.viewRun} ›`}</Text>
    </View>
  </Pressable>;
}

/** [fixed] when given, else the device clock, ticking every second while [ticking] (first tick at once, so a remounted card is never stale). */
function useSecondClock(ticking: boolean, fixed?: number): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (fixed !== undefined || !ticking) return;
    const first = setTimeout(() => setNow(Date.now()), 0);
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => { clearTimeout(first); clearInterval(timer); };
  }, [ticking, fixed]);
  return fixed ?? now;
}

/** A live card: its clock ticks every second while the run is open ([now] fixes it, for the gallery and tests). */
export const StandaloneDelegationCard = memo(function StandaloneDelegationCard({delegation, computer, language, now: fixedNow, onOpen}:
  Omit<StandaloneDelegationCardViewProps, 'now'> & {now?: number}) {
  const now = useSecondClock(isOpen(delegation.status), fixedNow);
  return <StandaloneDelegationCardView delegation={delegation} computer={computer} language={language} now={now} onOpen={onOpen}/>;
});

/** Several cards in a row of the timeline (one slot between two messages), oldest first. */
export function StandaloneDelegationList({delegations, computerOf, language, now, onOpen}: {
  delegations: readonly Delegation[]; computerOf: (delegation: Delegation) => CardComputer | null; language: Language; now?: number;
  onOpen?: (delegation: Delegation) => void;
}) {
  if (!delegations.length) return null;
  return <View testID="standalone-delegations" style={styles.list}>
    {delegations.map(delegation => <StandaloneDelegationCard key={delegation.taskId} delegation={delegation} computer={computerOf(delegation)}
      language={language} now={now} onOpen={onOpen}/>)}
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  list: {gap: 8, alignSelf: 'stretch'},
  card: {alignSelf: 'stretch', borderRadius: 16, borderWidth: StyleSheet.hairlineWidth * 2, borderColor: chatColors.cardOutline,
    backgroundColor: chatColors.assistantBubble, paddingHorizontal: 12, paddingTop: 10, paddingBottom: 9, gap: 6},
  pressed: {opacity: 0.72},
  head: {flexDirection: 'row', alignItems: 'center', gap: 8, minHeight: 22},
  computer: {flexDirection: 'row', alignItems: 'center', gap: 4, flexShrink: 1, maxWidth: '40%'},
  disc: {minWidth: 14, height: 14, borderRadius: 7, paddingHorizontal: 3, alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.pill},
  discText: {color: chatColors.pillText, fontSize: 9, lineHeight: 12, fontWeight: '700', fontVariant: ['tabular-nums']},
  computerName: {color: chatColors.textPrimary, flexShrink: 1},
  provider: {flexDirection: 'row', alignItems: 'center', gap: 5, flexShrink: 1, minWidth: 0},
  logo: {alignItems: 'center', justifyContent: 'center'},
  model: {color: chatColors.textSecondary, flexShrink: 1},
  spacer: {flex: 1},
  state: {flexDirection: 'row', alignItems: 'center', gap: 5, flexShrink: 0},
  time: {fontVariant: ['tabular-nums']},
  timeLive: {color: chatColors.textPrimary},
  timeDone: {color: chatColors.textSecondary},
  timeFailed: {color: chatColors.statusFailed},
  title: {color: chatColors.textPrimary},
  prompt: {borderLeftWidth: 2, borderLeftColor: chatColors.cardOutline, paddingLeft: 8, paddingVertical: 1},
  promptText: {color: chatColors.textSecondary},
  foot: {flexDirection: 'row', alignItems: 'center', gap: 8},
  footText: {color: chatColors.textTertiary},
  footLead: {flex: 1},
  footLink: {flexShrink: 0},
}));
