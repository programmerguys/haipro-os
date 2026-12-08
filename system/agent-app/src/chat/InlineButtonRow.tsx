/**
 * One row of inline micro-buttons inside a reply bubble (see inlineButtons.ts for the syntax).
 * Restrained micro-cards that wrap cleanly across narrow bubbles: a solid high-contrast primary
 * (the chat's ink/paper pill pair), a soft translucent secondary with a delicate hairline rim, a
 * quiet settled sent state with a vertically aligned ✓, and a subtle ↗ cue on external links.
 * A web button opens the page in the browser; a prompt button sends its instruction to the open
 * conversation once, shows it is sending, then stays marked as sent. A failed send returns the
 * button for another try.
 */
import React, {createContext, memo, useContext, useReducer} from 'react';
import {Linking, Pressable, StyleSheet, Text, View} from 'react-native';
import {containsChinese} from '../theme';
import {chatColors, chatMetrics, chatType, getChatAppearance, themedStyles} from './chatTheme';
import {PromptLatch, pressPrompt, safeButtonUrl, type InlineButton} from './inlineButtons';

/** Sends a prompt button's instruction to the open conversation; resolves true once accepted. */
export type InlinePromptSender = (prompt: string) => Promise<boolean>;
export const InlinePromptContext = createContext<InlinePromptSender | null>(null);

/** Sent state outlives a row's remount (a reply scrolled away and back keeps its ✓). */
const latch = new PromptLatch();

/**
 * Extra breathing room when a row sits at the top or bottom edge of AssistantBubble (padding 8 dp):
 * bordered controls have hard visual edges (unlike text, which carries ~4 dp of line-height air),
 * so 4 dp brings the button border to 12 dp from the bubble edge — matching the 12 dp reply rhythm.
 */
export const INLINE_BUTTON_EDGE_BREATHING = 4;

export interface InlineButtonRowProps {
  buttons: InlineButton[];
  scope: string;
  /** True when the row is the first segment in the bubble (no prose above it). */
  first?: boolean;
  /** True when the row is the last segment in the bubble (no prose below it). */
  last?: boolean;
  /** True when immediately preceded by another button row, avoiding double 12+12 dp gaps. */
  afterButtons?: boolean;
}

export const InlineButtonRow = memo(function InlineButtonRow({
  buttons,
  scope,
  first = false,
  last = false,
  afterButtons = false,
}: InlineButtonRowProps) {
  const send = useContext(InlinePromptContext);
  const [, changed] = useReducer((n: number) => n + 1, 0);
  return <View style={[styles.row, first && styles.leading, afterButtons && styles.afterButtons, last && styles.trailing]} accessibilityRole="toolbar">
    {buttons.map(button => {
      const primary = button.style === 'primary';
      const external = button.target.kind === 'url';
      const key = `${scope}#${button.key}`;
      const state = button.target.kind === 'prompt' ? latch.state(key) : 'idle';
      const unavailable = button.target.kind === 'prompt' && !send;
      const disabled = state !== 'idle' || unavailable;
      const press = () => {
        const target = button.target;
        if (target.kind === 'url') {
          const url = safeButtonUrl(target.url);
          if (url) void Linking.openURL(url).catch(() => {});
        } else if (send) void pressPrompt(latch, key, target.prompt, send, changed);
      };
      const label = state === 'sending' ? `${button.label}…` : button.label;
      return <Pressable key={button.key} testID={`inline-button-${button.key}`} accessibilityRole={external ? 'link' : 'button'}
        accessibilityLabel={button.label} accessibilityState={{disabled, busy: state === 'sending', selected: state === 'sent'}}
        accessibilityHint={external && button.target.kind === 'url' ? safeButtonUrl(button.target.url) ?? undefined : undefined}
        disabled={disabled} onPress={press} hitSlop={8}
        style={({pressed}) => [styles.button, primary ? styles.primary : styles.secondary, state === 'sent' && styles.sent,
          (state === 'sending' || unavailable) && styles.waiting, !disabled && pressed && styles.pressed]}>
        {state === 'sent' && <Text accessibilityElementsHidden importantForAccessibility="no"
          style={[styles.glyph, styles.sentGlyph]}>✓</Text>}
        <Text style={[chatType.bodyMdMedium(containsChinese(button.label)), styles.text,
          primary ? styles.primaryText : styles.secondaryText, state === 'sent' && styles.sentText]}>{label}</Text>
        {external && <Text accessibilityElementsHidden importantForAccessibility="no"
          style={[styles.glyph, primary ? styles.primaryGlyph : styles.secondaryGlyph]}>↗</Text>}
      </Pressable>;
    })}
  </View>;
});

