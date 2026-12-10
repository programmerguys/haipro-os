// SPDX-License-Identifier: Apache-2.0
/**
 * The four tabs as one segmented pill (board `.tabs`): a `control` trough with 4 dp inside, four 36 dp segments 2 dp
 * apart, the selected one a `card` pill with the card shadow. Choosing a tab cross-fades the pill and the label
 * colour in 200 ms on the `ease` curve (contract §2.5); nothing slides. Labels carry no count, dot or badge: this
 * page only shows what the user comes to look at.
 *
 * A segment is drawn 36 dp tall and is touched over the trough's full 44 dp (`size.minTouch`): its touch area reaches
 * through the 4 dp of trough above and below it (`TAB_HIT_SLOP`), and not sideways, where the next segment is 2 dp away.
 */
import React, {useEffect, useRef, useState} from 'react';
import {Animated, StyleSheet, View} from 'react-native';
import type {FusionText} from '../../i18n/fusion';
import {TABS, type FusionTab} from '../pageState';
import {fusionTokens} from '../tokens';
import {TAB_HIT_SLOP, cardShadow} from './pageLayout';
import {FText, PressScale, pageEase, usePageTheme, useReducedMotion} from './pageTheme';

const spec = fusionTokens.size.tabs;
const LABEL: Record<FusionTab, 'tabChat' | 'tabApps' | 'tabSaved' | 'tabSettings'> = {chat: 'tabChat', apps: 'tabApps', saved: 'tabSaved', settings: 'tabSettings'};

function Tab({label, selected, onPress, testID}: {label: string; selected: boolean; onPress: () => void; testID: string}) {
  const {name, color} = usePageTheme();
  const reduced = useReducedMotion();
  const [on] = useState(() => new Animated.Value(selected ? 1 : 0));
  const first = useRef(true);
  useEffect(() => {
    if (first.current) { first.current = false; on.setValue(selected ? 1 : 0); return; }
    Animated.timing(on, {toValue: selected ? 1 : 0, duration: reduced ? fusionTokens.timing.reducedFade : fusionTokens.timing.tabSwitch, easing: pageEase, useNativeDriver: true}).start();
  }, [selected, reduced, on]);
  return <View style={styles.cell}>
    <PressScale testID={testID} onPress={onPress} hitSlop={TAB_HIT_SLOP} accessibilityRole="tab" accessibilityLabel={label} accessibilityState={{selected}} style={styles.tab}>
      <Animated.View style={[StyleSheet.absoluteFill, styles.pill, {backgroundColor: color.card, boxShadow: cardShadow(name), opacity: on}]}/>
      <Animated.View style={[styles.label, {opacity: on.interpolate({inputRange: [0, 1], outputRange: [1, 0]})}]}>
        <FText type="tab" color={color.text2} chrome numberOfLines={1}>{label}</FText>
      </Animated.View>
      <Animated.View style={[StyleSheet.absoluteFill, styles.label, {opacity: on}]}>
        <FText type="tab" color={color.text} chrome numberOfLines={1}>{label}</FText>
      </Animated.View>
    </PressScale>
  </View>;
}

export function FusionTabs({tab, text, onSelect}: {tab: FusionTab; text: FusionText; onSelect: (tab: FusionTab) => void}) {
  const {color} = usePageTheme();
  return <View accessibilityRole="tablist" accessibilityLabel={text.tabsLabel} style={[styles.tabs, {backgroundColor: color.control}]}>
    {TABS.map(key => <Tab key={key} testID={`fusion-tab-${key}`} label={text[LABEL[key]]} selected={key === tab} onPress={() => onSelect(key)}/>)}
  </View>;
}

const styles = StyleSheet.create({
  tabs: {flexDirection: 'row', gap: spec.gap, padding: spec.padding, borderRadius: 999},
  cell: {flex: 1},
  tab: {height: spec.height, borderRadius: 999, alignItems: 'center', justifyContent: 'center'},
  pill: {borderRadius: 999},
  label: {alignItems: 'center', justifyContent: 'center'},
});
