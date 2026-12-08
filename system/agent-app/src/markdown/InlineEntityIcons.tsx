/**
 * T3 Desktop / Web 1:1 inline entity icons & chips for Markdown prose.
 *
 * Renders a compact, baseline-aligned inline pill (12.5 dp vector icon + monospace/clean label)
 * with restrained dark/light surfaces and middle-truncation on narrow phone screens so long paths
 * never overflow the message bubble or inflate line height.
 */
import React, {memo} from 'react';
import {Linking, Platform, Pressable, StyleSheet, Text, View, useWindowDimensions} from 'react-native';
import Svg, {Circle, Path} from 'react-native-svg';
import {assistantBubbleContentWidth, chatColors, getChatAppearance, themed, themedStyles} from '../chat/chatTheme';
import {containsChinese} from '../theme';
import {isWebUrl} from '../native/MarkdownLinks';
import {useDocumentPreview} from '../documents/DocumentPreviewContext';
import {dispatchFileEntityOpen, type FileOpenHandler} from '../documents/documentTarget';
import {
  CHIP_CHROME_WIDTH,
  compactEntityLabel,
  inlineChipMaxWidth,
  type FileIconTone,
  type InlineEntity,
} from './inlineEntity';

interface EntityPalette {
  file: Record<FileIconTone, string>;
  folder: string;
  url: string;
  github: string;
  gitPr: string;
  gitBranch: string;
  gitCommit: string;
  chipBg: string;
  chipBorder: string;
  linkChipBg: string;
  linkChipBorder: string;
  linkText: string;
  entityText: string;
}

const palette = themed<EntityPalette>(() =>
  getChatAppearance() === 'dark'
    ? {
        file: {
          ts: '#60A5FA',
          data: '#FBBF24',
          doc: '#94A3B8',
          jvm: '#FB923C',
          diff: '#4ADE80',
          style: '#C084FC',
          systems: '#2DD4BF',
          generic: '#A1A1AA',
        },
        folder: '#F5C451',
        url: '#60A5FA',
        github: 'rgba(255,255,255,0.84)',
        gitPr: '#A78BFA',
        gitBranch: '#38BDF8',
        gitCommit: '#94A3B8',
        chipBg: 'rgba(255,255,255,0.075)',
        chipBorder: 'rgba(255,255,255,0.13)',
        linkChipBg: 'rgba(96,165,250,0.10)',
        linkChipBorder: 'rgba(96,165,250,0.22)',
        linkText: '#93C5FD',
        entityText: chatColors.textPrimary,
      }
    : {
        file: {
          ts: '#2563EB',
          data: '#B45309',
          doc: '#475569',
          jvm: '#C2410C',
          diff: '#15803D',
          style: '#7C3AED',
          systems: '#0F766E',
          generic: '#52525B',
        },
        folder: '#B7791F',
        url: '#2563EB',
        github: 'rgba(0,0,0,0.78)',
        gitPr: '#7C3AED',
        gitBranch: '#0284C7',
        gitCommit: '#475569',
        chipBg: 'rgba(0,0,0,0.045)',
        chipBorder: 'rgba(0,0,0,0.10)',
        linkChipBg: 'rgba(37,99,235,0.07)',
        linkChipBorder: 'rgba(37,99,235,0.18)',
        linkText: '#1D4ED8',
        entityText: chatColors.textPrimary,
      },
);

const ICON_SIZE = 12.5;
const MONO_LABEL_SIZE = 12.5;
const PROSE_LABEL_SIZE = 13.5;
const GITHUB_PATH =
  'M8 1.25C4.27 1.25 1.25 4.27 1.25 8C1.25 10.99 3.19 13.52 5.87 14.41C6.21 14.47 6.33 14.26 6.33 14.08C6.33 13.92 6.32 13.38 6.32 12.8C4.45 13.21 4.05 12 4.05 12C3.74 11.22 3.3 11.01 3.3 11.01C2.69 10.59 3.35 10.6 3.35 10.6C4.03 10.65 4.38 11.3 4.38 11.3C4.98 12.33 5.96 12.03 6.35 11.86C6.41 11.42 6.58 11.12 6.78 10.95C5.28 10.78 3.71 10.2 3.71 7.62C3.71 6.89 3.97 6.29 4.4 5.82C4.33 5.65 4.1 4.97 4.46 4.05C4.46 4.05 5.03 3.87 6.32 4.74C6.86 4.59 7.43 4.52 8 4.52C8.57 4.52 9.14 4.59 9.68 4.74C10.97 3.87 11.54 4.05 11.54 4.05C11.9 4.97 11.67 5.65 11.6 5.82C12.03 6.29 12.29 6.89 12.29 7.62C12.29 10.21 10.72 10.78 9.21 10.95C9.46 11.16 9.68 11.57 9.68 12.21C9.68 13.12 9.67 13.85 9.67 14.08C9.67 14.26 9.79 14.48 10.14 14.41C12.81 13.52 14.75 10.99 14.75 8C14.75 4.27 11.73 1.25 8 1.25Z';

