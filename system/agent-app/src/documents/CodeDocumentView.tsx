/**
 * Monospace line-numbered code, JSON, YAML, log, and diff/patch reader with horizontal scrolling,
 * lightweight syntax highlighting, and automatic scroll + highlight for `:line` / `#L10-L20` targets.
 */
import React, {memo, useEffect, useMemo, useRef} from 'react';
import {ScrollView, StyleSheet, Text, View} from 'react-native';
import {chatColors, getChatAppearance, themed, themedStyles} from '../chat/chatTheme';
import {tokenizeCodeLines, type TokenKind} from './codeHighlighter';
import type {CodeLanguage} from './documentFormat';
import {isLineHighlighted} from './documentTarget';

const LINE_HEIGHT = 21;

interface CodePalette {
  surface: string;
  gutterBg: string;
  gutterBorder: string;
  gutterText: string;
  plain: string;
  keyword: string;
  string: string;
  number: string;
  comment: string;
  property: string;
  type: string;
  diffAddText: string;
  diffAddBg: string;
  diffDelText: string;
  diffDelBg: string;
  diffHunkText: string;
  diffHunkBg: string;
  diffMetaText: string;
  highlightBg: string;
  highlightBar: string;
  highlightGutterText: string;
}

const codePalette = themed<CodePalette>(() =>
  getChatAppearance() === 'dark'
    ? {
        surface: '#141416',
        gutterBg: '#19191C',
        gutterBorder: 'rgba(255,255,255,0.08)',
        gutterText: 'rgba(255,255,255,0.34)',
        plain: 'rgba(255,255,255,0.88)',
        keyword: '#FF7B72',
        string: '#A5D6FF',
        number: '#79C0FF',
        comment: '#8B949E',
        property: '#79C0FF',
        type: '#FFA657',
        diffAddText: '#7EE787',
        diffAddBg: 'rgba(46,160,67,0.16)',
        diffDelText: '#FFA198',
        diffDelBg: 'rgba(248,81,73,0.16)',
        diffHunkText: '#79C0FF',
        diffHunkBg: 'rgba(56,139,253,0.14)',
        diffMetaText: '#D2A8FF',
        highlightBg: 'rgba(250,204,21,0.16)',
        highlightBar: '#FACC15',
        highlightGutterText: '#FDE047',
      }
    : {
        surface: '#FAFAFB',
        gutterBg: '#F1F2F4',
        gutterBorder: 'rgba(0,0,0,0.08)',
        gutterText: 'rgba(0,0,0,0.38)',
        plain: '#1F2328',
        keyword: '#CF222E',
        string: '#0A3069',
        number: '#0550AE',
        comment: '#6E7781',
        property: '#0550AE',
        type: '#953800',
        diffAddText: '#116329',
        diffAddBg: 'rgba(46,160,67,0.12)',
        diffDelText: '#82071E',
        diffDelBg: 'rgba(207,34,46,0.11)',
        diffHunkText: '#0550AE',
        diffHunkBg: 'rgba(9,105,218,0.09)',
        diffMetaText: '#8250DF',
        highlightBg: 'rgba(234,179,8,0.18)',
        highlightBar: '#CA8A04',
        highlightGutterText: '#854D0E',
      },
);

function tokenColor(kind: TokenKind): string {
  switch (kind) {
    case 'keyword': return codePalette.keyword;
    case 'string': return codePalette.string;
    case 'number': return codePalette.number;
    case 'comment': return codePalette.comment;
    case 'property': return codePalette.property;
    case 'type': return codePalette.type;
    case 'diffAdd': return codePalette.diffAddText;
    case 'diffDel': return codePalette.diffDelText;
    case 'diffHunk': return codePalette.diffHunkText;
    case 'diffMeta': return codePalette.diffMetaText;
    default: return codePalette.plain;
  }
}

export interface CodeDocumentViewProps {
  content: string;
  language: CodeLanguage;
  targetLine?: number;
  targetEndLine?: number;
  bottomInset?: number;
}

