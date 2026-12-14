import React, {useEffect, useState} from 'react';
import {Animated, Pressable, ScrollView, StyleSheet, Text, useWindowDimensions, View} from 'react-native';
import Svg, {Circle, Defs, G, LinearGradient, Path, RadialGradient, Rect, Stop} from 'react-native-svg';
import type {OnboardProps} from './contract';

type FocusId = '摄影' | '阅读' | '音乐' | '漫步';

interface ThemeItem {
  id: FocusId;
  note: string;
  bg: string;
  accent: string;
  soft: string;
  ink: string;
}

const ITEMS: readonly ThemeItem[] = [
  {id: '摄影', note: '留住光线与瞬间', bg: '#F7F1E8', accent: '#C84B31', soft: '#F2C57C', ink: '#1C1917'},
  {id: '阅读', note: '在字句里慢慢走', bg: '#EFF4EE', accent: '#2D6A4F', soft: '#A8D5BA', ink: '#16211B'},
  {id: '音乐', note: '听见情绪的节拍', bg: '#EEF1F7', accent: '#2B4C7E', soft: '#90B4E8', ink: '#151C28'},
  {id: '漫步', note: '去街角吹一阵风', bg: '#F5F2EC', accent: '#B5651D', soft: '#8FB8CA', ink: '#1D1B18'},
];

const DEFAULT_THEME = {bg: '#F5F2EC', accent: '#1A1918', soft: '#D8C7B2', ink: '#1A1918'};

function HeroArt({active, size}: {active: FocusId | ''; size: number}) {
  return (
    <Svg width={size} height={size * 0.78} viewBox="0 0 320 250">
      <Defs>
        <RadialGradient id="glow" cx="50%" cy="46%" r="52%">
          <Stop offset="0%" stopColor={active === '摄影' ? '#F6BD60' : active === '阅读' ? '#B7E4C7' : active === '音乐' ? '#A2C2F0' : active === '漫步' ? '#A8DADC' : '#E6D5C3'} stopOpacity="0.9" />
          <Stop offset="100%" stopColor="#FFFFFF" stopOpacity="0" />
        </RadialGradient>
        <LinearGradient id="arc" x1="0%" y1="0%" x2="100%" y2="100%">
          <Stop offset="0%" stopColor={active === '摄影' ? '#D95D39' : active === '阅读' ? '#2D6A4F' : active === '音乐' ? '#2B4C7E' : active === '漫步' ? '#457B9D' : '#2C2A29'} />
          <Stop offset="100%" stopColor={active === '摄影' ? '#F2B84B' : active === '阅读' ? '#74C69D' : active === '音乐' ? '#6B9AC4' : active === '漫步' ? '#E9A85B' : '#7D746D'} />
        </LinearGradient>
      </Defs>
      <Circle cx="160" cy="122" r="118" fill="url(#glow)" />
      {active === '' && (
        <G>
          <Circle cx="160" cy="124" r="74" fill="url(#arc)" opacity="0.92" />
          <Circle cx="196" cy="96" r="36" fill="#F5F2EC" opacity="0.88" />
          <Path d="M58 176 Q160 132 262 176" stroke="#1A1918" strokeWidth="2.5" fill="none" strokeLinecap="round" />
          <Circle cx="114" cy="106" r="6" fill="#F5F2EC" />
        </G>
      )}
      {active === '摄影' && (
        <G>
          <Rect x="72" y="64" width="176" height="122" rx="28" fill="#1C1917" />
          <Rect x="100" y="48" width="44" height="20" rx="8" fill="#C84B31" />
          <Circle cx="160" cy="125" r="44" fill="#F7F1E8" />
          <Circle cx="160" cy="125" r="32" fill="url(#arc)" />
          <Circle cx="160" cy="125" r="14" fill="#1C1917" />
          <Circle cx="171" cy="114" r="5" fill="#FFF8EE" />
          <Circle cx="218" cy="88" r="6" fill="#F2C57C" />
        </G>
      )}
      {active === '阅读' && (
        <G>
          <Path d="M62 174 Q112 152 160 176 Q208 152 258 174 L258 84 Q208 62 160 86 Q112 62 62 84 Z" fill="url(#arc)" />
          <Path d="M160 86 L160 176" stroke="#EFF4EE" strokeWidth="3" />
          <Path d="M84 108 Q118 96 144 108 M84 130 Q118 118 144 130 M176 108 Q202 96 236 108 M176 130 Q202 118 236 130" stroke="#EFF4EE" strokeWidth="2.5" fill="none" strokeLinecap="round" />
          <Circle cx="214" cy="54" r="14" fill="#D8A47F" />
        </G>
      )}
      {active === '音乐' && (
        <G>
          <Circle cx="144" cy="126" r="68" fill="#151C28" />
          <Circle cx="144" cy="126" r="48" fill="none" stroke="#90B4E8" strokeWidth="2" opacity="0.55" />
          <Circle cx="144" cy="126" r="32" fill="none" stroke="#90B4E8" strokeWidth="2" opacity="0.75" />
          <Circle cx="144" cy="126" r="20" fill="url(#arc)" />
          <Circle cx="144" cy="126" r="6" fill="#EEF1F7" />
          <Path d="M214 66 L214 142 Q214 162 232 166" stroke="#2B4C7E" strokeWidth="4" fill="none" strokeLinecap="round" />
          <Circle cx="236" cy="166" r="10" fill="#E07A5F" />
        </G>
      )}
      {active === '漫步' && (
        <G>
          <Circle cx="212" cy="74" r="26" fill="#E9A85B" />
          <Path d="M46 184 Q112 118 176 156 T274 136 L274 196 L46 196 Z" fill="url(#arc)" opacity="0.92" />
          <Path d="M108 196 Q152 162 184 148 Q204 140 218 134" stroke="#F5F2EC" strokeWidth="5" fill="none" strokeLinecap="round" />
          <Circle cx="102" cy="86" r="12" fill="#FFFFFF" opacity="0.85" />
          <Circle cx="118" cy="86" r="16" fill="#FFFFFF" opacity="0.85" />
        </G>
      )}
    </Svg>
  );
}

