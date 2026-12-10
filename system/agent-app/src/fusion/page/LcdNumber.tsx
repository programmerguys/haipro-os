// SPDX-License-Identifier: Apache-2.0
/**
 * A dot-matrix numeral (the Settings tab's "let through today" counts; board `.num`): square dots on a 5 × 7 grid,
 * drawn as one SVG so a count is a single view. Geometry and glyphs are `pageLayout.lcdLayout`; this only paints
 * them. Drawn rather than set in a font, so it needs nothing from the APK and ships with a hot push.
 */
import React, {useMemo} from 'react';
import {Platform, View} from 'react-native';
import Svg, {Rect} from 'react-native-svg';
import {lcdLayout} from './pageLayout';

const decorative = Platform.OS === 'web' ? {'aria-hidden': true} : {accessibilityElementsHidden: true, importantForAccessibility: 'no' as const};

export function LcdNumber({value, size, color, testID}: {value: string; size: number; color: string; testID?: string}) {
  const layout = useMemo(() => lcdLayout(value, size), [value, size]);
  return <View testID={testID} style={{width: layout.width, height: layout.height}} {...decorative}>
    <Svg width={layout.width} height={layout.height} viewBox={`0 0 ${layout.width} ${layout.height}`}>
      {layout.dots.map((dot, index) => <Rect key={index} x={dot.x} y={dot.y} width={layout.dot} height={layout.dot} fill={color}/>)}
    </Svg>
  </View>;
}
