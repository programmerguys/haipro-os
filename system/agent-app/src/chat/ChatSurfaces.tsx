import React, {useMemo, useState, type ReactNode} from 'react';
import {Pressable, StyleSheet, Text, View, useWindowDimensions} from 'react-native';
import Svg, {Defs, LinearGradient, Path, Rect, Stop} from 'react-native-svg';
import {assistantBubbleMaxWidth, chatColors, chatMetrics, chatType, themedStyles} from './chatTheme';
import {RIM_BANDS, rimSegments} from './glassRim';
import {chatText, type ChatTextKey} from './chatText';

/**
 * Figma 300:677 / 300:686: hug the reply, leaving 48dp at the opposite edge. Its content is sized to fit
 * (`assistantBubbleContentWidth`, which inline chips are bounded by); the clip is the last guard that nothing drawn
 * inside a reply ever crosses its edge.
 */
export function AssistantBubble({children}: {children: ReactNode}) {
  const {width} = useWindowDimensions();
  return <View style={[styles.bubble, {maxWidth: assistantBubbleMaxWidth(width)}]}>{children}</View>;
}

const quickStarts: readonly (readonly [label: ChatTextKey, prompt: ChatTextKey])[] = [
  ['quickTicket', 'quickTicketPrompt'], ['quickWeek', 'quickWeekPrompt'],
  ['quickMessage', 'quickMessagePrompt'], ['quickResearch', 'quickResearchPrompt'],
];

/**
 * The quick starts under TAKU's greeting in an empty conversation (Zile's wireframe): quiet
 * capsules in the reply's own tone. One hands the composer an opening line to finish.
 */
export function QuickStarts({language, onStart}: {language: 'en' | 'zh'; onStart: (prompt: string) => void}) {
  const t = chatText(language);
  return <View testID="quick-starts" style={styles.quickStarts}>
    {quickStarts.map(([label, prompt]) => <Pressable key={label} testID={`quick-start-${label}`} accessibilityRole="button" accessibilityLabel={t(label)}
      onPress={() => onStart(t(prompt))} style={({pressed}) => [styles.quickStart, pressed && styles.quickStartPressed]}>
      <Text numberOfLines={1} style={[chatType.bodyMdMedium(language === 'zh'), styles.quickStartText]}>{t(label)}</Text>
    </Pressable>)}
  </View>;
}

/**
 * The Figma GLASS edge over the translucent fill (glassRim.ts): an angled highlight, brightest where
 * the outline faces the upper-left light and fainter where it faces away, in bands that fade
 * within 1 dp of the edge; and the body's faint lower-right lift, the trace of its
 * refraction. Composer, title-row buttons, menus, dialogs and fields share it; [radius] follows
 * their corners.
 */
export function GlassRim({radius}: {radius: number}) {
  const [size, setSize] = useState({width: 0, height: 0});
  const {width, height} = size;
  const bands = useMemo(() => width > 0 ? RIM_BANDS.flatMap(band =>
    rimSegments(width, height, radius, band.inset, band.share).map(segment => ({...segment, width: band.width}))) : [],
  [width, height, radius]);
  const corner = Math.max(0, Math.min(radius, width / 2, height / 2));
  return <View pointerEvents="none" style={StyleSheet.absoluteFill} onLayout={e => setSize(e.nativeEvent.layout)}>
    {width > 0 && <Svg width={width} height={height}>
      <Defs><LinearGradient id="glass-body" x1="0%" y1="0%" x2="100%" y2="100%">
        <Stop offset="0" stopColor="#FFFFFF" stopOpacity={0}/>
        <Stop offset="1" stopColor="#FFFFFF" stopOpacity={GLASS_BODY_LIFT}/>
      </LinearGradient></Defs>
      <Rect width={width} height={height} rx={corner} fill="url(#glass-body)"/>
      {bands.map((band, index) => <Path key={index} d={band.d} fill="none" stroke="#FFFFFF" strokeOpacity={band.alpha}
        strokeWidth={band.width} strokeLinecap="butt"/>)}
    </Svg>}
  </View>;
}

/** The lower-right corner of the glass body is this much whiter than the upper-left (12× render: ~5 levels on #202020). */
const GLASS_BODY_LIFT = 0.025;

/** The composer's rim: the one-line pill, or Rounded/3xl once it holds several lines. */
export function ComposerGlassRim({multiline}: {multiline: boolean}) {
  return <GlassRim radius={multiline ? 24 : 32}/>;
}

const styles = themedStyles(() => StyleSheet.create({
  bubble: {alignSelf: 'flex-start', backgroundColor: chatColors.assistantBubble, borderRadius: 16,
    borderBottomLeftRadius: 4, padding: chatMetrics.bubblePadding, gap: 8, overflow: 'hidden'},
  quickStarts: {flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  quickStart: {height: 38, borderRadius: 19, paddingHorizontal: 14, alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.assistantBubble},
  quickStartPressed: {opacity: 0.7},
  quickStartText: {color: chatColors.textPrimary, fontSize: 13, lineHeight: 18},
}));
