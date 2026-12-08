/**
 * Full-screen, full-width document preview modal for HaiPro OS.
 *
 * Renders Markdown (via EnrichedMarkdownText + RichMarkdownBlock), syntax-highlighted code/JSON/YAML/diff
 * with line numbers & `:line`/`#L10-L20` jump-to-line, full-screen zoomable images, and a clean
 * file-info + Android `FileProvider`/`ACTION_VIEW` handoff card for PDF, Office, and unknown binaries.
 */
import React, {memo, useCallback, useEffect, useState} from 'react';
import {
  ActivityIndicator,
  Modal,
  Platform,
  Pressable,
  ScrollView,
  StyleSheet,
  Text,
  ToastAndroid,
  View,
} from 'react-native';
import * as Clipboard from 'expo-clipboard';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {chatColors, getChatAppearance, themed, themedStyles} from '../chat/chatTheme';
import {Icon} from '../components/Icon';
import type {Language} from '../i18n';
import {CodeDocumentView} from './CodeDocumentView';
import {
  buildImageUri,
  DocumentReadError,
  openDocumentInSystemApp,
  readDocument,
  type DocumentErrorCode,
  type DocumentOpenRequest,
  type DocumentPayload,
} from './documentClient';
import {binaryCategoryOf, detectCodeLanguage, documentBadgeLabel} from './documentFormat';
import {documentTextFor, type DocumentTextKey} from './documentI18n';
import {DocumentMarkdownView} from './DocumentMarkdownView';
import {fileNameOf, formatByteSize, formatLineRange, parseDocumentTarget} from './documentTarget';
import {ImageDocumentView} from './ImageDocumentView';

interface ModalPalette {
  bg: string;
  headerBg: string;
  headerBorder: string;
  cardBg: string;
  cardBorder: string;
  badgeBg: string;
  badgeText: string;
  bannerBg: string;
  bannerText: string;
  pillBg: string;
  pillText: string;
  secondaryBtnBg: string;
  secondaryBtnBorder: string;
  secondaryBtnText: string;
  lineBadgeBg: string;
  lineBadgeText: string;
}

const modalPalette = themed<ModalPalette>(() =>
  getChatAppearance() === 'dark'
    ? {
        bg: '#121214',
        headerBg: '#18181B',
        headerBorder: 'rgba(255,255,255,0.10)',
        cardBg: '#1C1C20',
        cardBorder: 'rgba(255,255,255,0.10)',
        badgeBg: 'rgba(96,165,250,0.16)',
        badgeText: '#93C5FD',
        bannerBg: 'rgba(250,204,21,0.12)',
        bannerText: '#FDE047',
        pillBg: '#FFFFFF',
        pillText: '#141416',
        secondaryBtnBg: 'rgba(255,255,255,0.08)',
        secondaryBtnBorder: 'rgba(255,255,255,0.14)',
        secondaryBtnText: 'rgba(255,255,255,0.90)',
        lineBadgeBg: 'rgba(250,204,21,0.16)',
        lineBadgeText: '#FDE047',
      }
    : {
        bg: '#FFFFFF',
        headerBg: '#F8F9FA',
        headerBorder: 'rgba(0,0,0,0.09)',
        cardBg: '#F5F6F8',
        cardBorder: 'rgba(0,0,0,0.08)',
        badgeBg: 'rgba(37,99,235,0.10)',
        badgeText: '#1D4ED8',
        bannerBg: 'rgba(234,179,8,0.14)',
        bannerText: '#854D0E',
        pillBg: '#1B1B1B',
        pillText: '#FFFFFF',
        secondaryBtnBg: 'rgba(0,0,0,0.05)',
        secondaryBtnBorder: 'rgba(0,0,0,0.10)',
        secondaryBtnText: '#1B1B1B',
        lineBadgeBg: 'rgba(234,179,8,0.16)',
        lineBadgeText: '#854D0E',
      },
);

