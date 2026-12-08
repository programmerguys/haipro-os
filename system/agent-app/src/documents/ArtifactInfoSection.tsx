/**
 * Reusable "Documents & Artifacts" section for BotSettingsSheet and Single Chat AllTasksSheet.
 * Pure UI + callback-driven loader so it works cleanly in both runtime and host-side sheet tests
 * without importing Expo / native modules.
 */
import React, {useEffect, useState} from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';
import Svg, {Path} from 'react-native-svg';
import {chatColors, chatType, themedStyles} from '../chat/chatTheme';
import type {Language} from '../i18n';
import {containsChinese} from '../theme';
import {ArtifactTypeGlyph} from './ArtifactGlyph';
import type {ArtifactSummary} from './documentClientCore';
import {documentBadgeLabel} from './documentFormat';
import {documentTextFor} from './documentI18n';
import {formatByteSize} from './documentTarget';

export interface ArtifactInfoSectionProps {
  language: Language;
  /** Controlled list of artifacts (when provided, skips `loadArtifacts`). */
  artifacts?: readonly ArtifactSummary[];
  /** Async loader invoked when the sheet opens and `artifacts` is not supplied. */
  loadArtifacts?: () => Promise<readonly ArtifactSummary[]>;
  /** Called when the user taps an artifact row to open `DocumentPreviewModal`. */
  onOpenArtifact?: (artifact: ArtifactSummary) => void;
  /** TestID prefix (`bot-settings-artifacts` or `all-tasks-artifacts`). */
  testIDPrefix?: string;
}

function formatArtifactTime(createdAt: number | undefined): string {
  if (!createdAt || !Number.isFinite(createdAt) || createdAt <= 0) return '';
  const date = new Date(createdAt);
  if (Number.isNaN(date.getTime())) return '';
  const mm = String(date.getMonth() + 1).padStart(2, '0');
  const dd = String(date.getDate()).padStart(2, '0');
  const hh = String(date.getHours()).padStart(2, '0');
  const min = String(date.getMinutes()).padStart(2, '0');
  return `${mm}-${dd} ${hh}:${min}`;
}

