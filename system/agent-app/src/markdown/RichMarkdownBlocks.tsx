/**
 * React Native Markdown block renderer for blocks that contain T3-style inline entity chips.
 *
 * Mirrors `replyStyle(chinese)` in `src/native/Markdown.tsx` so rich blocks sit seamlessly next to
 * `EnrichedMarkdownText` blocks (fenced code, tables, plain prose) with identical typography,
 * rhythm, list indentation, and blockquote styling.
 */
import React, {Fragment, memo} from 'react';
import {Linking, StyleSheet, Text, View, useWindowDimensions} from 'react-native';
import {assistantBubbleContentWidth, chatColors, chatMetrics, getChatAppearance, themed, themedStyles} from '../chat/chatTheme';
import {isWebUrl} from '../native/MarkdownLinks';
import {
  classifyInlineCode,
  classifyLink,
  inlineChipMaxWidth,
  MARKDOWN_LIST_INDENT,
  MARKDOWN_QUOTE_INDENT,
  tokenizeInlineText,
} from './inlineEntity';
import type {FileOpenHandler} from '../documents/documentTarget';
import type {MdastNode} from './markdownBlocks';
import {InlineEntityChip} from './InlineEntityIcons';

const surfaceColors = themed(() =>
  getChatAppearance() === 'dark'
    ? {control: '#303030', subtle: chatColors.fillControl, muted: chatColors.textTertiary}
    : {control: 'rgba(0,0,0,0.06)', subtle: chatColors.fillControl, muted: chatColors.textTertiary},
);

function linkTextOf(node: MdastNode): string {
  if (node.type === 'text' || node.type === 'inlineCode') return node.value ?? '';
  return node.children?.map(linkTextOf).join('') ?? '';
}

function renderInlineNodes(
  nodes: MdastNode[] | undefined,
  chinese: boolean,
  gitContext: boolean,
  keyPrefix: string,
  chipMaxWidth: number,
  onOpenFile?: FileOpenHandler,
): React.ReactNode {
  if (!nodes?.length) return null;
  return nodes.map((node, index) => {
    const key = `${keyPrefix}.${index}`;
    switch (node.type) {
      case 'text': {
        const parts = tokenizeInlineText(node.value ?? '', gitContext);
        return (
          <Fragment key={key}>
            {parts.map((part, pIdx) =>
              part.kind === 'entity' ? (
                <InlineEntityChip key={`${key}.e${pIdx}`} entity={part.entity} chinese={chinese} maxWidth={chipMaxWidth} onOpenFile={onOpenFile} />
              ) : (
                <Fragment key={`${key}.t${pIdx}`}>{part.text}</Fragment>
              ),
            )}
          </Fragment>
        );
      }
      case 'inlineCode': {
        const value = node.value ?? '';
        const entity = classifyInlineCode(value);
        if (entity) {
          return <InlineEntityChip key={key} entity={entity} chinese={chinese} maxWidth={chipMaxWidth} onOpenFile={onOpenFile} />;
        }
        return (
          <Text key={key} style={styles.inlineCode}>
            {` ${value} `}
          </Text>
        );
      }
      case 'link': {
        const label = linkTextOf(node);
        const entity = classifyLink(label, node.url);
        if (entity) {
          return <InlineEntityChip key={key} entity={entity} chinese={chinese} maxWidth={chipMaxWidth} onOpenFile={onOpenFile} />;
        }
        const url = node.url;
        if (url && isWebUrl(url)) {
          return (
            <Text
              key={key}
              style={styles.link}
              accessibilityRole="link"
              onPress={() => void Linking.openURL(url.trim()).catch(() => {})}>
              {renderInlineNodes(node.children, chinese, gitContext, key, chipMaxWidth, onOpenFile)}
            </Text>
          );
        }
        return <Fragment key={key}>{renderInlineNodes(node.children, chinese, gitContext, key, chipMaxWidth, onOpenFile)}</Fragment>;
      }
      case 'strong':
        return (
          <Text key={key} style={chinese ? styles.strongChinese : styles.strongLatin}>
            {renderInlineNodes(node.children, chinese, gitContext, key, chipMaxWidth, onOpenFile)}
          </Text>
        );
      case 'emphasis':
        return (
          <Text key={key} style={styles.emphasis}>
            {renderInlineNodes(node.children, chinese, gitContext, key, chipMaxWidth, onOpenFile)}
          </Text>
        );
      case 'delete':
        return (
          <Text key={key} style={styles.strike}>
            {renderInlineNodes(node.children, chinese, gitContext, key, chipMaxWidth, onOpenFile)}
          </Text>
        );
      case 'break':
        return <Fragment key={key}>{'\n'}</Fragment>;
      default:
        return node.children?.length ? (
          <Fragment key={key}>{renderInlineNodes(node.children, chinese, gitContext, key, chipMaxWidth, onOpenFile)}</Fragment>
        ) : (
          <Fragment key={key}>{node.value ?? ''}</Fragment>
        );
    }
  });
}

