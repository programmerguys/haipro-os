/**
 * Restrained T3-aligned vector file-type glyph for Artifact cards and info sheet rows.
 * Free of Expo / native imports so it renders cleanly in host-side component tests.
 */
import React, {memo} from 'react';
import {StyleSheet, View} from 'react-native';
import Svg, {Circle, Path, Rect} from 'react-native-svg';
import {getChatAppearance, themed, themedStyles} from '../chat/chatTheme';
import {binaryCategoryOf, classifyDocumentFormat, type DocumentFormat} from './documentFormat';

interface GlyphTone {
  fg: string;
  bg: string;
  border: string;
}

interface GlyphPalette {
  markdown: GlyphTone;
  code: GlyphTone;
  diff: GlyphTone;
  image: GlyphTone;
  pdf: GlyphTone;
  binary: GlyphTone;
}

const glyphPalette = themed<GlyphPalette>(() =>
  getChatAppearance() === 'dark'
    ? {
        markdown: {fg: '#60A5FA', bg: 'rgba(96,165,250,0.12)', border: 'rgba(96,165,250,0.22)'},
        code: {fg: '#38BDF8', bg: 'rgba(56,189,248,0.12)', border: 'rgba(56,189,248,0.22)'},
        diff: {fg: '#4ADE80', bg: 'rgba(74,222,128,0.12)', border: 'rgba(74,222,128,0.22)'},
        image: {fg: '#C084FC', bg: 'rgba(192,132,252,0.12)', border: 'rgba(192,132,252,0.22)'},
        pdf: {fg: '#FB923C', bg: 'rgba(251,146,60,0.12)', border: 'rgba(251,146,60,0.22)'},
        binary: {fg: '#A1A1AA', bg: 'rgba(161,161,170,0.12)', border: 'rgba(161,161,170,0.22)'},
      }
    : {
        markdown: {fg: '#2563EB', bg: 'rgba(37,99,235,0.08)', border: 'rgba(37,99,235,0.18)'},
        code: {fg: '#0284C7', bg: 'rgba(2,132,199,0.08)', border: 'rgba(2,132,199,0.18)'},
        diff: {fg: '#15803D', bg: 'rgba(21,128,61,0.08)', border: 'rgba(21,128,61,0.18)'},
        image: {fg: '#7C3AED', bg: 'rgba(124,58,237,0.08)', border: 'rgba(124,58,237,0.18)'},
        pdf: {fg: '#C2410C', bg: 'rgba(194,65,12,0.08)', border: 'rgba(194,65,12,0.18)'},
        binary: {fg: '#52525B', bg: 'rgba(82,82,91,0.08)', border: 'rgba(82,82,91,0.16)'},
      },
);

function toneFor(path?: string, mimeType?: string): {format: DocumentFormat; tone: GlyphTone} {
  const format = classifyDocumentFormat(path, mimeType);
  if (format === 'binary') {
    const cat = binaryCategoryOf(path, mimeType);
    return {format, tone: cat === 'pdf' || cat === 'office' ? glyphPalette.pdf : glyphPalette.binary};
  }
  return {format, tone: glyphPalette[format]};
}

export const ArtifactTypeGlyph = memo(function ArtifactTypeGlyph({
  path,
  mimeType,
  boxSize = 34,
}: {
  path?: string;
  mimeType?: string;
  boxSize?: number;
}) {
  const {format, tone} = toneFor(path, mimeType);
  const iconSize = Math.round(boxSize * 0.5);
  return (
    <View
      style={[
        styles.badge,
        {
          width: boxSize,
          height: boxSize,
          borderRadius: Math.round(boxSize * 0.28),
          backgroundColor: tone.bg,
          borderColor: tone.border,
        },
      ]}
      accessibilityElementsHidden
      importantForAccessibility="no-hide-descendants">
      <Svg width={iconSize} height={iconSize} viewBox="0 0 16 16">
        {format === 'image' ? (
          <>
            <Rect
              x={2}
              y={2.5}
              width={12}
              height={11}
              rx={2}
              fill="none"
              stroke={tone.fg}
              strokeWidth={1.35}
            />
            <Circle cx={5.5} cy={6} r={1.1} fill={tone.fg} />
            <Path
              d="M3.2 11.8L6.4 8.6L8.8 10.8L10.6 9.1L12.8 11.8"
              fill="none"
              stroke={tone.fg}
              strokeWidth={1.3}
              strokeLinecap="round"
              strokeLinejoin="round"
            />
          </>
        ) : format === 'code' ? (
          <>
            <Path
              d="M5.6 5.2L2.6 8L5.6 10.8M10.4 5.2L13.4 8L10.4 10.8M8.8 3.6L7.2 12.4"
              fill="none"
              stroke={tone.fg}
              strokeWidth={1.35}
              strokeLinecap="round"
              strokeLinejoin="round"
            />
          </>
        ) : format === 'diff' ? (
          <>
            <Path
              d="M4 1.75H9.5L13 5.25V13.25C13 13.8 12.55 14.25 12 14.25H4C3.45 14.25 3 13.8 3 13.25V2.75C3 2.2 3.45 1.75 4 1.75ZM9.5 1.75V5.25H13"
              fill="none"
              stroke={tone.fg}
              strokeWidth={1.3}
              strokeLinecap="round"
              strokeLinejoin="round"
            />
            <Path
              d="M8 7V10M6.5 8.5H9.5M6.5 11.5H9.5"
              fill="none"
              stroke={tone.fg}
              strokeWidth={1.3}
              strokeLinecap="round"
            />
          </>
        ) : (
          <Path
            d="M4 1.75H9.5L13 5.25V13.25C13 13.8 12.55 14.25 12 14.25H4C3.45 14.25 3 13.8 3 13.25V2.75C3 2.2 3.45 1.75 4 1.75ZM9.5 1.75V5.25H13M5.5 8.65H10.5M5.5 11.15H8.75"
            fill="none"
            stroke={tone.fg}
            strokeWidth={1.35}
            strokeLinecap="round"
            strokeLinejoin="round"
          />
        )}
      </Svg>
    </View>
  );
});

const styles = themedStyles(() =>
  StyleSheet.create({
    badge: {
      alignItems: 'center',
      justifyContent: 'center',
      borderWidth: StyleSheet.hairlineWidth,
      flexShrink: 0,
    },
  }),
);