export default function Onboard({state, save, enter, topInset, bottomInset}: OnboardProps) {
  const {width, height} = useWindowDimensions();
  const raw = typeof state.focus === 'string' ? state.focus : '';
  const selected = ITEMS.find((item) => item.id === raw);
  const theme = selected ?? DEFAULT_THEME;
  const artSize = Math.min(width - 48, 320);
  const [pulse] = useState(() => new Animated.Value(1));

  useEffect(() => {
    pulse.setValue(0.94);
    const animation = Animated.spring(pulse, {toValue: 1, useNativeDriver: true, friction: 6, tension: 90});
    animation.start();
    return () => animation.stop();
  }, [raw, pulse]);

  const onSelect = (id: FocusId) => {
    save({...state, focus: id});
  };

  return (
    <View style={[styles.root, {backgroundColor: theme.bg}]}>
      <ScrollView
        bounces={false}
        showsVerticalScrollIndicator={false}
        contentContainerStyle={[
          styles.scroll,
          {minHeight: height, paddingTop: topInset + 20, paddingBottom: Math.max(bottomInset, 48) + 20},
        ]}>
        <View style={styles.header}>
          <Text style={[styles.brand, {color: theme.ink}]}>LiveOS</Text>
          <View style={[styles.dot, {backgroundColor: theme.accent}]} />
        </View>

        <Animated.View style={[styles.heroWrap, {transform: [{scale: pulse}]}]}>
          <HeroArt active={selected ? selected.id : ''} size={artSize} />
        </Animated.View>

        <View style={styles.copyWrap}>
          <Text style={[styles.title, {color: theme.ink}]}>
            {selected ? `从${selected.id}开始` : '平时最喜欢做什么？'}
          </Text>
          <Text style={[styles.subtitle, {color: theme.ink}]}>
            {selected ? selected.note : '选一件你想先用手机做的事。'}
          </Text>
        </View>

        <View style={styles.cluster}>
          {ITEMS.map(item => {
            const isActive = selected?.id === item.id;
            return (
              <Pressable
                key={item.id}
                onPress={() => onSelect(item.id)}
                accessibilityRole="button"
                accessibilityState={{selected: isActive}}
                style={({pressed}) => [
                  styles.pill,
                  {
                    backgroundColor: isActive ? theme.ink : 'rgba(255,255,255,0.78)',
                    borderColor: isActive ? theme.ink : 'rgba(26,25,24,0.14)',
                    opacity: pressed ? 0.82 : 1,
                  },
                ]}>
                <View style={[styles.swatch, {backgroundColor: isActive ? item.soft : item.accent}]} />
                <Text style={[styles.pillText, {color: isActive ? '#FFFFFF' : theme.ink}]}>
                  {item.id}
                </Text>
              </Pressable>
            );
          })}
        </View>

        <View style={styles.footer}>
          {selected ? (
            <Pressable
              onPress={enter}
              accessibilityRole="button"
              style={({pressed}) => [
                styles.enterBtn,
                {backgroundColor: theme.accent, opacity: pressed ? 0.86 : 1},
              ]}>
              <Text style={styles.enterText}>进入 LiveOS</Text>
            </Pressable>
          ) : (
            <View style={styles.hintWrap}>
              <Text style={[styles.hintText, {color: theme.ink}]}>之后也可以随时调整</Text>
            </View>
          )}
        </View>
      </ScrollView>
    </View>
  );
}

const styles = StyleSheet.create({
  root: {flex: 1},
  scroll: {flexGrow: 1, paddingHorizontal: 24, justifyContent: 'space-between'},
  header: {flexDirection: 'row', alignItems: 'center', gap: 8},
  brand: {fontFamily: 'TakuDisplay', fontSize: 20, fontWeight: '600'},
  dot: {width: 8, height: 8, borderRadius: 4},
  heroWrap: {alignItems: 'center', justifyContent: 'center', marginVertical: 8},
  copyWrap: {marginBottom: 16},
  title: {fontFamily: 'TakuChineseMedium', fontSize: 30, lineHeight: 38, fontWeight: '600'},
  subtitle: {fontFamily: 'TakuChineseMedium', fontSize: 16, lineHeight: 24, opacity: 0.72, marginTop: 6},
  cluster: {flexDirection: 'row', flexWrap: 'wrap', gap: 12, marginBottom: 24},
  pill: {
    minHeight: 56,
    flexBasis: '46%',
    flexGrow: 1,
    paddingHorizontal: 20,
    borderRadius: 28,
    borderWidth: 1,
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
  },
  swatch: {width: 10, height: 10, borderRadius: 5},
  pillText: {fontFamily: 'TakuChineseMedium', fontSize: 17, fontWeight: '500'},
  footer: {minHeight: 56, justifyContent: 'center'},
  enterBtn: {
    minHeight: 54,
    borderRadius: 27,
    alignItems: 'center',
    justifyContent: 'center',
    paddingHorizontal: 24,
  },
  enterText: {fontFamily: 'TakuChineseMedium', fontSize: 17, color: '#FFFFFF', fontWeight: '600'},
  hintWrap: {minHeight: 54, justifyContent: 'center', alignItems: 'center'},
  hintText: {fontFamily: 'TakuChineseMedium', fontSize: 14, opacity: 0.72},
});
