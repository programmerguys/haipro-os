/**
 * Full-width native Markdown document renderer for the fullscreen viewer.
 * Reuses `EnrichedMarkdownText` + `RichMarkdownBlock` without narrow chat-bubble margins.
 */
import React, {memo, useMemo, useState} from 'react';
import {Linking, ScrollView, StyleSheet, View, useWindowDimensions} from 'react-native';
import {EnrichedMarkdownText, type MarkdownStyle} from 'react-native-enriched-markdown';
import {chatColors, chatMetrics, getChatAppearance, themed, themedStyles} from '../chat/chatTheme';
import {splitMarkdownRenderBlocks} from '../markdown/markdownBlocks';
import {RichMarkdownBlock} from '../markdown/RichMarkdownBlocks';
import {isWebUrl} from '../native/MarkdownLinks';
import {colors as baseColors, containsChinese} from '../theme';

const mdColors = themed(() => ({
  ...baseColors,
  ink: chatColors.textPrimary,
  secondary: chatColors.textSecondary,
  muted: chatColors.textTertiary,
  border: chatColors.hairline,
  subtle: chatColors.fillControl,
  ...(getChatAppearance() === 'dark'
    ? {control: '#2C2C30', page: '#141416', surface: '#1E1E22'}
    : {control: 'rgba(0,0,0,0.06)', page: '#F6F7F9', surface: '#FFFFFF'}),
}));

const syntax = themed(() =>
  getChatAppearance() === 'dark'
    ? {
        keyword: '#FF7B72', string: '#A5D6FF', number: '#79C0FF', constant: '#79C0FF', comment: '#8B949E',
        function: '#D2A8FF', type: '#FFA657', property: '#79C0FF', tag: '#7EE787', attribute: '#79C0FF',
      }
    : {
        keyword: '#CF222E', string: '#0A3069', number: '#0550AE', constant: '#0550AE', comment: '#6E7781',
        function: '#8250DF', type: '#953800', property: '#0550AE', tag: '#116329', attribute: '#0550AE',
      },
);

function buildDocumentMarkdownStyle(chinese: boolean): MarkdownStyle {
  const body = {
    fontFamily: chinese ? 'TakuChinese' : 'TakuBody',
    fontSize: 16,
    lineHeight: 26,
    color: mdColors.ink,
    marginTop: 0,
    marginBottom: 14,
  };
  const heading = {...body, fontFamily: 'TakuChineseMedium', fontWeight: 'normal' as const};
  const medium = chinese ? 'TakuChineseMedium' : 'TakuBodyMedium';
  return {
    paragraph: body,
    h1: {...heading, fontSize: 25, lineHeight: 34, marginTop: 18, marginBottom: 12},
    h2: {...heading, fontSize: 21, lineHeight: 30, marginTop: 16, marginBottom: 10},
    h3: {...heading, fontSize: 18, lineHeight: 27, marginTop: 14, marginBottom: 8},
    h4: heading,
    h5: heading,
    h6: heading,
    list: {...body, marginLeft: 22, gapWidth: 8, bulletColor: mdColors.secondary, markerColor: mdColors.secondary, marginBottom: chatMetrics.replyGap},
    strong: {fontFamily: medium, fontWeight: 'normal', color: mdColors.ink},
    link: {fontFamily: body.fontFamily, color: getChatAppearance() === 'dark' ? '#93C5FD' : '#1D4ED8', underline: true},
    blockquote: {
      ...body,
      borderColor: mdColors.muted,
      borderWidth: 3,
      gapWidth: 8,
      padding: 12,
      borderRadius: 8,
      backgroundColor: mdColors.subtle,
    },
    code: {fontFamily: 'TakuCode', fontSize: 14, color: mdColors.ink, backgroundColor: mdColors.control},
    codeBlock: {
      ...body,
      fontFamily: 'TakuCode',
      fontSize: 13,
      lineHeight: 21,
      backgroundColor: mdColors.surface,
      borderColor: mdColors.border,
      borderWidth: 1,
      borderRadius: 10,
      padding: 12,
      syntaxColors: {
        ...syntax,
        operator: mdColors.ink,
        punctuation: mdColors.ink,
        variable: mdColors.ink,
        embedded: mdColors.ink,
      },
    },
    table: {
      ...body,
      fontSize: 14,
      lineHeight: 22,
      headerFontFamily: 'TakuChineseMedium',
      headerBackgroundColor: mdColors.control,
      headerTextColor: mdColors.ink,
      rowEvenBackgroundColor: mdColors.surface,
      rowOddBackgroundColor: mdColors.page,
      borderColor: mdColors.border,
      borderWidth: 1,
      borderRadius: 8,
      cellPaddingHorizontal: 12,
      cellPaddingVertical: 8,
    },
    thematicBreak: {color: mdColors.border, height: 1, marginTop: 14, marginBottom: 14},
  };
}

