/**
 * What a streamed block (./blocks/<id>.tsx) imports: everything here is bundled in the base, so a block that sticks to
 * it (plus `react`, `react-native` and relative imports of its own folder) always compiles on the phone. A block is a
 * whole screen-section with full reach: live data (`useLiveData`), real installed apps (`openApp`), the network
 * (`fetch`), and the system's design tokens.
 *
 *   import React from 'react';
 *   import {Pressable, Text, View} from 'react-native';
 *   import {openApp, tokens, useLiveData, type StreamBlockProps} from '../kit';
 *   export default function Flight({width}: StreamBlockProps) {
 *     const flight = useLiveData('trip.flight', {code: 'NH968', gate: '—'});
 *     return <Pressable onPress={() => openApp('jp.co.ana.android.tabidachi')}>
 *       <Text style={[tokens.type.title, {color: tokens.text.onLight.primary}]}>{flight.code} · {flight.gate}</Text>
 *     </Pressable>;
 *   }
 */
import {home, type HomeResult} from '../HomeBridge';
import * as tokens from '../../liveshell/designTokens';

export {useLiveData, liveData} from '../../liveshell/useLiveData';
export {tokens};
export {tone, type as homeType, motion} from '../liveHomeTheme';
export type {StreamBlockProps} from './streamModel';
export {home};

/** Opens an installed app (its launcher activity, or [activityName]) the way a tap on its desktop icon does. */
export function openApp(packageName: string, activityName?: string): Promise<HomeResult> {
  return home.launchApp(packageName, activityName);
}
