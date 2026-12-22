// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import {StyleSheet, View} from 'react-native';
import Svg, {Circle, Defs, G, LinearGradient, Path, Rect, Stop} from 'react-native-svg';

export type Material = 'paper' | 'night' | 'glass';

// Decorative geometry never owns layout, gestures or accessibility nodes.
export function MaterialBackdrop({material}: {material: Material}) {
  if (material !== 'night') return null;
  return <View pointerEvents="none" accessible={false} importantForAccessibility="no-hide-descendants"
    style={StyleSheet.absoluteFill}>
    <Svg width="100%" height="100%" viewBox="0 0 360 270" preserveAspectRatio="xMidYMid slice">
      <Defs>
        <LinearGradient id="skyline" x1="0%" y1="76%" x2="100%" y2="8%">
          <Stop offset="0" stopColor="#102035"/>
          <Stop offset="0.53" stopColor="#192D47"/>
          <Stop offset="1" stopColor="#2F5968"/>
        </LinearGradient>
      </Defs>
      <Rect width={360} height={270} fill="url(#skyline)"/>
      <G fill="none" stroke="#C1F4EF" rotation={-20} origin="310,79">
        {[59,85,111,137,163,189].map((r,i)=>
          <Circle key={r} cx={360} cy={32} r={r} strokeOpacity={.15-i*.017} strokeWidth={.9}/>)}
        <Path d="M145 182 Q250 118 402 103" strokeWidth={.8} strokeOpacity={.11}/>
      </G>
    </Svg>
  </View>;
}
