/**
 * HaiPro Connect (设备连接): visual device hub on a star-orbit canvas, ported from upstream
 * Taku Connect's visual design and wired directly to HaiPro OS's `haipro-connect` / `RemoteNodeBridge`
 * backend (`remote/nodes`, `screens/list`, `delegates/list`).
 *
 * - Supports both Light and Dark themes with an opaque root background (never disturbs `/` gradient).
 * - Full Chinese / English bilingual UI.
 * - Star-orbit canvas with Taku Phone in the centre, connected computers orbiting with live status dots,
 *   and a "+" Connect bubble for pairing new Mac / Linux machines.
 */
import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {
  ActivityIndicator, Animated, AppState, BackHandler, Easing, Pressable, ScrollView, StatusBar,
  StyleSheet, Text, useColorScheme, View,
} from 'react-native';
import {useLocales} from 'expo-localization';
import {useRouter} from 'expo-router';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import Svg, {Circle, Ellipse, Line} from 'react-native-svg';
import {useChatAppearance} from '../chat/chatTheme';
import {languageFromLocales} from '../i18n';
import {connectTextFor} from '../i18n/connect';
import {parseRemoteList} from '../model/computers';
import {
  isLive, mergeConnectNodes, orbitLayout, orbitName, parseRemoteNodes, resolveIcon, stateTone,
  type HaiproNode,
} from '../model/connect';
import {parseScreenList} from '../model/screens';
import {callAgent, closeAgent} from '../native/agent';
import {colors, containsChinese, typography, type TypeRole} from '../theme';
import {useTakuFonts} from '../theme/useTakuFonts';
import {
  ConnectGuideCard, DeviceCompactRow, DeviceDetailCard, toneColor, type ConnectPalette, type TypeFor,
} from './connect/DeviceCards';
import {DeviceIcon} from './connect/DeviceIcon';
import {IconButton} from './Icon';

const BUBBLE = 62;
const ORB = 82;
type Selection = {kind: 'node'; id: string} | {kind: 'phone'} | {kind: 'guide'};

const lightPalette: ConnectPalette = {
  bg: colors.page,
  sheet: colors.white,
  ink: colors.ink,
  sub: colors.secondary,
  muted: colors.muted,
  border: colors.border,
  subtle: colors.subtle,
  control: colors.control,
  orbBg: colors.ink,
  orbIcon: colors.white,
  bubbleBg: colors.white,
  star: colors.switchOff,
  primaryBtnBg: colors.ink,
  primaryBtnInk: colors.white,
};

const darkPalette: ConnectPalette = {
  bg: '#0F1115',
  sheet: '#181B22',
  ink: '#F2F4F8',
  sub: '#A2AAB8',
  muted: '#6E7787',
  border: '#292E3A',
  subtle: '#20242E',
  control: '#262B37',
  orbBg: '#F2F4F8',
  orbIcon: '#0F1115',
  bubbleBg: '#1E222B',
  star: '#363D4D',
  primaryBtnBg: '#F2F4F8',
  primaryBtnInk: '#0F1115',
};

function OrbitCanvas({nodes, selectedId, layout, palette}: {
  nodes: readonly HaiproNode[];
  selectedId: string | null;
  layout: ReturnType<typeof orbitLayout>;
  palette: ConnectPalette;
}) {
  const {center, radii, aspect, slots} = layout;
  const stars = useMemo(() => Array.from({length: 14}, (_, i) => {
    const angle = (i * 2.399963) % (Math.PI * 2);
    const r = radii[0] * (0.55 + ((i * 37) % 100) / 105);
    return {x: center.x + r * aspect * Math.cos(angle), y: center.y + r * Math.sin(angle), r: i % 3 === 0 ? 1.6 : 1};
  }), [aspect, center.x, center.y, radii]);

  return <Svg style={StyleSheet.absoluteFill} pointerEvents="none">
    <Ellipse cx={center.x} cy={center.y} rx={radii[0] * aspect} ry={radii[0]} stroke={palette.border} strokeWidth={1} fill="none"/>
    <Ellipse cx={center.x} cy={center.y} rx={radii[1] * aspect} ry={radii[1]} stroke={palette.border} strokeWidth={1} strokeDasharray="2 6" fill="none"/>
    <Ellipse cx={center.x} cy={center.y} rx={radii[1] * 1.3 * aspect} ry={radii[1] * 1.3} stroke={palette.subtle} strokeWidth={1} fill="none"/>
    {stars.map((s, i) => <Circle key={i} cx={s.x} cy={s.y} r={s.r} fill={palette.star}/>)}
    {nodes.map((n, i) => {
      const slot = slots[i];
      if (!slot || !isLive(n.status)) return null;
      const focused = selectedId === n.id;
      return <Line
        key={n.id}
        x1={center.x}
        y1={center.y}
        x2={slot.x}
        y2={slot.y}
        stroke={colors.brand}
        strokeWidth={focused ? 1.8 : 1.2}
        strokeDasharray={focused ? undefined : '3 5'}
        strokeLinecap="round"
        opacity={focused ? 0.92 : 0.55}
      />;
    })}
  </Svg>;
}

