/**
 * A project's monochrome glyph (model/projects PROJECT_ICONS), drawn in the chat's stroke weight so it inks the same
 * as the Task glyphs in both appearances. Line art only: a project is told apart by its name, the glyph just helps
 * the eye find it.
 */
import React from 'react';
import Svg, {Circle, Path, Rect} from 'react-native-svg';
import type {ProjectIcon} from '../model/projects';
import {chatColors} from './chatTheme';

export function ProjectGlyph({icon, size = 20, color}: {icon: ProjectIcon; size?: number; color?: string}) {
  const ink = color ?? chatColors.textSecondary;
  const line = {stroke: ink, strokeWidth: 1.8, strokeLinecap: 'round' as const, strokeLinejoin: 'round' as const, fill: 'none'};
  return <Svg testID={`project-glyph-${icon}`} width={size} height={size} viewBox="0 0 24 24">
    {icon === 'code' ? <Path d="M8.5 7.5 4 12l4.5 4.5M15.5 7.5 20 12l-4.5 4.5M13.5 5l-3 14" {...line}/>
      : icon === 'rocket' ? <><Path d="M12 3c3 2 4.5 5.2 4.5 9l-2 3.5h-5l-2-3.5C7.5 8.2 9 5 12 3Z" {...line}/><Circle cx={12} cy={10} r={1.6} {...line}/>
        <Path d="M9.5 15.5 7 19h3.2M14.5 15.5 17 19h-3.2" {...line}/></>
        : icon === 'book' ? <Path d="M5 4.5h9.5A2.5 2.5 0 0 1 17 7v12.5H7.5A2.5 2.5 0 0 1 5 17V4.5ZM5 17a2.5 2.5 0 0 1 2.5-2.5H17M9 8.5h4.5" {...line}/>
          : icon === 'chart' ? <Path d="M4.5 19.5h15M7 16v-4M11 16V8M15 16v-6M19 16V5.5" {...line}/>
            : icon === 'bolt' ? <Path d="M13 3 5.5 13.5H11L10 21l8-11h-5.5L13 3Z" {...line}/>
              : icon === 'flask' ? <Path d="M9.5 3.5h5M10.5 3.5v5.2L5.4 18a1.7 1.7 0 0 0 1.5 2.5h10.2a1.7 1.7 0 0 0 1.5-2.5l-5.1-9.3V3.5M7.6 14.5h8.8" {...line}/>
                : icon === 'globe' ? <><Circle cx={12} cy={12} r={8} {...line}/><Path d="M4 12h16M12 4c2.2 2.3 3.2 5 3.2 8s-1 5.7-3.2 8c-2.2-2.3-3.2-5-3.2-8s1-5.7 3.2-8Z" {...line}/></>
                  : <><Rect x={3.5} y={6.5} width={17} height={12.5} rx={2} {...line}/><Path d="M3.5 9V6.2a1.7 1.7 0 0 1 1.7-1.7h4.2l2 2" {...line}/></>}
  </Svg>;
}
