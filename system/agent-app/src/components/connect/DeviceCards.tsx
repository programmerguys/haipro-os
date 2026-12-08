/**
 * High-craft device cards for HaiPro Connect:
 * - `DeviceDetailCard`: selected computer's hardware icon, live status dot, transport badge,
 *   capability chips, health/resolution details, Refresh button, and one-tap Remote Screen button.
 * - `DeviceCompactRow`: compact overview row shown when the phone orb is selected.
 * - `ConnectGuideCard`: plain-language pairing guide for adding a new Mac or Linux machine.
 */
import React from 'react';
import {ActivityIndicator, Pressable, StyleSheet, Text, View} from 'react-native';
import type {Language} from '../../i18n';
import {connectTextFor} from '../../i18n/connect';
import {resolveIcon, stateTone, type HaiproNode, type StateTone} from '../../model/connect';
import {buildDeviceCardModel} from '../../model/deviceCards';
import {colors, type TypeRole} from '../../theme';
import {DeviceIcon} from './DeviceIcon';

export interface ConnectPalette {
  bg: string;
  sheet: string;
  ink: string;
  sub: string;
  muted: string;
  border: string;
  subtle: string;
  control: string;
  orbBg: string;
  orbIcon: string;
  bubbleBg: string;
  star: string;
  primaryBtnBg: string;
  primaryBtnInk: string;
}

export type TypeFor = (role: TypeRole, content?: string) => object;

export function toneColor(tone: StateTone, palette: ConnectPalette): string {
  if (tone === 'success') return colors.successDot;
  if (tone === 'attention') return colors.attention;
  if (tone === 'error') return colors.error;
  return palette.muted;
}

function ActionButton({label, primary = false, disabled = false, busy = false, palette, type, testID, onPress}: {
  label: string;
  primary?: boolean;
  disabled?: boolean;
  busy?: boolean;
  palette: ConnectPalette;
  type: TypeFor;
  testID?: string;
  onPress: () => void;
}) {
  return <Pressable
    testID={testID}
    accessibilityRole="button"
    accessibilityState={{disabled: Boolean(disabled || busy), busy: Boolean(busy)}}
    disabled={disabled || busy}
    onPress={onPress}
    style={({pressed}) => [
      styles.button,
      {backgroundColor: primary ? palette.primaryBtnBg : palette.control},
      (disabled || busy) && styles.dim,
      pressed && styles.pressed,
    ]}
  >
    {busy
      ? <ActivityIndicator size="small" color={primary ? palette.primaryBtnInk : palette.ink}/>
      : <Text numberOfLines={1} style={[type('label', label), {color: primary ? palette.primaryBtnInk : palette.ink}]}>{label}</Text>}
  </Pressable>;
}

/** Detailed card for the currently selected connected computer. */
export function DeviceDetailCard({node, language, palette, type, refreshing, onRefresh, onOpenRemoteScreen}: {
  node: HaiproNode;
  language: Language;
  palette: ConnectPalette;
  type: TypeFor;
  refreshing: boolean;
  onRefresh: () => void;
  onOpenRemoteScreen: (route: string) => void;
}) {
  const t = connectTextFor(language);
  const model = buildDeviceCardModel(node, language);
  const dot = toneColor(stateTone(node.status), palette);

  return <View testID={`connect-card-${node.id}`} style={styles.body}>
    <View style={styles.nodeHead}>
      <View style={[styles.tile, {backgroundColor: palette.subtle, borderColor: palette.border}]}>
        <DeviceIcon source={resolveIcon(node)} fallback={node.deviceType} size={28} color={palette.ink}/>
      </View>
      <View style={styles.flex}>
        <Text numberOfLines={1} style={[type('context', model.title), {color: palette.ink}]}>{model.title}</Text>
        <View style={styles.statusRow}>
          <View style={[styles.dot, {backgroundColor: dot}]}/>
          <Text numberOfLines={1} style={[type('meta', model.statusLine), {color: palette.sub}]}>{model.statusLine}</Text>
        </View>
      </View>
      <View style={[styles.transportPill, {backgroundColor: palette.subtle, borderColor: palette.border}]}>
        <Text numberOfLines={1} style={[type('caption', model.transportBadge), {color: palette.sub}]}>{model.transportBadge}</Text>
      </View>
    </View>

    {model.capabilityChips.length > 0 && <View style={styles.chips}>
      {model.capabilityChips.map(chip => <View key={chip} style={[styles.chip, {backgroundColor: palette.subtle, borderColor: palette.border}]}>
        <Text style={[type('meta', chip), {color: palette.ink}]}>{chip}</Text>
      </View>)}
    </View>}

    {!!model.detailLine && <Text numberOfLines={2} style={[type('caption', model.detailLine), {color: palette.sub}]}>{model.detailLine}</Text>}
    {!!model.warning && <Text style={[type('meta', model.warning), styles.error]}>{model.warning}</Text>}

    <View style={styles.actions}>
      <View style={styles.flex}>
        <ActionButton
          testID="connect-open-remote-screen"
          label={model.canOpenRemoteScreen ? t('openRemoteScreen') : t('openWorkspaces')}
          primary
          palette={palette}
          type={type}
          onPress={() => onOpenRemoteScreen(model.remoteScreenRoute)}
        />
      </View>
      <View style={styles.secondaryAction}>
        <ActionButton
          testID="connect-card-refresh"
          label={refreshing ? t('refreshing') : t('refresh')}
          busy={refreshing}
          palette={palette}
          type={type}
          onPress={onRefresh}
        />
      </View>
    </View>
  </View>;
}