/** Expanding ember pulse ring for live connected state. */
function Pulse({size, active}: {size: number; active: boolean}) {
  const [value] = useState(() => new Animated.Value(0));
  useEffect(() => {
    if (!active) {
      value.stopAnimation();
      value.setValue(0);
      return;
    }
    const loop = Animated.loop(Animated.timing(value, {
      toValue: 1,
      duration: 2200,
      easing: Easing.out(Easing.quad),
      useNativeDriver: true,
    }));
    loop.start();
    return () => loop.stop();
  }, [active, value]);
  if (!active) return null;
  return <Animated.View
    pointerEvents="none"
    style={[
      styles.pulse,
      {
        width: size,
        height: size,
        borderRadius: size / 2,
        marginLeft: -size / 2,
        marginTop: -size / 2,
        opacity: value.interpolate({inputRange: [0, 1], outputRange: [0.55, 0]}),
        transform: [{scale: value.interpolate({inputRange: [0, 1], outputRange: [1, 1.65]})}],
      },
    ]}
  />;
}

function PhoneOrb({x, y, label, selected, live, palette, type, onPress}: {
  x: number; y: number; label: string; selected: boolean; live: boolean; palette: ConnectPalette; type: TypeFor; onPress: () => void;
}) {
  return <View style={[styles.anchor, {left: x, top: y}]} pointerEvents="box-none">
    <Pulse size={ORB} active={live}/>
    <Pressable
      testID="connect-phone-orb"
      accessibilityRole="button"
      accessibilityLabel={label}
      accessibilityState={{selected}}
      onPress={onPress}
      style={({pressed}) => [
        styles.orb,
        {backgroundColor: palette.orbBg, shadowColor: colors.ink},
        selected && styles.orbSelected,
        pressed && styles.pressed,
      ]}
    >
      <DeviceIcon source={{tier: 'builtin', key: 'phone'}} fallback="phone" size={32} color={palette.orbIcon}/>
    </Pressable>
    <View style={styles.orbLabel} pointerEvents="none">
      <Text numberOfLines={1} style={[type('meta', label), styles.labelPill, {backgroundColor: palette.bg, color: palette.ink}]}>{label}</Text>
    </View>
  </View>;
}

function NodeBubble({x, y, node, selected, palette, type, labelHalf, onPress}: {
  x: number; y: number; node: HaiproNode; selected: boolean; palette: ConnectPalette; type: TypeFor; labelHalf: number; onPress: () => void;
}) {
  const name = orbitName(node.label);
  const dotColor = toneColor(stateTone(node.status), palette);
  return <View style={[styles.anchor, {left: x, top: y}]} pointerEvents="box-none">
    <Pulse size={BUBBLE} active={selected && isLive(node.status)}/>
    <Pressable
      testID={`connect-node-${node.id}`}
      accessibilityRole="button"
      accessibilityLabel={node.label}
      accessibilityState={{selected}}
      onPress={onPress}
      style={({pressed}) => [
        styles.bubble,
        {backgroundColor: palette.bubbleBg, borderColor: selected ? colors.brand : palette.border},
        selected && styles.bubbleSelected,
        node.status === 'offline' && styles.dim,
        pressed && styles.pressed,
      ]}
    >
      <DeviceIcon source={resolveIcon(node)} fallback={node.deviceType} size={28} color={palette.ink}/>
      <View style={[styles.statusDot, {backgroundColor: dotColor, borderColor: palette.bubbleBg}]}/>
    </Pressable>
    <View style={[styles.bubbleLabel, {width: labelHalf * 2, left: -labelHalf}]} pointerEvents="none">
      <Text numberOfLines={1} style={[type('caption', name), styles.labelPill, {backgroundColor: palette.bg, color: palette.ink, maxWidth: labelHalf * 2}]}>
        {name}
      </Text>
    </View>
  </View>;
}

