/**
 * The -1 page body served by the hot core's TakuSurfaceBroker (modules/taku-home/surface-broker.contract.json).
 * Taku Home embeds this surface through SurfaceControlViewHost and draws the blurred backdrop and
 * fade itself, so the root stays transparent. The text field exercises the shell's keyboard focus
 * hand-off (ImeFocusProxy); the feed content itself moves here in a later milestone.
 */
import React from 'react';
import {StyleSheet, TextInput, View} from 'react-native';
import {useLocales} from 'expo-localization';
import {languageFor} from '../i18n';
import {FeedText} from '../feed/feedVisual';
import {content, frosted, radii, spacing, textStyle} from '../feed/feedTokens';
import {useHotBundleFirstFrame} from '../native/hotBundle';

const copy = {
  en: {title: 'Taku', prompt: 'Ask Taku'},
  zh: {title: 'Taku', prompt: '问问 Taku'},
} as const;

export default function MinusOneFeedRoot() {
  useHotBundleFirstFrame();
  const language = languageFor(useLocales()[0]?.languageTag);
  const text = copy[language];
  return (
    <View style={styles.root}>
      <FeedText text={text.title} variant="heading-xl" />
      <TextInput
        style={[styles.input, textStyle('body-lg', language === 'zh')]}
        placeholder={text.prompt}
        placeholderTextColor={content[600]}
        accessibilityLabel={text.prompt}
      />
    </View>
  );
}

const styles = StyleSheet.create({
  root: {flex: 1, backgroundColor: 'transparent', paddingTop: 65, paddingHorizontal: spacing[16], gap: spacing[16]},
  input: {backgroundColor: frosted.medium, borderRadius: radii['3xl'], paddingHorizontal: spacing[16], paddingVertical: spacing[12]},
});