function iconColorFor(entity: InlineEntity): string {
  switch (entity.kind) {
    case 'file':
      return palette.file[entity.fileTone ?? 'generic'];
    case 'folder':
      return palette.folder;
    case 'url':
      return palette.url;
    case 'github':
      return palette.github;
    case 'git-pr':
      return palette.gitPr;
    case 'git-branch':
      return palette.gitBranch;
    case 'git-commit':
      return palette.gitCommit;
  }
}

export const InlineEntityIcon = memo(function InlineEntityIcon({
  entity,
  size = ICON_SIZE,
}: {
  entity: InlineEntity;
  size?: number;
}) {
  const color = iconColorFor(entity);
  return (
    <Svg
      width={size}
      height={size}
      viewBox="0 0 16 16"
      accessibilityElementsHidden
      importantForAccessibility="no-hide-descendants">
      {entity.kind === 'file' ? (
        <Path
          d="M4 1.75H9.5L13 5.25V13.25C13 13.8 12.55 14.25 12 14.25H4C3.45 14.25 3 13.8 3 13.25V2.75C3 2.2 3.45 1.75 4 1.75ZM9.5 1.75V5.25H13M5.5 8.65H10.5M5.5 11.15H8.75"
          fill="none"
          stroke={color}
          strokeWidth={1.35}
          strokeLinecap="round"
          strokeLinejoin="round"
        />
      ) : entity.kind === 'folder' ? (
        <Path
          d="M2 4.25C2 3.56 2.56 3 3.25 3H6.15L7.45 4.5H12.75C13.44 4.5 14 5.06 14 5.75V12C14 12.69 13.44 13.25 12.75 13.25H3.25C2.56 13.25 2 12.69 2 12V4.25Z"
          fill="none"
          stroke={color}
          strokeWidth={1.35}
          strokeLinecap="round"
          strokeLinejoin="round"
        />
      ) : entity.kind === 'url' ? (
        <>
          <Circle cx={8} cy={8} r={6} fill="none" stroke={color} strokeWidth={1.3} />
          <Path
            d="M8 2C9.75 3.7 10.55 5.8 10.55 8C10.55 10.2 9.75 12.3 8 14C6.25 12.3 5.45 10.2 5.45 8C5.45 5.8 6.25 3.7 8 2ZM2.3 8H13.7"
            fill="none"
            stroke={color}
            strokeWidth={1.25}
            strokeLinecap="round"
            strokeLinejoin="round"
          />
        </>
      ) : entity.kind === 'github' ? (
        <Path d={GITHUB_PATH} fill={color} fillRule="evenodd" />
      ) : entity.kind === 'git-pr' ? (
        <>
          <Circle cx={4.25} cy={3.75} r={1.45} fill="none" stroke={color} strokeWidth={1.35} />
          <Circle cx={4.25} cy={12.25} r={1.45} fill="none" stroke={color} strokeWidth={1.35} />
          <Circle cx={11.75} cy={12.25} r={1.45} fill="none" stroke={color} strokeWidth={1.35} />
          <Path
            d="M4.25 5.25V10.75M11.75 10.75V6.25C11.75 4.87 10.63 3.75 9.25 3.75H7.75M9.25 2.25L7.5 3.75L9.25 5.25"
            fill="none"
            stroke={color}
            strokeWidth={1.35}
            strokeLinecap="round"
            strokeLinejoin="round"
          />
        </>
      ) : entity.kind === 'git-branch' ? (
        <>
          <Circle cx={4.5} cy={3.75} r={1.45} fill="none" stroke={color} strokeWidth={1.35} />
          <Circle cx={4.5} cy={12.25} r={1.45} fill="none" stroke={color} strokeWidth={1.35} />
          <Circle cx={11.5} cy={5.25} r={1.45} fill="none" stroke={color} strokeWidth={1.35} />
          <Path
            d="M4.5 5.25V10.75M11.5 6.75C11.5 9.1 9.6 10.45 6 10.75"
            fill="none"
            stroke={color}
            strokeWidth={1.35}
            strokeLinecap="round"
            strokeLinejoin="round"
          />
        </>
      ) : (
        <>
          <Circle cx={8} cy={8} r={2.35} fill="none" stroke={color} strokeWidth={1.35} />
          <Path
            d="M1.75 8H5.65M10.35 8H14.25"
            fill="none"
            stroke={color}
            strokeWidth={1.35}
            strokeLinecap="round"
          />
        </>
      )}
    </Svg>
  );
});

const openEntityUrl = (url: string) => {
  if (isWebUrl(url)) void Linking.openURL(url.trim()).catch(() => {});
};