export function ArtifactInfoSection({
  language,
  artifacts: controlledArtifacts,
  loadArtifacts,
  onOpenArtifact,
  testIDPrefix = 'info-artifacts',
}: ArtifactInfoSectionProps) {
  const t = documentTextFor(language);
  const zh = language === 'zh';
  const [fetchState, setFetchState] = useState<{
    loader: () => Promise<readonly ArtifactSummary[]>;
    items: readonly ArtifactSummary[];
    failed: boolean;
  } | null>(null);

  useEffect(() => {
    if (controlledArtifacts !== undefined || !loadArtifacts) return;
    let cancelled = false;
    void loadArtifacts()
      .then(items => {
        if (cancelled) return;
        setFetchState({loader: loadArtifacts, items, failed: false});
      })
      .catch(error => {
        if (cancelled) return;
        const code = typeof error === 'object' && error !== null && 'code' in error
          ? String((error as {code?: unknown}).code ?? '')
          : '';
        setFetchState({loader: loadArtifacts, items: [], failed: code !== 'UNSUPPORTED_ACTION'});
      });
    return () => {
      cancelled = true;
    };
  }, [controlledArtifacts, loadArtifacts]);

  const isControlled = controlledArtifacts !== undefined;
  const settled = !isControlled && Boolean(loadArtifacts) && fetchState?.loader === loadArtifacts;
  const loading = !isControlled && Boolean(loadArtifacts) && !settled;
  const failed = settled && Boolean(fetchState?.failed);
  const items = isControlled ? controlledArtifacts : settled ? (fetchState?.items ?? []) : [];
  const countLabel = items.length > 0 ? t('artifactCount').replace('{count}', String(items.length)) : '';

  return (
    <View style={styles.section} testID={`${testIDPrefix}-section`}>
      <View style={styles.sectionHead}>
        <Text style={[chatType.bodySmMedium(zh), styles.sectionLabel, styles.grow]}>
          {t('artifactSectionTitle')}
        </Text>
        {!!countLabel && (
          <Text testID={`${testIDPrefix}-count`} style={[chatType.bodySm(zh), styles.tertiary]}>
            {countLabel}
          </Text>
        )}
      </View>

      <View style={styles.card}>
        {loading ? (
          <Text testID={`${testIDPrefix}-loading`} style={[chatType.bodySm(zh), styles.tertiary, styles.empty]}>
            {t('artifactLoading')}
          </Text>
        ) : failed ? (
          <Text testID={`${testIDPrefix}-error`} style={[chatType.bodySm(zh), styles.tertiary, styles.empty]}>
            {t('artifactLoadFailed')}
          </Text>
        ) : items.length === 0 ? (
          <Text testID={`${testIDPrefix}-empty`} style={[chatType.bodySm(zh), styles.tertiary, styles.empty]}>
            {t('artifactEmpty')}
          </Text>
        ) : (
          items.map((artifact, index) => {
            const title = artifact.title.trim() || t('artifactUntitled');
            const summary = artifact.summary?.trim() || '';
            const badge = documentBadgeLabel(artifact.path || title, artifact.mimeType);
            const sizeText = artifact.sizeBytes && artifact.sizeBytes > 0 ? formatByteSize(artifact.sizeBytes) : '';
            const timeText = formatArtifactTime(artifact.createdAt);
            const meta = [badge, sizeText, artifact.nodeId ?? '', timeText].filter(Boolean).join(' · ');
            return (
              <Pressable
                key={artifact.artifactId}
                testID={`${testIDPrefix}-row-${artifact.artifactId}`}
                accessibilityRole="button"
                accessibilityLabel={`${title}, ${t('artifactReadAction')}`}
                onPress={() => onOpenArtifact?.(artifact)}
                style={({pressed}) => [
                  styles.row,
                  index > 0 && styles.rowBorder,
                  pressed && styles.pressed,
                ]}>
                <ArtifactTypeGlyph path={artifact.path || title} mimeType={artifact.mimeType} boxSize={32} />
                <View style={styles.grow}>
                  <Text
                    numberOfLines={1}
                    style={[chatType.bodyMdMedium(containsChinese(title)), styles.primary]}>
                    {title}
                  </Text>
                  {!!summary && (
                    <Text
                      numberOfLines={1}
                      style={[chatType.bodySm(containsChinese(summary)), styles.secondary]}>
                      {summary}
                    </Text>
                  )}
                  <Text numberOfLines={1} style={[chatType.bodySm(false), styles.tertiary, styles.meta]}>
                    {meta}
                  </Text>
                </View>
                <Svg width={14} height={14} viewBox="0 0 16 16" accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
                  <Path
                    d="M6 3.75L10.25 8L6 12.25"
                    fill="none"
                    stroke={chatColors.textTertiary}
                    strokeWidth={1.6}
                    strokeLinecap="round"
                    strokeLinejoin="round"
                  />
                </Svg>
              </Pressable>
            );
          })
        )}
      </View>
    </View>
  );
}

const styles = themedStyles(() =>
  StyleSheet.create({
    section: {gap: 8},
    sectionHead: {flexDirection: 'row', alignItems: 'center', gap: 8, paddingHorizontal: 4},
    sectionLabel: {color: chatColors.textTertiary, paddingHorizontal: 4},
    card: {
      borderRadius: 16,
      paddingHorizontal: 8,
      paddingVertical: 4,
      backgroundColor: chatColors.surfaceRaised,
      borderWidth: StyleSheet.hairlineWidth,
      borderColor: chatColors.hairline,
    },
    row: {
      flexDirection: 'row',
      alignItems: 'center',
      gap: 11,
      paddingVertical: 10,
      paddingHorizontal: 6,
      borderRadius: 12,
    },
    rowBorder: {
      borderTopWidth: StyleSheet.hairlineWidth,
      borderTopColor: chatColors.hairline,
      borderRadius: 0,
    },
    empty: {
      paddingVertical: 18,
      textAlign: 'center',
    },
    meta: {
      fontSize: 11.5,
      marginTop: 2,
    },
    pressed: {opacity: 0.72},
    primary: {color: chatColors.textPrimary},
    secondary: {color: chatColors.textSecondary},
    tertiary: {color: chatColors.textTertiary},
    grow: {flex: 1, minWidth: 0},
  }),
);
