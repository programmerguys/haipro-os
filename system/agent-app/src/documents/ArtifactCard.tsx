/**
 * High-craft Artifact deliverable card rendered below an assistant reply in the chat stream.
 * Displays file type icon, bold title, 1–2 line summary, compact format/size metadata, and a subtle
 * right-aligned "Read / 全屏阅读 ›" cue; tapping opens `DocumentPreviewModal` via `useDocumentPreview().openArtifact(...)`.
 */
import React, {memo} from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';
import Svg, {Path} from 'react-native-svg';
import {chatColors, chatType, getChatAppearance, themed, themedStyles} from '../chat/chatTheme';
import type {Language} from '../i18n';
import {containsChinese} from '../theme';
import {ArtifactTypeGlyph} from './ArtifactGlyph';
import {useDocumentPreview} from './DocumentPreviewContext';
import type {ArtifactSummary} from './documentClientCore';
import {documentBadgeLabel} from './documentFormat';
import {documentTextFor} from './documentI18n';
import {formatByteSize} from './documentTarget';

interface CardPalette {
  surface: string;
  surfacePressed: string;
  border: string;
  badgeBg: string;
  actionText: string;
}

const cardPalette = themed<CardPalette>(() =>
  getChatAppearance() === 'dark'
    ? {
        surface: 'rgba(255,255,255,0.055)',
        surfacePressed: 'rgba(255,255,255,0.10)',
        border: 'rgba(255,255,255,0.13)',
        badgeBg: 'rgba(255,255,255,0.08)',
        actionText: 'rgba(255,255,255,0.74)',
      }
    : {
        surface: 'rgba(255,255,255,0.88)',
        surfacePressed: 'rgba(0,0,0,0.05)',
        border: 'rgba(0,0,0,0.09)',
        badgeBg: 'rgba(0,0,0,0.055)',
        actionText: 'rgba(0,0,0,0.68)',
      },
);

export interface ArtifactCardProps {
  artifact: ArtifactSummary;
  language: Language;
  onPress?: (artifact: ArtifactSummary) => void;
  testID?: string;
}

export const ArtifactCard = memo(function ArtifactCard({
  artifact,
  language,
  onPress,
  testID,
}: ArtifactCardProps) {
  const documentPreview = useDocumentPreview();
  const t = documentTextFor(language);
  const zh = language === 'zh';
  const title = artifact.title.trim() || t('artifactUntitled');
  const summary = artifact.summary?.trim() || '';
  const badge = documentBadgeLabel(artifact.path || title, artifact.mimeType);
  const sizeText = artifact.sizeBytes && artifact.sizeBytes > 0 ? formatByteSize(artifact.sizeBytes) : '';
  const metaParts = [sizeText, artifact.nodeId ?? ''].filter(Boolean).join(' · ');
  const readLabel = t('artifactReadAction');

  const handlePress = () => {
    if (onPress) {
      onPress(artifact);
      return;
    }
    documentPreview?.openArtifact(artifact);
  };

  return (
    <Pressable
      testID={testID ?? `artifact-card-${artifact.artifactId}`}
      accessibilityRole="button"
      accessibilityLabel={`${title}, ${readLabel}`}
      onPress={handlePress}
      style={({pressed}) => [styles.card, pressed && styles.cardPressed]}>
      <ArtifactTypeGlyph path={artifact.path || title} mimeType={artifact.mimeType} boxSize={36} />
      <View style={styles.body}>
        <Text
          testID={`artifact-card-title-${artifact.artifactId}`}
          numberOfLines={2}
          style={[chatType.bodyMdMedium(containsChinese(title)), styles.title]}>
          {title}
        </Text>
        {!!summary && (
          <Text
            testID={`artifact-card-summary-${artifact.artifactId}`}
            numberOfLines={2}
            style={[chatType.bodySm(containsChinese(summary)), styles.summary]}>
            {summary}
          </Text>
        )}
        <View style={styles.footer}>
          <View style={styles.metaGroup}>
            <View style={styles.typePill}>
              <Text style={[chatType.bodySm(), styles.typePillText]}>{badge}</Text>
            </View>
            {!!metaParts && (
              <Text numberOfLines={1} style={[chatType.bodySm(false), styles.metaText]}>
                {metaParts}
              </Text>
            )}
          </View>
          <View style={styles.readHint}>
            <Text style={[chatType.bodySmMedium(zh), styles.readText]}>{readLabel}</Text>
            <Svg width={13} height={13} viewBox="0 0 16 16" accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
              <Path
                d="M6 3.75L10.25 8L6 12.25"
                fill="none"
                stroke={cardPalette.actionText}
                strokeWidth={1.65}
                strokeLinecap="round"
                strokeLinejoin="round"
              />
            </Svg>
          </View>
        </View>
      </View>
    </Pressable>
  );
});

export interface ArtifactCardListProps {
  artifacts: readonly ArtifactSummary[];
  language: Language;
  onPress?: (artifact: ArtifactSummary) => void;
  testID?: string;
}

export const ArtifactCardList = memo(function ArtifactCardList({
  artifacts,
  language,
  onPress,
  testID,
}: ArtifactCardListProps) {
  if (!artifacts.length) return null;
  return (
    <View testID={testID ?? 'artifact-card-list'} style={styles.list}>
      {artifacts.map(artifact => (
        <ArtifactCard
          key={artifact.artifactId}
          artifact={artifact}
          language={language}
          onPress={onPress}
        />
      ))}
    </View>
  );
});

const styles = themedStyles(() =>
  StyleSheet.create({
    list: {
      marginTop: 10,
      gap: 8,
    },
    card: {
      flexDirection: 'row',
      alignItems: 'flex-start',
      gap: 12,
      paddingHorizontal: 14,
      paddingVertical: 12,
      borderRadius: 14,
      backgroundColor: cardPalette.surface,
      borderWidth: StyleSheet.hairlineWidth,
      borderColor: cardPalette.border,
    },
    cardPressed: {
      backgroundColor: cardPalette.surfacePressed,
      opacity: 0.9,
    },
    body: {
      flex: 1,
      minWidth: 0,
      gap: 4,
    },
    title: {
      color: chatColors.textPrimary,
      fontWeight: '600',
    },
    summary: {
      color: chatColors.textSecondary,
      lineHeight: 18,
    },
    footer: {
      flexDirection: 'row',
      alignItems: 'center',
      justifyContent: 'space-between',
      gap: 8,
      marginTop: 4,
    },
    metaGroup: {
      flexDirection: 'row',
      alignItems: 'center',
      gap: 6,
      flexShrink: 1,
      minWidth: 0,
    },
    typePill: {
      paddingHorizontal: 6,
      paddingVertical: 1.5,
      borderRadius: 5,
      backgroundColor: cardPalette.badgeBg,
    },
    typePillText: {
      fontSize: 11,
      lineHeight: 14,
      fontFamily: 'TakuCode',
      color: chatColors.textTertiary,
    },
    metaText: {
      fontSize: 11.5,
      color: chatColors.textTertiary,
      flexShrink: 1,
    },
    readHint: {
      flexDirection: 'row',
      alignItems: 'center',
      gap: 2,
      flexShrink: 0,
    },
    readText: {
      fontSize: 12,
      color: cardPalette.actionText,
    },
  }),
);
