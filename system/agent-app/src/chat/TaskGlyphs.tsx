/**
 * Small line glyphs for Tasks: the device a Task runs on (this phone, a desktop, a laptop, a server) with its
 * computer number, and one glyph per kind of process step. Drawn here (not a vendor's icon set) so they share the
 * chat's stroke weight and ink in both appearances.
 */
import React from 'react';
import {StyleSheet, Text, View} from 'react-native';
import Svg, {Circle, Path, Rect} from 'react-native-svg';
import type {DeviceKind} from '../model/computers';
import type {OriginSource} from '../model/externalSessions';
import type {TraceKind} from '../model/taskTrace';
import {chatColors, themedStyles} from './chatTheme';

const hidden = {accessibilityElementsHidden: true, importantForAccessibility: 'no-hide-descendants' as const};

/** A device in outline: a monitor on its stand, an open laptop, two rack units, a phone. */
export function DeviceIcon({kind, size = 16, color}: {kind: DeviceKind; size?: number; color?: string}) {
  const ink = color ?? chatColors.textSecondary;
  const line = {stroke: ink, strokeWidth: 1.8, strokeLinecap: 'round' as const, strokeLinejoin: 'round' as const, fill: 'none'};
  return <Svg testID={`device-icon-${kind}`} width={size} height={size} viewBox="0 0 24 24" {...hidden}>
    {kind === 'desktop' ? <><Rect x={3} y={4} width={18} height={12} rx={2} {...line}/><Path d="M12 16v4M8.5 20h7" {...line}/></>
      : kind === 'laptop' ? <><Rect x={5} y={5.5} width={14} height={10} rx={1.6} {...line}/><Path d="M2.8 18.8h18.4" {...line}/></>
        : kind === 'server' ? <><Rect x={4} y={4} width={16} height={7} rx={1.6} {...line}/><Rect x={4} y={13} width={16} height={7} rx={1.6} {...line}/>
          <Circle cx={7.6} cy={7.5} r={0.9} fill={ink}/><Circle cx={7.6} cy={16.5} r={0.9} fill={ink}/></>
          : <><Rect x={7} y={3} width={10} height={18} rx={2.4} {...line}/><Path d="M11 17.8h2" {...line}/></>}
  </Svg>;
}

/**
 * The device glyph with its number tucked into the lower right as a tiny inverted disc (`🖥①`). This phone has no
 * number. [presence] adds the legend's status dot at the upper right.
 */
export function DeviceBadge({kind, number, size = 16, presence, color, testID}: {
  kind: DeviceKind; number?: number; size?: number; presence?: 'online' | 'offline' | 'unknown'; color?: string; testID?: string;
}) {
  const disc = Math.round(size * 0.62);
  return <View testID={testID} style={{width: size + (number ? disc * 0.45 : 0), height: size}}>
    <DeviceIcon kind={kind} size={size} color={color}/>
    {!!number && <View style={[styles.disc, {width: disc, height: disc, borderRadius: disc / 2, right: 0, bottom: -1}]}>
      <Text allowFontScaling={false} style={[styles.digit, {fontSize: Math.max(7, disc - 3), lineHeight: disc}]}>{number}</Text>
    </View>}
    {presence && presence !== 'unknown' && <View testID={testID ? `${testID}-${presence}` : undefined}
      style={[styles.presence, {backgroundColor: presence === 'online' ? chatColors.statusDone : chatColors.textPlaceholder}]}/>}
  </View>;
}