export const CodeDocumentView = memo(function CodeDocumentView({
  content,
  language,
  targetLine,
  targetEndLine,
  bottomInset = 0,
}: CodeDocumentViewProps) {
  const verticalRef = useRef<React.ComponentRef<typeof ScrollView>>(null);
  const lines = useMemo(() => tokenizeCodeLines(content, language), [content, language]);
  const gutterWidth = Math.max(36, String(lines.length).length * 9 + 18);

  useEffect(() => {
    if (!targetLine || targetLine <= 1) return;
    const clamped = Math.min(targetLine, lines.length);
    const offsetY = Math.max(0, (clamped - 4) * LINE_HEIGHT);
    const timer = setTimeout(() => {
      verticalRef.current?.scrollTo({y: offsetY, animated: true});
    }, 60);
    return () => clearTimeout(timer);
  }, [targetLine, lines.length]);

  return (
    <ScrollView
      ref={verticalRef}
      style={styles.vertical}
      contentContainerStyle={[styles.verticalContent, {paddingBottom: bottomInset + 28}]}
      showsVerticalScrollIndicator>
      <ScrollView
        horizontal
        showsHorizontalScrollIndicator
        contentContainerStyle={styles.horizontalContent}>
        <View style={styles.table}>
          {lines.map(item => {
            const highlighted = isLineHighlighted(item.lineNumber, targetLine, targetEndLine);
            const rowBg = highlighted
              ? codePalette.highlightBg
              : item.lineKind === 'diffAdd'
                ? codePalette.diffAddBg
                : item.lineKind === 'diffDel'
                  ? codePalette.diffDelBg
                  : item.lineKind === 'diffHunk'
                    ? codePalette.diffHunkBg
                    : undefined;
            return (
              <View
                key={item.lineNumber}
                style={[styles.row, rowBg ? {backgroundColor: rowBg} : undefined]}>
                <View
                  style={[
                    styles.gutter,
                    {width: gutterWidth},
                    highlighted && {borderLeftWidth: 3, borderLeftColor: codePalette.highlightBar},
                  ]}>
                  <Text
                    style={[
                      styles.lineNumber,
                      highlighted && {color: codePalette.highlightGutterText, fontWeight: '600'},
                    ]}>
                    {item.lineNumber}
                  </Text>
                </View>
                <Text selectable style={styles.codeLine}>
                  {item.tokens.map((tok, idx) =>
                    tok.kind === 'plain' ? (
                      tok.text
                    ) : (
                      <Text key={idx} style={{color: tokenColor(tok.kind)}}>
                        {tok.text}
                      </Text>
                    ),
                  )}
                </Text>
              </View>
            );
          })}
        </View>
      </ScrollView>
    </ScrollView>
  );
});

const styles = themedStyles(() =>
  StyleSheet.create({
    vertical: {
      flex: 1,
      backgroundColor: codePalette.surface,
    },
    verticalContent: {
      paddingTop: 8,
    },
    horizontalContent: {
      minWidth: '100%',
    },
    table: {
      minWidth: '100%',
    },
    row: {
      flexDirection: 'row',
      alignItems: 'flex-start',
      minHeight: LINE_HEIGHT,
    },
    gutter: {
      paddingRight: 10,
      paddingLeft: 8,
      alignItems: 'flex-end',
      justifyContent: 'center',
      minHeight: LINE_HEIGHT,
      backgroundColor: codePalette.gutterBg,
      borderRightWidth: StyleSheet.hairlineWidth,
      borderRightColor: codePalette.gutterBorder,
    },
    lineNumber: {
      fontFamily: 'TakuCode',
      fontSize: 11.5,
      lineHeight: LINE_HEIGHT,
      color: codePalette.gutterText,
      includeFontPadding: false,
    },
    codeLine: {
      fontFamily: 'TakuCode',
      fontSize: 12.5,
      lineHeight: LINE_HEIGHT,
      color: codePalette.plain,
      paddingHorizontal: 12,
      includeFontPadding: false,
    },
    empty: {
      padding: 20,
      color: chatColors.textTertiary,
    },
  }),
);