/** Compact row for listing all configured computers in the Phone overview sheet. */
export function DeviceCompactRow({node, language, palette, type, onSelect, onOpenRemoteScreen}: {
  node: HaiproNode;
  language: Language;
  palette: ConnectPalette;
  type: TypeFor;
  onSelect: () => void;
  onOpenRemoteScreen: (route: string) => void;
}) {
  const t = connectTextFor(language);
  const model = buildDeviceCardModel(node, language);
  const dot = toneColor(stateTone(node.status), palette);

  return <Pressable
    testID={`connect-overview-row-${node.id}`}
    accessibilityRole="button"
    accessibilityLabel={model.title}
    onPress={onSelect}
    style={({pressed}) => [styles.compactRow, {backgroundColor: palette.subtle, borderColor: palette.border}, pressed && styles.pressed]}
  >
    <View style={[styles.compactIcon, {backgroundColor: palette.sheet}]}>
      <DeviceIcon source={resolveIcon(node)} fallback={node.deviceType} size={22} color={palette.ink}/>
    </View>
    <View style={styles.flex}>
      <Text numberOfLines={1} style={[type('label', model.title), {color: palette.ink}]}>{model.title}</Text>
      <View style={styles.statusRow}>
        <View style={[styles.dot, {backgroundColor: dot}]}/>
        <Text numberOfLines={1} style={[type('caption', model.statusLine), {color: palette.sub}]}>{model.statusLine}</Text>
      </View>
    </View>
    {model.canOpenRemoteScreen && <Pressable
      accessibilityRole="button"
      accessibilityLabel={t('openRemoteScreen')}
      onPress={() => onOpenRemoteScreen(model.remoteScreenRoute)}
      hitSlop={6}
      style={({pressed}) => [styles.miniBtn, {backgroundColor: palette.control}, pressed && styles.pressed]}
    >
      <Text style={[type('caption', t('openRemoteScreen')), {color: palette.ink}]}>{t('openRemoteScreen')}</Text>
    </Pressable>}
  </Pressable>;
}

/** Human-friendly pairing guide for connecting a new Mac or Linux computer (no hardcoded secrets). */
export function ConnectGuideCard({language, palette, type, refreshing, onRefresh}: {
  language: Language;
  palette: ConnectPalette;
  type: TypeFor;
  refreshing: boolean;
  onRefresh: () => void;
}) {
  const t = connectTextFor(language);
  const steps = [
    {title: t('step1Title'), body: t('step1Body')},
    {title: t('step2Title'), body: t('step2Body')},
    {title: t('step3Title'), body: t('step3Body')},
  ];

  return <View testID="connect-guide-card" style={styles.body}>
    <View style={styles.guideHead}>
      <View style={[styles.tile, {backgroundColor: palette.subtle, borderColor: palette.border}]}>
        <DeviceIcon source={{tier: 'builtin', key: 'laptop'}} fallback="laptop" size={26} color={palette.ink}/>
      </View>
      <View style={styles.flex}>
        <Text style={[type('context', t('connectNewTitle')), {color: palette.ink}]}>{t('connectNewTitle')}</Text>
        <Text style={[type('caption', t('connectNewSubtitle')), {color: palette.sub, marginTop: 2}]}>{t('connectNewSubtitle')}</Text>
      </View>
    </View>

    <View style={[styles.stepCard, {backgroundColor: palette.subtle, borderColor: palette.border}]}>
      {steps.map((step, index) => <View key={step.title} style={[styles.stepRow, index > 0 && {borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: palette.border, paddingTop: 10}]}>
        <Text style={[type('meta', step.title), {color: palette.ink, fontWeight: '600'}]}>{step.title}</Text>
        <Text style={[type('caption', step.body), {color: palette.sub, marginTop: 3}]}>{step.body}</Text>
      </View>)}
    </View>

    <Text style={[type('caption', t('guideTip')), {color: palette.muted}]}>{t('guideTip')}</Text>

    <ActionButton
      testID="connect-guide-refresh"
      label={refreshing ? t('refreshing') : t('refresh')}
      primary
      busy={refreshing}
      palette={palette}
      type={type}
      onPress={onRefresh}
    />
  </View>;
}

const styles = StyleSheet.create({
  body: {gap: 14},
  flex: {flex: 1, minWidth: 0},
  nodeHead: {flexDirection: 'row', alignItems: 'center', gap: 12},
  guideHead: {flexDirection: 'row', alignItems: 'flex-start', gap: 12},
  tile: {width: 50, height: 50, borderRadius: 25, borderWidth: 1, alignItems: 'center', justifyContent: 'center'},
  statusRow: {flexDirection: 'row', alignItems: 'center', gap: 6, marginTop: 2},
  dot: {width: 8, height: 8, borderRadius: 4},
  transportPill: {paddingHorizontal: 10, paddingVertical: 5, borderRadius: 999, borderWidth: 1},
  chips: {flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  chip: {paddingHorizontal: 12, paddingVertical: 6, borderRadius: 999, borderWidth: 1},
  actions: {flexDirection: 'row', gap: 10, marginTop: 2},
  secondaryAction: {minWidth: 104},
  button: {minHeight: 46, borderRadius: 999, alignItems: 'center', justifyContent: 'center', paddingHorizontal: 16},
  compactRow: {flexDirection: 'row', alignItems: 'center', gap: 12, padding: 12, borderRadius: 16, borderWidth: 1},
  compactIcon: {width: 40, height: 40, borderRadius: 20, alignItems: 'center', justifyContent: 'center'},
  miniBtn: {paddingHorizontal: 12, paddingVertical: 8, borderRadius: 999},
  stepCard: {borderRadius: 16, borderWidth: 1, padding: 14, gap: 10},
  stepRow: {},
  error: {color: colors.error},
  dim: {opacity: 0.45},
  pressed: {opacity: 0.72},
});