/** One glyph per kind of step: a bulb (thinking), a prompt (command), a pencil (edit), a lens (search), a bot … */
export function TraceIcon({kind, size = 14, color}: {kind: TraceKind; size?: number; color?: string}) {
  const ink = color ?? chatColors.textTertiary;
  const line = {stroke: ink, strokeWidth: 1.9, strokeLinecap: 'round' as const, strokeLinejoin: 'round' as const, fill: 'none'};
  return <Svg testID={`trace-icon-${kind}`} width={size} height={size} viewBox="0 0 24 24" {...hidden}>
    {kind === 'thinking' ? <Path d="M9.5 18h5M10.5 21h3M12 3.5a5.8 5.8 0 0 0-3.6 10.3c.7.6 1.1 1.4 1.1 2.2h5c0-.8.4-1.6 1.1-2.2A5.8 5.8 0 0 0 12 3.5Z" {...line}/>
      : kind === 'command' ? <Path d="M5 7l4.5 5L5 17M12.5 17.5H19" {...line}/>
        : kind === 'edit' ? <Path d="M4.5 19.5h4l10-10-4-4-10 10v4ZM12.5 7.5l4 4" {...line}/>
          : kind === 'search' ? <><Circle cx={10.5} cy={10.5} r={5.5} {...line}/><Path d="M19.5 19.5l-4.8-4.8" {...line}/></>
            : kind === 'agent' ? <><Rect x={5} y={8} width={14} height={11} rx={3} {...line}/><Path d="M12 4.5V8" {...line}/>
              <Circle cx={9.5} cy={13.5} r={1} fill={ink}/><Circle cx={14.5} cy={13.5} r={1} fill={ink}/></>
              : kind === 'phone' ? <><Rect x={7.5} y={3.5} width={9} height={17} rx={2.2} {...line}/><Path d="M11 17.5h2" {...line}/></>
                : kind === 'note' ? <Path d="M5 5.5h14v9.5H10l-5 4v-13.5Z" {...line}/>
                  : kind === 'compaction' ? <Path d="M12 4l8 4-8 4-8-4 8-4ZM4 12.5l8 4 8-4M4 16.5l8 4 8-4" {...line}/>
                    : <Path d="M14.5 4.5a4.5 4.5 0 0 0-4.9 6.1L4.5 15.7V19.5h3.8l5.1-5.1a4.5 4.5 0 0 0 6.1-4.9l-2.6 2.6-2.8-.4-.4-2.8 2.6-2.6c-.4-.1-.8-.1-1.2-.1Z" {...line}/>}
  </Svg>;
}

/**
 * The tool an imported conversation came from, as one small monochrome mark (our own drawing, not a vendor logo):
 * T3 Code a "T3" monogram, Codex a prompt in a hexagon, Claude Code a six-ray spark.
 */
export function OriginIcon({source, size = 13, color, testID}: {source: OriginSource; size?: number; color?: string; testID?: string}) {
  const ink = color ?? chatColors.textPlaceholder;
  const line = {stroke: ink, strokeWidth: 2, strokeLinecap: 'round' as const, strokeLinejoin: 'round' as const, fill: 'none'};
  return <Svg testID={testID ?? `origin-icon-${source}`} width={size} height={size} viewBox="0 0 24 24" {...hidden}>
    {source === 't3' ? <Path d="M3 6.5h8M7 6.5V18M14 6.5h5.5l-3.2 4.3c2.4 0 3.7 1.5 3.7 3.4 0 2.2-1.7 3.8-4 3.8-1.3 0-2.4-.5-3-1.3" {...line}/>
      : source === 'codex' ? <><Path d="M12 2.8l8 4.6v9.2l-8 4.6-8-4.6V7.4l8-4.6Z" {...line}/><Path d="M8.6 9.6l2.6 2.4-2.6 2.4M12.8 14.6h3" {...line}/></>
        : <Path d="M12 3.5v17M4.6 7.75l14.8 8.5M4.6 16.25l14.8-8.5" {...line}/>}
  </Svg>;
}

/** The Task list's filter and order: three lines, shorter and shorter. */
export function FilterIcon({size = 18, color}: {size?: number; color?: string}) {
  const line = {stroke: color ?? chatColors.icon, strokeWidth: 1.7, strokeLinecap: 'round' as const, fill: 'none'};
  return <Svg testID="filter-icon" width={size} height={size} viewBox="0 0 18 18" {...hidden}>
    <Path d="M2.5 4.5h13M5 9h8M7.5 13.5h3" {...line}/>
  </Svg>;
}

/** A check for the chosen row of a menu. */
export function CheckIcon({size = 16, color}: {size?: number; color?: string}) {
  return <Svg width={size} height={size} viewBox="0 0 24 24" {...hidden}>
    <Path d="M5 12.5l4.5 4.5L19 7.5" stroke={color ?? chatColors.textPrimary} strokeWidth={2} strokeLinecap="round" strokeLinejoin="round" fill="none"/>
  </Svg>;
}

const styles = themedStyles(() => StyleSheet.create({
  disc: {position: 'absolute', alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.pill},
  digit: {color: chatColors.pillText, fontWeight: '700', textAlign: 'center', includeFontPadding: false},
  presence: {position: 'absolute', top: -1, right: -3, width: 5, height: 5, borderRadius: 2.5},
}));