function AddBubble({x, y, label, active, palette, type, labelHalf, onPress}: {
  x: number; y: number; label: string; active: boolean; palette: ConnectPalette; type: TypeFor; labelHalf: number; onPress: () => void;
}) {
  return <View style={[styles.anchor, {left: x, top: y}]} pointerEvents="box-none">
    <Pressable
      testID="connect-add"
      accessibilityRole="button"
      accessibilityLabel={label}
      accessibilityState={{selected: active}}
      onPress={onPress}
      style={({pressed}) => [
        styles.bubble,
        styles.addBubble,
        {backgroundColor: palette.bg, borderColor: active ? colors.brand : palette.sub},
        pressed && styles.pressed,
      ]}
    >
      <Text style={[styles.plus, {color: active ? colors.brand : palette.sub}]}>+</Text>
    </Pressable>
    <View style={[styles.bubbleLabel, {width: labelHalf * 2, left: -labelHalf}]} pointerEvents="none">
      <Text numberOfLines={1} style={[type('caption', label), styles.labelPill, {backgroundColor: palette.bg, color: palette.sub, maxWidth: labelHalf * 2}]}>
        {label}
      </Text>
    </View>
  </View>;
}

export function ConnectScreen() {
  const router = useRouter();
  const insets = useSafeAreaInsets();
  const locales = useLocales();
  const language = languageFromLocales(locales);
  const t = useMemo(() => connectTextFor(language), [language]);
  const [fontsLoaded, fontError] = useTakuFonts();
  const systemScheme = useColorScheme();
  const chatAppearance = useChatAppearance();
  const dark = chatAppearance === 'dark' || (chatAppearance !== 'light' && systemScheme === 'dark');
  const palette = dark ? darkPalette : lightPalette;

  const type = useCallback<TypeFor>((role: TypeRole, content?: string) => {
    const zh = content !== undefined ? containsChinese(content) : language === 'zh';
    return typography(role, zh);
  }, [language]);

  const [nodes, setNodes] = useState<HaiproNode[]>([]);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState('');
  const [selection, setSelection] = useState<Selection>({kind: 'phone'});
  const [stageSize, setStageSize] = useState({width: 360, height: 280});
  const initializedSelection = useRef(false);

  const load = useCallback(async (showSpinner = false) => {
    if (showSpinner) setRefreshing(true);

    const [remoteRes, screensRes, delegatesRes] = await Promise.allSettled([
      callAgent<Record<string, unknown>>('remote/nodes', {}),
      callAgent<Record<string, unknown>>('screens', {operation: 'list', args: {}}),
      callAgent<Record<string, unknown>>('delegates', {operation: 'list', args: {}}),
    ]);

    const anySucceeded = remoteRes.status === 'fulfilled' || screensRes.status === 'fulfilled' || delegatesRes.status === 'fulfilled';
    const remoteParsed = remoteRes.status === 'fulfilled' ? parseRemoteNodes(remoteRes.value) : {configured: false, nodes: [], errors: []};
    const screens = screensRes.status === 'fulfilled' ? parseScreenList(screensRes.value) : [];
    const delegates = delegatesRes.status === 'fulfilled' ? parseRemoteList(delegatesRes.value) : {delegations: [], refreshErrors: []};

    setError(anySucceeded ? '' : t('loadFailed'));

    const merged = mergeConnectNodes({
      remoteNodes: remoteParsed.nodes,
      screens,
      delegations: delegates.delegations,
      refreshErrors: delegates.refreshErrors,
    });
    setNodes(merged);

    setSelection(prev => {
      if (!initializedSelection.current) {
        initializedSelection.current = true;
        if (merged.length > 0) return {kind: 'node', id: merged[0].id};
        return {kind: 'guide'};
      }
      if (prev.kind === 'node' && !merged.some(n => n.id === prev.id)) {
        return merged.length > 0 ? {kind: 'node', id: merged[0].id} : {kind: 'guide'};
      }
      return prev;
    });

    setLoading(false);
    setRefreshing(false);
  }, [t]);

  useEffect(() => {
    let active = true;
    void (async () => {
      if (active) await load(false);
    })();
    return () => { active = false; };
  }, [load]);

  useEffect(() => {
    const sub = AppState.addEventListener('change', state => {
      if (state === 'active') void load(false);
    });
    return () => sub.remove();
  }, [load]);

  const goBack = useCallback(() => {
    if (router.canGoBack()) {
      router.back();
      return;
    }
    router.replace('/');
    void closeAgent();
  }, [router]);

  useEffect(() => {
    const sub = BackHandler.addEventListener('hardwareBackPress', () => {
      goBack();
      return true;
    });
    return () => sub.remove();
  }, [goBack]);

  const openRemoteScreen = useCallback((route: string) => {
    router.push(route as never);
  }, [router]);

  const layout = useMemo(
    () => orbitLayout(nodes.length + 1, stageSize.width, stageSize.height),
    [nodes.length, stageSize.height, stageSize.width],
  );
  const selectedNode = selection.kind === 'node' ? nodes.find(n => n.id === selection.id) ?? null : null;
  const onlineCount = nodes.filter(n => isLive(n.status)).length;
  const anyLive = onlineCount > 0;
  const addSlot = layout.slots[nodes.length];

  if (!fontsLoaded && !fontError) {
    return <View style={[styles.root, styles.center, {backgroundColor: palette.bg}]}>
      <StatusBar barStyle={dark ? 'light-content' : 'dark-content'}/>
      <ActivityIndicator color={colors.brand}/>
    </View>;
  }

  return <View testID="connect-screen" style={[styles.root, {backgroundColor: palette.bg}]}>
    <StatusBar barStyle={dark ? 'light-content' : 'dark-content'}/>

    {/* Header */}
    <View style={[styles.header, {paddingTop: insets.top + 4}]}>
      <IconButton name="arrow_left" label={t('back')} color={palette.ink} testID="connect-back" onPress={goBack}/>
      <Text numberOfLines={1} style={[type('context', t('title')), styles.title, {color: palette.ink}]}>{t('title')}</Text>
      <IconButton
        name="refresh"
        label={t('refresh')}
        color={palette.ink}
        disabled={refreshing}
        testID="connect-refresh"
        onPress={() => void load(true)}
      />
    </View>

    {/* Star-orbit canvas */}
    <View
      style={styles.stage}
      onLayout={e => {
        const {width, height} = e.nativeEvent.layout;
        if (width > 0 && height > 0) setStageSize({width, height});
      }}
    >
      <OrbitCanvas nodes={nodes} selectedId={selectedNode?.id ?? null} layout={layout} palette={palette}/>
      <PhoneOrb
        x={layout.center.x}
        y={layout.center.y}
        label={t('thisPhone')}
        selected={selection.kind === 'phone'}
        live={anyLive}
        palette={palette}
        type={type}
        onPress={() => setSelection({kind: 'phone'})}
      />
      {nodes.map((node, index) => {
        const slot = layout.slots[index];
        if (!slot) return null;
        return <NodeBubble
          key={node.id}
          x={slot.x}
          y={slot.y}
          node={node}
          selected={selectedNode?.id === node.id}
          palette={palette}
          type={type}
          labelHalf={layout.labelHalf}
          onPress={() => setSelection({kind: 'node', id: node.id})}
        />;
      })}
      {addSlot && <AddBubble
        x={addSlot.x}
        y={addSlot.y}
        label={t('addComputer')}
        active={selection.kind === 'guide'}
        palette={palette}
        type={type}
        labelHalf={layout.labelHalf}
        onPress={() => setSelection({kind: 'guide'})}
      />}
    </View>

    {/* Bottom detail sheet */}
    <View style={[styles.sheet, {backgroundColor: palette.sheet, paddingBottom: Math.max(insets.bottom, 16) + 8, borderTopColor: palette.border}]}>
      <View style={[styles.grabber, {backgroundColor: palette.border}]}/>
      <ScrollView
        style={styles.sheetScroll}
        contentContainerStyle={styles.sheetContent}
        showsVerticalScrollIndicator={false}
      >
        {loading ? (
          <View style={styles.loadingWrap}><ActivityIndicator color={colors.brand}/></View>
        ) : (
          <>
            {!!error && <Text style={[type('meta', error), styles.errorBanner]}>{error}</Text>}

            {selection.kind === 'node' && selectedNode ? (
              <DeviceDetailCard
                node={selectedNode}
                language={language}
                palette={palette}
                type={type}
                refreshing={refreshing}
                onRefresh={() => void load(true)}
                onOpenRemoteScreen={openRemoteScreen}
              />
            ) : selection.kind === 'guide' ? (
              <ConnectGuideCard
                language={language}
                palette={palette}
                type={type}
                refreshing={refreshing}
                onRefresh={() => void load(true)}
              />
            ) : (
              <View testID="connect-phone-sheet" style={styles.overviewBody}>
                <View style={styles.overviewHead}>
                  <View style={[styles.phoneTile, {backgroundColor: palette.orbBg}]}>
                    <DeviceIcon source={{tier: 'builtin', key: 'phone'}} fallback="phone" size={26} color={palette.orbIcon}/>
                  </View>
                  <View style={styles.flex}>
                    <Text style={[type('context', t('thisPhone')), {color: palette.ink}]}>{t('thisPhone')}</Text>
                    <Text style={[type('caption', t('thisPhoneRole')), {color: palette.sub}]}>{t('thisPhoneRole')}</Text>
                  </View>
                </View>
                <Text style={[type('meta'), {color: palette.sub}]}>
                  {nodes.length > 0
                    ? t('phoneSummary', {total: nodes.length, online: onlineCount})
                    : t('phoneSummaryEmpty')}
                </Text>
                {nodes.length > 0 && <View style={styles.overviewList}>
                  {nodes.map(node => <DeviceCompactRow
                    key={node.id}
                    node={node}
                    language={language}
                    palette={palette}
                    type={type}
                    onSelect={() => setSelection({kind: 'node', id: node.id})}
                    onOpenRemoteScreen={openRemoteScreen}
                  />)}
                </View>}
              </View>
            )}
          </>
        )}
      </ScrollView>
    </View>
  </View>;
}