/**
 * Compact T3-style inline entity chip that sits inside a React Native `<Text>` stream.
 * Height is fixed at 20 dp (within the 24 dp reply line height) with optical translateY alignment
 * so Android / Pixel 9 never inflates line spacing or splits the icon from its label.
 *
 * [maxWidth] is the chip's hard width bound, computed by the Markdown renderer from the real width of the block
 * it sits in (`inlineChipMaxWidth`). Android lays an inline view out as one unbreakable glyph, so the chip must fit
 * by itself: the label is shortened up front (a path keeps its last directory or file name) and the native middle
 * ellipsis and clip only cover the estimate's error.
 */
export const InlineEntityChip = memo(function InlineEntityChip({
  entity,
  chinese,
  maxWidth: maxWidthProp,
  onOpenFile,
}: {
  entity: InlineEntity;
  chinese: boolean;
  maxWidth?: number;
  onOpenFile?: FileOpenHandler;
}) {
  const {width, fontScale} = useWindowDimensions();
  const documentPreview = useDocumentPreview();
  const fileOpenHandler = onOpenFile ?? documentPreview?.openFile;
  const maxWidth = maxWidthProp ?? inlineChipMaxWidth(assistantBubbleContentWidth(width));
  const labelSize = (entity.mono ? MONO_LABEL_SIZE : PROSE_LABEL_SIZE) * (fontScale || 1);
  const label = compactEntityLabel(entity, maxWidth - CHIP_CHROME_WIDTH, labelSize);
  const isLink = Boolean(entity.url && isWebUrl(entity.url));
  const isInteractiveFile = entity.kind === 'file' && Boolean(fileOpenHandler);
  const labelIsChinese = containsChinese(entity.label);
  const labelFont = entity.mono
    ? 'TakuCode'
    : labelIsChinese || chinese
      ? 'TakuChinese'
      : 'TakuBody';

  const content = (
    <>
      <View style={styles.iconWrap}>
        <InlineEntityIcon entity={entity} />
      </View>
      <Text
        numberOfLines={1}
        ellipsizeMode="middle"
        style={[
          styles.label,
          {fontFamily: labelFont},
          entity.mono ? styles.monoLabel : styles.proseLabel,
          isLink ? styles.linkLabel : styles.entityLabel,
        ]}>
        {label}
      </Text>
    </>
  );

  if (isLink && entity.url) {
    const targetUrl = entity.url;
    return (
      <Pressable
        accessibilityRole="link"
        accessibilityLabel={entity.label}
        accessibilityHint={targetUrl}
        onPress={() => openEntityUrl(targetUrl)}
        style={({pressed}) => [
          styles.chip,
          styles.linkChip,
          {maxWidth},
          pressed && styles.pressed,
        ]}>
        {content}
      </Pressable>
    );
  }

  if (isInteractiveFile) {
    return (
      <Pressable
        accessibilityRole="button"
        accessibilityLabel={entity.label}
        onPress={() => { dispatchFileEntityOpen(entity, fileOpenHandler); }}
        style={({pressed}) => [
          styles.chip,
          styles.defaultChip,
          {maxWidth},
          pressed && styles.pressed,
        ]}>
        {content}
      </Pressable>
    );
  }

  return (
    <View accessible accessibilityLabel={entity.label} style={[styles.chip, styles.defaultChip, {maxWidth}]}>
      {content}
    </View>
  );
});

const styles = themedStyles(() =>
  StyleSheet.create({
    chip: {
      flexDirection: 'row',
      alignItems: 'center',
      height: 20,
      paddingHorizontal: 5,
      marginHorizontal: 2,
      borderRadius: 5,
      borderWidth: StyleSheet.hairlineWidth,
      gap: 4,
      minWidth: 0,
      flexShrink: 1,
      overflow: 'hidden',
      transform: [{translateY: Platform.OS === 'android' ? 3 : 2}],
    },
    defaultChip: {
      backgroundColor: palette.chipBg,
      borderColor: palette.chipBorder,
    },
    linkChip: {
      backgroundColor: palette.linkChipBg,
      borderColor: palette.linkChipBorder,
    },
    pressed: {
      opacity: 0.72,
    },
    iconWrap: {
      width: ICON_SIZE,
      height: ICON_SIZE,
      alignItems: 'center',
      justifyContent: 'center',
      flexShrink: 0,
    },
    label: {
      flexShrink: 1,
      includeFontPadding: false,
      lineHeight: 16,
    },
    monoLabel: {
      fontSize: MONO_LABEL_SIZE,
    },
    proseLabel: {
      fontSize: PROSE_LABEL_SIZE,
    },
    entityLabel: {
      color: palette.entityText,
    },
    linkLabel: {
      color: palette.linkText,
    },
  }),
);