const documentStyles = themed(() => ({
  latin: buildDocumentMarkdownStyle(false),
  chinese: buildDocumentMarkdownStyle(true),
}));

const mdFlags = {latexMath: false};
const DOCUMENT_GUTTER = 16;
const openWebLink = ({url}: {url: string}) => {
  if (isWebUrl(url)) void Linking.openURL(url.trim()).catch(() => {});
};

export interface DocumentMarkdownViewProps {
  markdown: string;
  onOpenFile?: (path: string, line?: number, endLine?: number) => void;
  bottomInset?: number;
}

export const DocumentMarkdownView = memo(function DocumentMarkdownView({
  markdown,
  onOpenFile,
  bottomInset = 0,
}: DocumentMarkdownViewProps) {
  const chinese = useMemo(() => containsChinese(markdown), [markdown]);
  const blocks = useMemo(() => splitMarkdownRenderBlocks(markdown), [markdown]);
  const style = chinese ? documentStyles.chinese : documentStyles.latin;
  // The page's own content width bounds its inline chips (it is set by the viewer, not by the content, so measuring
  // it cannot feed back); before the first layout, the full-screen viewer's width less its gutters.
  const {width: windowWidth} = useWindowDimensions();
  const [measuredWidth, setMeasuredWidth] = useState<number | null>(null);
  const contentWidth = measuredWidth ?? Math.max(0, windowWidth - DOCUMENT_GUTTER * 2);

  return (
    <ScrollView
      style={styles.scroll}
      contentContainerStyle={[styles.content, {paddingBottom: bottomInset + 36}]}
      showsVerticalScrollIndicator>
      <View style={styles.inner} onLayout={event => {
        const next = Math.round(event.nativeEvent.layout.width);
        setMeasuredWidth(previous => (previous === next ? previous : next));
      }}>
        {blocks.map((block, index) => {
          const isLast = index === blocks.length - 1;
          return block.kind === 'native' ? (
            <EnrichedMarkdownText
              key={index}
              markdown={block.text}
              markdownStyle={style}
              flavor="github"
              selectable
              allowFontScaling
              allowTrailingMargin={!isLast}
              streamingAnimation={false}
              textBreakStrategy="simple"
              md4cFlags={mdFlags}
              enableTaskListItemToggle={false}
              onLinkPress={openWebLink}
              containerStyle={styles.width}
            />
          ) : (
            <RichMarkdownBlock
              key={index}
              node={block.node}
              chinese={chinese}
              gitContext={block.gitContext}
              trailing={!isLast}
              onOpenFile={onOpenFile}
              contentWidth={contentWidth}
            />
          );
        })}
      </View>
    </ScrollView>
  );
});

const styles = themedStyles(() =>
  StyleSheet.create({
    scroll: {
      flex: 1,
    },
    content: {
      paddingHorizontal: DOCUMENT_GUTTER,
      paddingTop: 14,
    },
    inner: {
      alignSelf: 'stretch',
    },
    width: {
      alignSelf: 'stretch',
    },
  }),
);