function errorCopyKeys(code: DocumentErrorCode): {title: DocumentTextKey; detail: DocumentTextKey} {
  switch (code) {
    case 'INVALID_PATH':
      return {title: 'errorInvalidPathTitle', detail: 'errorInvalidPathDetail'};
    case 'NOT_FOUND':
      return {title: 'errorNotFoundTitle', detail: 'errorNotFoundDetail'};
    case 'TOO_LARGE':
      return {title: 'errorTooLargeTitle', detail: 'errorTooLargeDetail'};
    case 'SENSITIVE_BLOCKED':
      return {title: 'errorSensitiveTitle', detail: 'errorSensitiveDetail'};
    case 'UNSUPPORTED_ACTION':
      return {title: 'errorUnsupportedTitle', detail: 'errorUnsupportedDetail'};
    default:
      return {title: 'errorUnavailableTitle', detail: 'errorUnavailableDetail'};
  }
}

export interface DocumentPreviewModalProps {
  visible: boolean;
  request: DocumentOpenRequest | null;
  language: Language;
  onClose: () => void;
  onOpenFile?: (path: string, line?: number, endLine?: number) => void;
}

type LoadState =
  | {status: 'idle'}
  | {status: 'loading'}
  | {status: 'ready'; doc: DocumentPayload}
  | {status: 'error'; error: DocumentReadError};

