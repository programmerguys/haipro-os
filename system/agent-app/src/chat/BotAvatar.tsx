/**
 * A Bot's face: Taku Bot's own rounded-square face and two upright bean eyes (TakuBotAvatar, Figma 1725:3040), drawn
 * small and still, in one soft colour with one small accessory per Bot. Taku keeps the plain grey face and the big
 * animated one at the top of the sidebar; every other Bot is a sibling of it, told apart at a glance by colour and dress.
 *
 * The gateway keeps a Bot's look in the project's `icon` field, so the eight looks reuse the eight icon names it has
 * always accepted (model/projects PROJECT_ICONS): an older client still draws its glyph, and nothing new is stored.
 */
import React from 'react';
import Svg, {Circle, Path, Rect} from 'react-native-svg';
import type {ProjectIcon} from '../model/projects';

export type BotAccessory = 'sparkle' | 'glasses' | 'antenna' | 'beret' | 'shades' | 'headphones' | 'cap' | 'sprout';

/** One look: the face's soft colour, the deeper tone of the same hue its accessory wears, and the accessory. */
export interface BotLook {face: string; accent: string; accessory: BotAccessory}

/** The eight looks, in the order the new-Bot form offers them (warm amber first, the default `folder`). */
export const BOT_LOOKS: Record<ProjectIcon, BotLook> = {
  folder: {face: '#FFE2A8', accent: '#E39A2D', accessory: 'sparkle'},
  code: {face: '#CFDDF0', accent: '#4F74A8', accessory: 'glasses'},
  rocket: {face: '#FFCDB8', accent: '#EE6B3B', accessory: 'antenna'},
  book: {face: '#DED4F4', accent: '#7E66C4', accessory: 'beret'},
  chart: {face: '#DADDE2', accent: '#6E7581', accessory: 'shades'},
  bolt: {face: '#C6EADB', accent: '#2F9670', accessory: 'headphones'},
  flask: {face: '#F8CFD8', accent: '#D25674', accessory: 'cap'},
  globe: {face: '#E2E8CC', accent: '#6F8C3C', accessory: 'sprout'},
};

/** Taku's eye ink (chatColors.botInk), the same in both appearances: the faces are light in both. */
const INK = '#1B1B1B';

/**
 * [size] dp square. The face is the middle 32 of a 48 unit box, so the accessory may run past it (an antenna above,
 * the headphones' cups at the sides) without the face changing size from one Bot to the next.
 */
export function BotAvatar({icon, size = 40, testID}: {icon: ProjectIcon; size?: number; testID?: string}) {
  const look = BOT_LOOKS[icon] ?? BOT_LOOKS.folder;
  const a = look.accessory;
  const hidden = a === 'shades';
  return <Svg testID={testID ?? `bot-avatar-${a}`} width={size} height={size} viewBox="0 0 48 48">
    {a === 'headphones' && <Path d="M9 25v-3a15 15 0 0 1 30 0v3" stroke={look.accent} strokeWidth={2.4} strokeLinecap="round" fill="none"/>}
    {/* Taku's face: 80 dp with 24 dp corners, here 32 with the same proportion. */}
    <Rect x={8} y={8} width={32} height={32} rx={9.6} fill={look.face}/>
    {/* The eyes: 10 × 24 dp capsules 8 dp apart, glancing up and right as Taku does when idle. */}
    {!hidden && <><Rect x={19.9} y={18.6} width={4} height={9.6} rx={2} fill={INK}/><Rect x={27.1} y={18.6} width={4} height={9.6} rx={2} fill={INK}/></>}
    {a === 'sparkle' && <><Path d="M39 3.5c.5 2.6 1.4 3.5 4 4-2.6.5-3.5 1.4-4 4-.5-2.6-1.4-3.5-4-4 2.6-.5 3.5-1.4 4-4Z" fill={look.accent}/>
      <Circle cx={44} cy={14} r={1.2} fill={look.accent}/></>}
    {a === 'glasses' && <><Rect x={18.4} y={17.2} width={7} height={12} rx={3} stroke={look.accent} strokeWidth={1.4} fill="none"/>
      <Rect x={25.6} y={17.2} width={7} height={12} rx={3} stroke={look.accent} strokeWidth={1.4} fill="none"/>
      <Path d="M18.4 20.4H14.6M32.6 20.4h1.8" stroke={look.accent} strokeWidth={1.4} strokeLinecap="round"/></>}
    {a === 'antenna' && <><Path d="M24 8V3.8" stroke={look.accent} strokeWidth={1.8} strokeLinecap="round"/><Circle cx={24} cy={3} r={2.2} fill={look.accent}/></>}
    {a === 'beret' && <><Path d="M9.5 13.2C10.4 7 21 4.6 30 5.6c5.4.6 8.6 3 8.4 6.1-.1 1.4-1.3 2-3.2 2.2-7.4.6-17.4.7-23.6.3-1.4-.1-2.2-.4-2.1-1Z" fill={look.accent}/>
      <Path d="M23.5 5.4l.4-2.4" stroke={look.accent} strokeWidth={1.8} strokeLinecap="round"/></>}
    {a === 'shades' && <><Path d="M14.5 20.2h19a1.2 1.2 0 0 1 1.2 1.3l-.4 3.1a3.4 3.4 0 0 1-3.4 2.9h-3.2a3.4 3.4 0 0 1-3.2-2.3l-.5-1.4-.5 1.4a3.4 3.4 0 0 1-3.2 2.3h-3.2a3.4 3.4 0 0 1-3.4-2.9l-.4-3.1a1.2 1.2 0 0 1 1.2-1.3Z" fill={INK}/>
      <Path d="M16.8 22.4h2.6M27.8 22.4h2.6" stroke={look.face} strokeWidth={1.2} strokeLinecap="round" opacity={0.7}/></>}
    {a === 'headphones' && <><Rect x={5.6} y={21} width={5.6} height={10} rx={2.8} fill={look.accent}/><Rect x={36.8} y={21} width={5.6} height={10} rx={2.8} fill={look.accent}/></>}
    {a === 'cap' && <><Path d="M9.6 15.5C9.8 8.4 15.6 5 24 5s14.2 3.4 14.4 10.5Z" fill={look.accent}/>
      <Rect x={30} y={13.4} width={14} height={3.2} rx={1.6} fill={look.accent}/><Circle cx={24} cy={5.2} r={1.3} fill={look.face}/></>}
    {a === 'sprout' && <><Path d="M24 8.5V4.5" stroke={look.accent} strokeWidth={1.6} strokeLinecap="round"/>
      <Path d="M24 5.2C23.6 2.2 20.6.9 17.8 1.6c.4 2.8 3 4.4 6.2 3.6ZM24 4.6c.6-2.6 3.4-3.6 5.8-2.8-.6 2.4-3.2 3.6-5.8 2.8Z" fill={look.accent}/></>}
  </Svg>;
}