const styles = StyleSheet.create({
  root: {flex: 1, overflow: 'hidden'},
  center: {alignItems: 'center', justifyContent: 'center'},
  flex: {flex: 1, minWidth: 0},
  header: {flexDirection: 'row', alignItems: 'center', paddingHorizontal: 4, minHeight: 56},
  title: {flex: 1, textAlign: 'center'},
  stage: {flex: 1, minHeight: 240, position: 'relative'},
  anchor: {position: 'absolute', width: 0, height: 0, alignItems: 'center', justifyContent: 'center', overflow: 'visible'},
  pulse: {position: 'absolute', left: 0, top: 0, borderWidth: 2, borderColor: colors.brand},
  orb: {
    position: 'absolute', width: ORB, height: ORB, borderRadius: ORB / 2,
    marginLeft: -ORB / 2, marginTop: -ORB / 2, left: 0, top: 0,
    alignItems: 'center', justifyContent: 'center',
    elevation: 6, shadowOpacity: 0.2, shadowRadius: 12, shadowOffset: {width: 0, height: 6},
  },
  orbSelected: {borderWidth: 3, borderColor: colors.brand},
  orbLabel: {position: 'absolute', top: ORB / 2 + 8, width: 150, left: -75, alignItems: 'center'},
  bubble: {
    position: 'absolute', width: BUBBLE, height: BUBBLE, borderRadius: BUBBLE / 2,
    marginLeft: -BUBBLE / 2, marginTop: -BUBBLE / 2, left: 0, top: 0,
    borderWidth: 1, alignItems: 'center', justifyContent: 'center',
    elevation: 3, shadowColor: colors.ink, shadowOpacity: 0.08, shadowRadius: 8, shadowOffset: {width: 0, height: 3},
  },
  bubbleSelected: {borderWidth: 2, borderColor: colors.brand},
  bubbleLabel: {position: 'absolute', top: BUBBLE / 2 + 6, alignItems: 'center'},
  labelPill: {borderRadius: 999, paddingHorizontal: 8, overflow: 'hidden'},
  statusDot: {position: 'absolute', right: 3, top: 3, width: 12, height: 12, borderRadius: 6, borderWidth: 2},
  addBubble: {borderWidth: 1.5, borderStyle: 'dashed', elevation: 0, shadowOpacity: 0},
  plus: {fontSize: 28, lineHeight: 32, includeFontPadding: false},
  sheet: {
    borderTopLeftRadius: 24, borderTopRightRadius: 24, borderTopWidth: StyleSheet.hairlineWidth,
    paddingHorizontal: 20, paddingTop: 10, maxHeight: '54%',
    elevation: 16, shadowColor: colors.ink, shadowOpacity: 0.12, shadowRadius: 24, shadowOffset: {width: 0, height: -6},
  },
  grabber: {alignSelf: 'center', width: 36, height: 4, borderRadius: 2, marginBottom: 12},
  sheetScroll: {flexGrow: 0},
  sheetContent: {paddingBottom: 4},
  loadingWrap: {paddingVertical: 32, alignItems: 'center'},
  errorBanner: {color: colors.error, marginBottom: 10},
  overviewBody: {gap: 12},
  overviewHead: {flexDirection: 'row', alignItems: 'center', gap: 12},
  phoneTile: {width: 48, height: 48, borderRadius: 24, alignItems: 'center', justifyContent: 'center'},
  overviewList: {gap: 8},
  dim: {opacity: 0.55},
  pressed: {opacity: 0.72},
});