export const DocumentPreviewModal = memo(function DocumentPreviewModal({
  visible,
  request,
  language,
  onClose,
  onOpenFile,
}: DocumentPreviewModalProps) {
  const insets = useSafeAreaInsets();
  const t = documentTextFor(language);
  const [state, setState] = useState<LoadState>({status: 'idle'});
  const [reloadSeq, setReloadSeq] = useState(0);
  const [copied, setCopied] = useState(false);
  const [notice, setNotice] = useState('');

  useEffect(() => {
    if (!visible || !request) {
      setState({status: 'idle'});
      setNotice('');
      setCopied(false);
      return;
    }
    let cancelled = false;
    setState({status: 'loading'});
    setNotice('');
    setCopied(false);
    void readDocument(request)
      .then(doc => {
        if (!cancelled) setState({status: 'ready', doc});
      })
      .catch(err => {
        if (!cancelled) {
          const readErr = err instanceof DocumentReadError
            ? err
            : new DocumentReadError('UNAVAILABLE', err instanceof Error ? err.message : String(err));
          setState({status: 'error', error: readErr});
        }
      });
    return () => {
      cancelled = true;
    };
  }, [visible, request, reloadSeq]);

  const parsedFallback = request?.path ? parseDocumentTarget(request.path) : null;
  const headerTitle =
    state.status === 'ready'
      ? state.doc.title
      : request?.title || (parsedFallback?.path ? fileNameOf(parsedFallback.path) : request?.artifactId || '');
  const lineTag = formatLineRange(
    state.status === 'ready' ? state.doc.line : request?.line ?? parsedFallback?.line,
    state.status === 'ready' ? state.doc.endLine : request?.endLine ?? parsedFallback?.endLine,
  );
  const headerPath = state.status === 'ready' ? state.doc.path : parsedFallback?.path || '';
  const copyableText = state.status === 'ready' ? state.doc.content : undefined;

  const showToastOrNotice = useCallback((message: string) => {
    setNotice(message);
    if (Platform.OS === 'android') {
      ToastAndroid.show(message, ToastAndroid.SHORT);
    }
  }, []);

  const handleCopy = useCallback(() => {
    if (copyableText === undefined) return;
    void Clipboard.setStringAsync(copyableText)
      .then(() => {
        setCopied(true);
        if (Platform.OS === 'android') ToastAndroid.show(t('copied'), ToastAndroid.SHORT);
        setTimeout(() => setCopied(false), 1600);
      })
      .catch(() => {});
  }, [copyableText, t]);

  const handleOpenSystem = useCallback(async () => {
    const doc: DocumentPayload | null =
      state.status === 'ready'
        ? state.doc
        : request?.path
          ? {
              path: parsedFallback?.path || request.path,
              title: headerTitle || fileNameOf(request.path),
              format: 'binary',
              mimeType: request.mimeType || 'application/octet-stream',
              nodeId: request.nodeId,
              localUri: request.localUri,
            }
          : null;
    if (!doc) return;
    const result = await openDocumentInSystemApp(doc);
    if (!result.ok) {
      showToastOrNotice(result.reason === 'remote-only' ? t('openSystemRemoteOnly') : t('openSystemFailed'));
    }
  }, [state, request, parsedFallback, headerTitle, showToastOrNotice, t]);

  const handleRetry = useCallback(() => {
    setReloadSeq(n => n + 1);
  }, []);

  const renderBody = () => {
    if (state.status === 'loading' || state.status === 'idle') {
      return (
        <View style={styles.centerState}>
          <ActivityIndicator size="large" color={chatColors.textSecondary} />
          <Text style={styles.loadingText}>{t('loadingDocument')}</Text>
        </View>
      );
    }

    if (state.status === 'error') {
      const keys = errorCopyKeys(state.error.code);
      return (
        <View style={styles.centerState}>
          <View style={styles.infoCard}>
            <Text style={styles.errorTitle}>{t(keys.title)}</Text>
            <Text style={styles.errorDetail}>{t(keys.detail)}</Text>
            {!!headerPath && (
              <Text numberOfLines={2} ellipsizeMode="middle" style={styles.errorPath}>
                {headerPath}
              </Text>
            )}
            <View style={styles.cardActions}>
              {state.error.code === 'INVALID_PATH' ? (
                <Pressable
                  accessibilityRole="button"
                  accessibilityLabel={t('close')}
                  onPress={onClose}
                  style={({pressed}) => [styles.primaryPill, pressed && styles.pressed]}>
                  <Text style={styles.primaryPillText}>{t('close')}</Text>
                </Pressable>
              ) : (
                <Pressable
                  accessibilityRole="button"
                  accessibilityLabel={t('retry')}
                  onPress={handleRetry}
                  style={({pressed}) => [styles.primaryPill, pressed && styles.pressed]}>
                  <Icon name="refresh" size={16} color={modalPalette.pillText} />
                  <Text style={styles.primaryPillText}>{t('retry')}</Text>
                </Pressable>
              )}
              {state.error.code === 'TOO_LARGE' && (
                <Pressable
                  accessibilityRole="button"
                  accessibilityLabel={t('openWithSystemApp')}
                  onPress={() => void handleOpenSystem()}
                  style={({pressed}) => [styles.secondaryButton, pressed && styles.pressed]}>
                  <Icon name="arrow_up_right" size={16} color={modalPalette.secondaryBtnText} />
                  <Text style={styles.secondaryButtonText}>{t('openWithSystemApp')}</Text>
                </Pressable>
              )}
            </View>
          </View>
        </View>
      );
    }

    const {doc} = state;
    if (doc.format === 'markdown') {
      if (!doc.content) {
        return (
          <View style={styles.centerState}>
            <Text style={styles.loadingText}>{t('emptyDocument')}</Text>
          </View>
        );
      }
      return (
        <DocumentMarkdownView
          markdown={doc.content}
          onOpenFile={onOpenFile}
          bottomInset={insets.bottom}
        />
      );
    }

    if (doc.format === 'code' || doc.format === 'diff') {
      if (doc.content === undefined) {
        return renderBinaryCard(doc);
      }
      if (doc.content.length === 0) {
        return (
          <View style={styles.centerState}>
            <Text style={styles.loadingText}>{t('emptyDocument')}</Text>
          </View>
        );
      }
      return (
        <CodeDocumentView
          content={doc.content}
          language={detectCodeLanguage(doc.path || doc.title, doc.mimeType)}
          targetLine={doc.line}
          targetEndLine={doc.endLine}
          bottomInset={insets.bottom}
        />
      );
    }

    if (doc.format === 'image') {
      const imageUri = buildImageUri(doc);
      if (imageUri) {
        return (
          <ImageDocumentView
            uri={imageUri}
            title={doc.title}
            language={language}
            bottomInset={insets.bottom}
          />
        );
      }
    }

    return renderBinaryCard(doc);
  };

  const renderBinaryCard = (doc: DocumentPayload) => {
    const category = binaryCategoryOf(doc.path || doc.title, doc.mimeType);
    const subtitleKey: DocumentTextKey =
      category === 'pdf'
        ? 'pdfCardSubtitle'
        : category === 'office'
          ? 'officeCardSubtitle'
          : 'binaryCardSubtitle';
    const badge = documentBadgeLabel(doc.path || doc.title, doc.mimeType);
    const sizeText = formatByteSize(doc.sizeBytes) || t('unknownSize');

    return (
      <ScrollView
        style={styles.flex}
        contentContainerStyle={[styles.binaryContainer, {paddingBottom: insets.bottom + 32}]}>
        <View style={styles.infoCard}>
          <View style={styles.badge}>
            <Text style={styles.badgeText}>{badge}</Text>
          </View>
          <Text style={styles.binaryTitle}>{doc.title}</Text>
          <Text style={styles.binarySubtitle}>{t(subtitleKey)}</Text>

          <View style={styles.metaTable}>
            {!!doc.path && (
              <View style={styles.metaRow}>
                <Text style={styles.metaLabel}>{t('pathLabel')}</Text>
                <Text selectable numberOfLines={2} ellipsizeMode="middle" style={styles.metaValue}>
                  {doc.path}
                </Text>
              </View>
            )}
            <View style={styles.metaRow}>
              <Text style={styles.metaLabel}>{t('typeLabel')}</Text>
              <Text style={styles.metaValue}>{doc.mimeType}</Text>
            </View>
            <View style={styles.metaRow}>
              <Text style={styles.metaLabel}>{t('sizeLabel')}</Text>
              <Text style={styles.metaValue}>{sizeText}</Text>
            </View>
            {!!(doc.nodeName || doc.nodeId) && (
              <View style={styles.metaRow}>
                <Text style={styles.metaLabel}>{t('nodeLabel')}</Text>
                <Text style={styles.metaValue}>{doc.nodeName || doc.nodeId}</Text>
              </View>
            )}
          </View>

          <Pressable
            testID="document-open-system-primary"
            accessibilityRole="button"
            accessibilityLabel={t('openWithSystemApp')}
            onPress={() => void handleOpenSystem()}
            style={({pressed}) => [styles.primaryPill, styles.fullWidthPill, pressed && styles.pressed]}>
            <Icon name="arrow_up_right" size={17} color={modalPalette.pillText} />
            <Text style={styles.primaryPillText}>{t('openWithSystemApp')}</Text>
          </Pressable>
        </View>
      </ScrollView>
    );
  };

  return (
    <Modal
      visible={visible}
      animationType="slide"
      presentationStyle="fullScreen"
      statusBarTranslucent
      onRequestClose={onClose}>
      <View style={styles.container}>
        <View style={[styles.header, {paddingTop: Math.max(insets.top, 12)}]}>
          <Pressable
            testID="document-preview-close"
            accessibilityRole="button"
            accessibilityLabel={t('back')}
            onPress={onClose}
            style={({pressed}) => [styles.iconBtn, pressed && styles.pressed]}>
            <Icon name="arrow_left" size={20} color={chatColors.icon} />
          </Pressable>

          <View style={styles.titleBlock}>
            <View style={styles.titleRow}>
              <Text numberOfLines={1} ellipsizeMode="middle" style={styles.title}>
                {headerTitle}
              </Text>
              {!!lineTag && (
                <View style={styles.lineBadge}>
                  <Text style={styles.lineBadgeText}>{lineTag}</Text>
                </View>
              )}
            </View>
            {!!headerPath && headerPath !== headerTitle && (
              <Text numberOfLines={1} ellipsizeMode="middle" style={styles.subtitle}>
                {headerPath}
              </Text>
            )}
          </View>

          <View style={styles.toolbarActions}>
            {copyableText !== undefined && (
              <Pressable
                testID="document-preview-copy"
                accessibilityRole="button"
                accessibilityLabel={copied ? t('copied') : t('copy')}
                onPress={handleCopy}
                style={({pressed}) => [styles.actionChip, pressed && styles.pressed]}>
                <Icon name={copied ? 'check' : 'copy'} size={15} color={chatColors.icon} />
                <Text style={styles.actionChipText}>{copied ? t('copied') : t('copy')}</Text>
              </Pressable>
            )}
            {!(state.status === 'error' && state.error.code === 'INVALID_PATH') && (
              <Pressable
                testID="document-preview-open-system"
                accessibilityRole="button"
                accessibilityLabel={t('openWithSystem')}
                onPress={() => void handleOpenSystem()}
                style={({pressed}) => [styles.actionChip, pressed && styles.pressed]}>
                <Icon name="arrow_up_right" size={15} color={chatColors.icon} />
                <Text style={styles.actionChipText}>{t('openWithSystem')}</Text>
              </Pressable>
            )}
          </View>
        </View>

        {state.status === 'ready' && state.doc.truncated && (
          <View style={styles.banner}>
            <Text style={styles.bannerText}>{t('truncatedNotice')}</Text>
          </View>
        )}

        {!!notice && (
          <View style={styles.banner}>
            <Text style={styles.bannerText}>{notice}</Text>
          </View>
        )}

        <View style={styles.body}>{renderBody()}</View>
      </View>
    </Modal>
  );
});

