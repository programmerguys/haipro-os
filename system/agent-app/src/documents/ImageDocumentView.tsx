/**
 * Full-screen image previewer with crisp centered display and lightweight zoom controls.
 */
import React, {memo, useState} from 'react';
import {Image, Pressable, ScrollView, StyleSheet, Text, View, useWindowDimensions} from 'react-native';
import {chatColors, getChatAppearance, themed, themedStyles} from '../chat/chatTheme';
import {Icon} from '../components/Icon';
import type {Language} from '../i18n';
import {documentTextFor} from './documentI18n';

const ZOOM_STEPS = [1, 1.5, 2, 3] as const;

const imagePalette = themed(() =>
  getChatAppearance() === 'dark'
    ? {canvas: '#0D0D0F', bar: 'rgba(32,32,36,0.88)', barBorder: 'rgba(255,255,255,0.14)'}
    : {canvas: '#F2F3F5', bar: 'rgba(255,255,255,0.92)', barBorder: 'rgba(0,0,0,0.10)'},
);

export interface ImageDocumentViewProps {
  uri: string;
  title: string;
  language: Language;
  bottomInset?: number;
}

export const ImageDocumentView = memo(function ImageDocumentView({
  uri,
  title,
  language,
  bottomInset = 0,
}: ImageDocumentViewProps) {
  const t = documentTextFor(language);
  const {width, height} = useWindowDimensions();
  const [zoomIndex, setZoomIndex] = useState(0);
  const [failed, setFailed] = useState(false);

  const scale = ZOOM_STEPS[zoomIndex];
  const baseWidth = Math.max(240, width - 24);
  const baseHeight = Math.max(240, height - 180);

  if (failed) {
    return (
      <View style={styles.center}>
        <Text style={styles.errorText}>{t('imageLoadError')}</Text>
      </View>
    );
  }

  return (
    <View style={styles.root}>
      <ScrollView
        style={styles.flex}
        contentContainerStyle={styles.scrollContent}
        maximumZoomScale={3}
        minimumZoomScale={1}
        centerContent>
        <ScrollView horizontal contentContainerStyle={styles.scrollContent}>
          <Pressable
            accessibilityRole="imagebutton"
            accessibilityLabel={title}
            onPress={() => setZoomIndex(idx => (idx + 1) % ZOOM_STEPS.length)}>
            <Image
              source={{uri}}
              resizeMode="contain"
              onError={() => setFailed(true)}
              style={{
                width: Math.round(baseWidth * scale),
                height: Math.round(baseHeight * scale),
              }}
            />
          </Pressable>
        </ScrollView>
      </ScrollView>

      <View style={[styles.zoomBar, {bottom: bottomInset + 20}]}>
        <Pressable
          accessibilityRole="button"
          accessibilityLabel={t('zoomOut')}
          disabled={zoomIndex === 0}
          onPress={() => setZoomIndex(idx => Math.max(0, idx - 1))}
          style={({pressed}) => [styles.zoomButton, zoomIndex === 0 && styles.disabled, pressed && styles.pressed]}>
          <Icon name="minus" size={16} color={chatColors.icon} />
        </Pressable>
        <Pressable
          accessibilityRole="button"
          accessibilityLabel={t('zoomReset')}
          onPress={() => setZoomIndex(0)}
          style={({pressed}) => [styles.zoomReadout, pressed && styles.pressed]}>
          <Text style={styles.zoomText}>{`${Math.round(scale * 100)}%`}</Text>
        </Pressable>
        <Pressable
          accessibilityRole="button"
          accessibilityLabel={t('zoomIn')}
          disabled={zoomIndex === ZOOM_STEPS.length - 1}
          onPress={() => setZoomIndex(idx => Math.min(ZOOM_STEPS.length - 1, idx + 1))}
          style={({pressed}) => [
            styles.zoomButton,
            zoomIndex === ZOOM_STEPS.length - 1 && styles.disabled,
            pressed && styles.pressed,
          ]}>
          <Icon name="plus" size={16} color={chatColors.icon} />
        </Pressable>
      </View>
    </View>
  );
});

const styles = themedStyles(() =>
  StyleSheet.create({
    root: {
      flex: 1,
      backgroundColor: imagePalette.canvas,
    },
    flex: {
      flex: 1,
    },
    scrollContent: {
      flexGrow: 1,
      alignItems: 'center',
      justifyContent: 'center',
      padding: 12,
    },
    center: {
      flex: 1,
      alignItems: 'center',
      justifyContent: 'center',
      padding: 24,
      backgroundColor: imagePalette.canvas,
    },
    errorText: {
      fontFamily: 'TakuChinese',
      fontSize: 15,
      color: chatColors.textSecondary,
      textAlign: 'center',
    },
    zoomBar: {
      position: 'absolute',
      alignSelf: 'center',
      flexDirection: 'row',
      alignItems: 'center',
      height: 40,
      paddingHorizontal: 6,
      borderRadius: 20,
      backgroundColor: imagePalette.bar,
      borderWidth: StyleSheet.hairlineWidth,
      borderColor: imagePalette.barBorder,
      gap: 4,
    },
    zoomButton: {
      width: 32,
      height: 32,
      borderRadius: 16,
      alignItems: 'center',
      justifyContent: 'center',
    },
    zoomReadout: {
      minWidth: 52,
      height: 32,
      paddingHorizontal: 8,
      borderRadius: 14,
      alignItems: 'center',
      justifyContent: 'center',
    },
    zoomText: {
      fontFamily: 'TakuCode',
      fontSize: 12.5,
      color: chatColors.textPrimary,
      includeFontPadding: false,
    },
    disabled: {
      opacity: 0.35,
    },
    pressed: {
      opacity: 0.7,
    },
  }),
);
