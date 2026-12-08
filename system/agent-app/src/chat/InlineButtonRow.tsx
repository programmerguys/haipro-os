/**
 * One row of inline micro-buttons under a reply paragraph (see inlineButtons.ts for the syntax).
 * Restrained: compact capsules that wrap, a solid high-contrast primary (the chat's pill pair, which
 * swaps with the background) and outlined secondaries, no gradients. A web button opens the page in
 * the browser; a prompt button sends its instruction to the open conversation once, shows it is
 * sending, then stays marked as sent. A failed send returns the button for another try.
 */
import React, {createContext, memo, useContext, useReducer} from 'react';
import {Linking, Pressable, StyleSheet, Text, View} from 'react-native';
import {containsChinese} from '../theme';
import {chatColors, chatMetrics, chatType, themedStyles} from './chatTheme';
import {PromptLatch, pressPrompt, safeButtonUrl, type InlineButton} from './inlineButtons';

/** Sends a prompt button's instruction to the open conversation; resolves true once accepted. */
export type InlinePromptSender = (prompt: string) => Promise<boolean>;
export const InlinePromptContext = createContext<InlinePromptSender | null>(null);

/** Sent state outlives a row's remount (a reply scrolled away and back keeps its ✓). */
const latch = new PromptLatch();

/** [first]: the row opens the reply (no text above it), so it takes no top gap. */
export const InlineButtonRow = memo(function InlineButtonRow({buttons, scope, first = false}: {buttons: InlineButton[]; scope: string; first?: boolean}) {
  const send = useContext(InlinePromptContext);
  const [, changed] = useReducer((n: number) => n + 1, 0);
  return <View style={[styles.row, first && styles.leading]} accessibilityRole="toolbar">
    {buttons.map(button => {
      const primary = button.style === 'primary';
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
      const label = state === 'sent' ? `✓ ${button.label}` : state === 'sending' ? `${button.label}…` : button.label;
      return <Pressable key={button.key} testID={`inline-button-${button.key}`} accessibilityRole={button.target.kind === 'url' ? 'link' : 'button'}
        accessibilityLabel={button.label} accessibilityState={{disabled, busy: state === 'sending', selected: state === 'sent'}}
        accessibilityHint={button.target.kind === 'url' ? safeButtonUrl(button.target.url) ?? undefined : undefined}
        disabled={disabled} onPress={press} hitSlop={8}
        style={({pressed}) => [styles.button, primary ? styles.primary : styles.secondary, state === 'sent' && styles.sent,
          (state === 'sending' || unavailable) && styles.waiting, pressed && styles.pressed]}>
        <Text numberOfLines={1} style={[chatType.bodyMdMedium(containsChinese(button.label)), styles.text,
          primary ? styles.primaryText : styles.secondaryText, state === 'sent' && styles.sentText]}>{label}</Text>
      </Pressable>;
    })}
  </View>;
});

const styles = themedStyles(() => StyleSheet.create({
  // Sits in the reply's 12 dp paragraph rhythm on both sides: the paragraph above ends without a margin of its own, so
  // the row keeps its own 12 dp from it. 8 dp between capsules across and down; 32 dp capsules plus an 8 dp hit slop
  // reach 48 dp targets.
  row: {flexDirection: 'row', flexWrap: 'wrap', alignItems: 'center', gap: 8, rowGap: 8, columnGap: 8, alignSelf: 'stretch',
    marginTop: chatMetrics.replyGap, marginBottom: chatMetrics.replyGap},
  leading: {marginTop: 0},
  button: {minHeight: 32, borderRadius: 16, paddingHorizontal: 14, alignItems: 'center', justifyContent: 'center', maxWidth: '100%', borderWidth: 1},
  // The chat's own pill pair: white on Dark, near-black on Light, always ≥ 4.5:1 against its label.
  primary: {backgroundColor: chatColors.pill, borderColor: chatColors.pill},
  // A 1 dp outline in Content/Surface 64 %, clear on both backgrounds without a fill of its own.
  secondary: {backgroundColor: 'transparent', borderColor: chatColors.textTertiary},
  sent: {backgroundColor: 'transparent', borderColor: chatColors.hairline},
  waiting: {opacity: 0.6},
  pressed: {opacity: 0.7},
  text: {includeFontPadding: false},
  primaryText: {color: chatColors.pillText},
  secondaryText: {color: chatColors.textPrimary},
  sentText: {color: chatColors.textTertiary},
}));