function renderBlockNode(
  node: MdastNode,
  chinese: boolean,
  gitContext: boolean,
  trailing: boolean,
  keyPrefix: string,
  available: number,
  onOpenFile?: FileOpenHandler,
): React.ReactNode {
  const bodyStyle = chinese ? styles.bodyChinese : styles.bodyLatin;
  switch (node.type) {
    case 'paragraph':
      return (
        <Text key={keyPrefix} style={[bodyStyle, trailing && styles.blockGap]}>
          {renderInlineNodes(node.children, chinese, gitContext, keyPrefix, inlineChipMaxWidth(available), onOpenFile)}
        </Text>
      );
    case 'heading': {
      const depth = node.depth ?? 3;
      const headingStyle =
        depth === 1
          ? styles.h1
          : depth === 2
            ? styles.h2
            : depth === 3
              ? styles.h3
              : styles.h4;
      return (
        <Text key={keyPrefix} style={[headingStyle, trailing && styles.blockGap]}>
          {renderInlineNodes(node.children, chinese, gitContext, keyPrefix, inlineChipMaxWidth(available), onOpenFile)}
        </Text>
      );
    }
    case 'blockquote': {
      const children = node.children ?? [];
      return (
        <View key={keyPrefix} style={[styles.blockquote, trailing && styles.blockGap]}>
          {children.map((child, idx) =>
            renderBlockNode(child, chinese, gitContext, idx < children.length - 1, `${keyPrefix}.q${idx}`,
              available - MARKDOWN_QUOTE_INDENT, onOpenFile),
          )}
        </View>
      );
    }
    case 'list': {
      const items = node.children ?? [];
      const start = node.start ?? 1;
      return (
        <View key={keyPrefix} style={[styles.list, trailing && styles.blockGap]}>
          {items.map((item, idx) => {
            const marker = node.ordered ? `${start + idx}.` : '•';
            const itemChildren = item.children ?? [];
            return (
              <View key={`${keyPrefix}.li${idx}`} style={[styles.listItem, idx < items.length - 1 && styles.listItemGap]}>
                <Text style={[bodyStyle, styles.listMarker]}>{marker}</Text>
                <View style={styles.listContent}>
                  {itemChildren.map((child, cIdx) =>
                    renderBlockNode(
                      child,
                      chinese,
                      gitContext,
                      cIdx < itemChildren.length - 1,
                      `${keyPrefix}.li${idx}.${cIdx}`,
                      available - MARKDOWN_LIST_INDENT,
                      onOpenFile,
                    ),
                  )}
                </View>
              </View>
            );
          })}
        </View>
      );
    }
    default:
      return (
        <Text key={keyPrefix} style={[bodyStyle, trailing && styles.blockGap]}>
          {renderInlineNodes(node.children, chinese, gitContext, keyPrefix, inlineChipMaxWidth(available), onOpenFile)}
        </Text>
      );
  }
}

/**
 * One Markdown block with inline entity chips. [contentWidth] is the widest the block can be laid out (dp); it
 * defaults to a chat reply bubble's content width, and every chip in the block — less each list / quote indent above
 * it — is bounded by it, so a long path can never push past the bubble or page edge (see `inlineChipMaxWidth`).
 */
export const RichMarkdownBlock = memo(function RichMarkdownBlock({
  node,
  chinese,
  gitContext,
  trailing,
  onOpenFile,
  contentWidth,
}: {
  node: MdastNode;
  chinese: boolean;
  gitContext: boolean;
  trailing: boolean;
  onOpenFile?: FileOpenHandler;
  contentWidth?: number;
}) {
  const {width} = useWindowDimensions();
  const available = contentWidth ?? assistantBubbleContentWidth(width);
  return <View style={styles.width}>{renderBlockNode(node, chinese, gitContext, trailing, 'b', available, onOpenFile)}</View>;
});

const styles = themedStyles(() =>
  StyleSheet.create({
    width: {alignSelf: 'stretch'},
    blockGap: {marginBottom: chatMetrics.replyGap},
    bodyLatin: {
      fontFamily: 'TakuBody',
      fontSize: 16,
      lineHeight: 24,
      color: chatColors.textSecondary,
      includeFontPadding: false,
    },
    bodyChinese: {
      fontFamily: 'TakuChinese',
      fontSize: 16,
      lineHeight: 24,
      color: chatColors.textSecondary,
      includeFontPadding: false,
    },
    h1: {
      fontFamily: 'TakuChineseMedium',
      fontSize: 24,
      lineHeight: 32,
      marginTop: 16,
      color: chatColors.textSecondary,
      includeFontPadding: false,
    },
    h2: {
      fontFamily: 'TakuChineseMedium',
      fontSize: 20,
      lineHeight: 29,
      marginTop: 12,
      color: chatColors.textSecondary,
      includeFontPadding: false,
    },
    h3: {
      fontFamily: 'TakuChineseMedium',
      fontSize: 18,
      lineHeight: 27,
      marginTop: 12,
      color: chatColors.textSecondary,
      includeFontPadding: false,
    },
    h4: {
      fontFamily: 'TakuChineseMedium',
      fontSize: 16,
      lineHeight: 26,
      color: chatColors.textSecondary,
      includeFontPadding: false,
    },
    strongLatin: {
      fontFamily: 'TakuBodyMedium',
      fontWeight: 'normal',
      color: chatColors.textSecondary,
    },
    strongChinese: {
      fontFamily: 'TakuChineseMedium',
      fontWeight: 'normal',
      color: chatColors.textSecondary,
    },
    emphasis: {
      fontStyle: 'italic',
    },
    strike: {
      textDecorationLine: 'line-through',
    },
    link: {
      color: chatColors.textSecondary,
      textDecorationLine: 'underline',
    },
    inlineCode: {
      fontFamily: 'TakuCode',
      fontSize: 14,
      color: chatColors.textSecondary,
      backgroundColor: surfaceColors.control,
    },
    blockquote: {
      borderLeftColor: surfaceColors.muted,
      borderLeftWidth: 3,
      padding: 10,
      borderRadius: 8,
      backgroundColor: surfaceColors.subtle,
    },
    list: {
      alignSelf: 'stretch',
    },
    listItem: {
      flexDirection: 'row',
      alignItems: 'flex-start',
      paddingLeft: 8,
    },
    listItemGap: {
      marginBottom: 4,
    },
    listMarker: {
      width: 20,
      marginRight: 4,
      textAlign: 'right',
    },
    listContent: {
      flex: 1,
      minWidth: 0,
    },
  }),
);