const styles = themedStyles(() => {
  const dark = getChatAppearance() === 'dark';
  return StyleSheet.create({
    // Sits in the reply's 12 dp paragraph rhythm on both sides: the paragraph above ends without a
    // trailing margin, so the row keeps 12 dp from it. When at the bubble's top/bottom edge, 4 dp
    // combines with AssistantBubble's 8 dp padding to maintain 12 dp optical breathing room.
    row: {
      flexDirection: 'row',
      flexWrap: 'wrap',
      alignItems: 'center',
      gap: 8,
      rowGap: 8,
      columnGap: 8,
      alignSelf: 'stretch',
      minWidth: 0,
      marginTop: chatMetrics.replyGap,
      marginBottom: chatMetrics.replyGap,
    },
    leading: {marginTop: INLINE_BUTTON_EDGE_BREATHING},
    trailing: {marginBottom: INLINE_BUTTON_EDGE_BREATHING},
    afterButtons: {marginTop: 0},
    // Soft 12 dp micro-card: reads crisp as a single-line capsule and stays a clean rounded rect
    // when a 25+ char label wraps to 2+ lines inside a narrow 320–360 dp bubble. 34 dp minHeight
    // plus 8 dp hitSlop exceeds Android's 48 dp touch target.
    button: {
      flexDirection: 'row',
      alignItems: 'center',
      justifyContent: 'center',
      gap: 5,
      minHeight: 34,
      borderRadius: 12,
      paddingHorizontal: 13,
      paddingVertical: 7,
      maxWidth: '100%',
      flexShrink: 1,
      borderWidth: 1,
    },
    // High-contrast ink/paper primary (white on Dark, near-black on Light; always ≥ 12:1).
    primary: {backgroundColor: chatColors.pill, borderColor: chatColors.pill},
    // Soft translucent surface + delicate rim so secondary buttons feel refined on both themes.
    secondary: dark
      ? {backgroundColor: 'rgba(255,255,255,0.08)', borderColor: 'rgba(255,255,255,0.18)'}
      : {backgroundColor: 'rgba(255,255,255,0.72)', borderColor: 'rgba(0,0,0,0.12)'},
    // Quiet, settled completed state after a prompt has been sent.
    sent: dark
      ? {backgroundColor: 'rgba(255,255,255,0.03)', borderColor: 'rgba(255,255,255,0.10)'}
      : {backgroundColor: 'rgba(0,0,0,0.03)', borderColor: 'rgba(0,0,0,0.08)'},
    waiting: {opacity: 0.56},
    pressed: {opacity: 0.72, transform: [{scale: 0.97}]},
    // Android CJK vertical-centering fix: includeFontPadding false + textAlignVertical center.
    text: {includeFontPadding: false, textAlignVertical: 'center', flexShrink: 1},
    primaryText: {color: chatColors.pillText},
    secondaryText: {color: chatColors.textPrimary},
    sentText: {color: chatColors.textTertiary},
    glyph: {fontSize: 12, lineHeight: 16, includeFontPadding: false, textAlignVertical: 'center', flexShrink: 0},
    primaryGlyph: {color: chatColors.pillText, opacity: 0.72},
    secondaryGlyph: {color: chatColors.textTertiary},
    sentGlyph: {color: chatColors.textTertiary},
  });
});