const styles = themedStyles(() =>
  StyleSheet.create({
    container: {
      flex: 1,
      backgroundColor: modalPalette.bg,
    },
    flex: {
      flex: 1,
    },
    header: {
      flexDirection: 'row',
      alignItems: 'center',
      paddingHorizontal: 10,
      paddingBottom: 10,
      gap: 8,
      backgroundColor: modalPalette.headerBg,
      borderBottomWidth: StyleSheet.hairlineWidth,
      borderBottomColor: modalPalette.headerBorder,
    },
    iconBtn: {
      width: 36,
      height: 36,
      borderRadius: 18,
      alignItems: 'center',
      justifyContent: 'center',
    },
    titleBlock: {
      flex: 1,
      minWidth: 0,
    },
    titleRow: {
      flexDirection: 'row',
      alignItems: 'center',
      gap: 6,
    },
    title: {
      flexShrink: 1,
      fontFamily: 'TakuChineseMedium',
      fontSize: 15.5,
      lineHeight: 20,
      color: chatColors.textPrimary,
      includeFontPadding: false,
    },
    subtitle: {
      fontFamily: 'TakuCode',
      fontSize: 11,
      lineHeight: 15,
      color: chatColors.textTertiary,
      marginTop: 1,
      includeFontPadding: false,
    },
    lineBadge: {
      paddingHorizontal: 6,
      paddingVertical: 1,
      borderRadius: 4,
      backgroundColor: modalPalette.lineBadgeBg,
    },
    lineBadgeText: {
      fontFamily: 'TakuCode',
      fontSize: 11,
      color: modalPalette.lineBadgeText,
      includeFontPadding: false,
    },
    toolbarActions: {
      flexDirection: 'row',
      alignItems: 'center',
      gap: 6,
      flexShrink: 0,
    },
    actionChip: {
      flexDirection: 'row',
      alignItems: 'center',
      gap: 4,
      height: 32,
      paddingHorizontal: 9,
      borderRadius: 16,
      backgroundColor: modalPalette.secondaryBtnBg,
      borderWidth: StyleSheet.hairlineWidth,
      borderColor: modalPalette.secondaryBtnBorder,
    },
    actionChipText: {
      fontFamily: 'TakuChinese',
      fontSize: 12.5,
      color: modalPalette.secondaryBtnText,
      includeFontPadding: false,
    },
    banner: {
      paddingHorizontal: 14,
      paddingVertical: 8,
      backgroundColor: modalPalette.bannerBg,
      borderBottomWidth: StyleSheet.hairlineWidth,
      borderBottomColor: modalPalette.headerBorder,
    },
    bannerText: {
      fontFamily: 'TakuChinese',
      fontSize: 12.5,
      lineHeight: 18,
      color: modalPalette.bannerText,
    },
    body: {
      flex: 1,
    },
    centerState: {
      flex: 1,
      alignItems: 'center',
      justifyContent: 'center',
      paddingHorizontal: 20,
      gap: 12,
    },
    loadingText: {
      fontFamily: 'TakuChinese',
      fontSize: 14.5,
      color: chatColors.textSecondary,
      textAlign: 'center',
    },
    binaryContainer: {
      flexGrow: 1,
      justifyContent: 'center',
      paddingHorizontal: 18,
      paddingTop: 20,
    },
    infoCard: {
      width: '100%',
      maxWidth: 460,
      alignSelf: 'center',
      padding: 20,
      borderRadius: 16,
      backgroundColor: modalPalette.cardBg,
      borderWidth: StyleSheet.hairlineWidth,
      borderColor: modalPalette.cardBorder,
      gap: 12,
    },
    badge: {
      alignSelf: 'flex-start',
      paddingHorizontal: 10,
      paddingVertical: 4,
      borderRadius: 8,
      backgroundColor: modalPalette.badgeBg,
    },
    badgeText: {
      fontFamily: 'TakuCode',
      fontSize: 12.5,
      color: modalPalette.badgeText,
      includeFontPadding: false,
    },
    binaryTitle: {
      fontFamily: 'TakuChineseMedium',
      fontSize: 18,
      lineHeight: 24,
      color: chatColors.textPrimary,
    },
    binarySubtitle: {
      fontFamily: 'TakuChinese',
      fontSize: 14,
      lineHeight: 21,
      color: chatColors.textSecondary,
    },
    metaTable: {
      gap: 8,
      paddingVertical: 8,
      borderTopWidth: StyleSheet.hairlineWidth,
      borderBottomWidth: StyleSheet.hairlineWidth,
      borderColor: modalPalette.headerBorder,
    },
    metaRow: {
      flexDirection: 'row',
      alignItems: 'flex-start',
      gap: 10,
    },
    metaLabel: {
      width: 52,
      fontFamily: 'TakuChinese',
      fontSize: 12.5,
      lineHeight: 18,
      color: chatColors.textTertiary,
    },
    metaValue: {
      flex: 1,
      fontFamily: 'TakuCode',
      fontSize: 12.5,
      lineHeight: 18,
      color: chatColors.textPrimary,
    },
    errorTitle: {
      fontFamily: 'TakuChineseMedium',
      fontSize: 17,
      color: chatColors.textPrimary,
    },
    errorDetail: {
      fontFamily: 'TakuChinese',
      fontSize: 14,
      lineHeight: 21,
      color: chatColors.textSecondary,
    },
    errorPath: {
      fontFamily: 'TakuCode',
      fontSize: 12,
      color: chatColors.textTertiary,
    },
    cardActions: {
      flexDirection: 'row',
      flexWrap: 'wrap',
      gap: 10,
      marginTop: 4,
    },
    primaryPill: {
      flexDirection: 'row',
      alignItems: 'center',
      justifyContent: 'center',
      gap: 6,
      height: 42,
      paddingHorizontal: 18,
      borderRadius: 21,
      backgroundColor: modalPalette.pillBg,
    },
    fullWidthPill: {
      alignSelf: 'stretch',
      marginTop: 4,
    },
    primaryPillText: {
      fontFamily: 'TakuChineseMedium',
      fontSize: 14.5,
      color: modalPalette.pillText,
      includeFontPadding: false,
    },
    secondaryButton: {
      flexDirection: 'row',
      alignItems: 'center',
      justifyContent: 'center',
      gap: 6,
      height: 42,
      paddingHorizontal: 16,
      borderRadius: 21,
      backgroundColor: modalPalette.secondaryBtnBg,
      borderWidth: StyleSheet.hairlineWidth,
      borderColor: modalPalette.secondaryBtnBorder,
    },
    secondaryButtonText: {
      fontFamily: 'TakuChineseMedium',
      fontSize: 14,
      color: modalPalette.secondaryBtnText,
      includeFontPadding: false,
    },
    pressed: {
      opacity: 0.72,
    },
  }),
);
