/**
 * Live shell preferences: what each live slot runs, the lock canvas style, and the "back to native"
 * escape hatch. The escape hatch is two-tap (arm, then confirm within a few seconds) and only asks the
 * host; the host owns the switch and the golden shell, so a broken page can't block it.
 */
import React, {useCallback, useEffect, useRef, useState} from 'react';
import {Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import {fill, type LiveCopy} from './liveCopy';
import {LIVE_TOKENS, type LiveTokens} from './liveTokens';
import {LOCK_THEMES, type LockCanvasBridge, type LockTheme} from './LockCanvasBridge';
import type {LiveSlot, SysAppsBridge} from './SysAppsBridge';

export const GOLDEN_CONFIRM_MS = 4000;

export default function SettingsApp({t, text, bridge, lock, theme}: {t: LiveTokens; text: LiveCopy; bridge: SysAppsBridge; lock: LockCanvasBridge; theme: LockTheme}) {
  const [slots, setSlots] = useState<LiveSlot[] | null>(null);
  const [armed, setArmed] = useState(false);
  const [message, setMessage] = useState<string | null>(null);
  const disarm = useRef<ReturnType<typeof setTimeout> | null>(null);

  const refresh = useCallback(() => { bridge.getSlots().then(setSlots).catch(() => setSlots([])); }, [bridge]);
  useEffect(() => { refresh(); return () => { if (disarm.current) clearTimeout(disarm.current); }; }, [refresh]);

  const golden = async (slot: string) => {
    const result = await bridge.requestGoldenFallback(slot, 'user');
    setMessage(result.ok ? text.goldenDone : fill(text.goldenFailed, {error: result.error}));
    refresh();
  };
  const pressGolden = () => {
    if (disarm.current) clearTimeout(disarm.current);
    if (!armed) {
      setArmed(true);
      disarm.current = setTimeout(() => setArmed(false), GOLDEN_CONFIRM_MS);
      return;
    }
    setArmed(false);
    void golden('all');
  };

  return <ScrollView style={styles.root} contentContainerStyle={styles.content}>
    <Text style={[styles.section, {color: t.secondary}]}>{text.lockStyle}</Text>
    <View style={styles.themes}>
      {LOCK_THEMES.map(name => {
        const preview = LIVE_TOKENS[name];
        const selected = name === theme;
        return <Pressable key={name} accessibilityRole="radio" accessibilityState={{selected}} accessibilityLabel={text[`theme_${name}`]}
          onPress={() => { void lock.setTheme(name); }} testID={`live-theme-${name}`}
          style={[styles.theme, {borderColor: selected ? t.accent : t.hairline, borderWidth: selected ? 2 : 1, borderRadius: t.radius}]}>
          <View style={[styles.swatch, {backgroundColor: preview.page, borderRadius: preview.radius}]}>
            <Text style={[styles.swatchTime, {color: preview.ink, fontWeight: preview.displayWeight}]}>09:41</Text>
            <View style={[styles.swatchRule, {backgroundColor: preview.accent}]}/>
          </View>
          <Text style={[styles.themeLabel, {color: t.ink}]}>{text[`theme_${name}`]}</Text>
        </Pressable>;
      })}
    </View>

    <Text style={[styles.section, {color: t.secondary}]}>{text.liveSlots}</Text>
    {slots && slots.length === 0 ? <Text style={[styles.note, {color: t.secondary}]}>{text.noSlots}</Text> : null}
    {(slots ?? []).map(slot => <View key={slot.id} style={[styles.slot, {borderColor: t.hairline}]}>
      <View style={styles.slotMain}>
        <Text style={[styles.slotLabel, {color: t.ink}]}>{slot.label}</Text>
        <Text style={[styles.note, {color: t.secondary}]}>{slot.id}{slot.bundle ? ` · ${slot.bundle}` : ''}</Text>
      </View>
      <Text style={[styles.state, {color: slot.state === 'live' ? t.onAccent : t.ink, backgroundColor: slot.state === 'live' ? t.accent : 'transparent', borderColor: t.hairline}]}>
        {text[`slot_${slot.state}`]}
      </Text>
      {slot.state === 'live' || slot.state === 'trial' ? <Pressable accessibilityRole="button" onPress={() => { void golden(slot.id); }} hitSlop={8}>
        <Text style={[styles.slotAction, {color: t.accent}]}>{text.slotNative}</Text>
      </Pressable> : null}
    </View>)}

    <Pressable accessibilityRole="button" accessibilityLabel={text.golden} onPress={pressGolden} testID="live-golden"
      style={({pressed}) => [styles.golden, {backgroundColor: armed ? t.danger : t.ink, borderRadius: t.radius}, pressed && styles.pressed]}>
      <Text style={[styles.goldenText, {color: t.page}]}>{armed ? text.goldenConfirm : text.golden}</Text>
    </Pressable>
    {message ? <Text style={[styles.note, styles.center, {color: t.secondary}]}>{message}</Text> : null}
    <Text style={[styles.note, styles.center, {color: t.secondary}]}>{bridge.native ? text.bridgeNative : text.bridgeMock}</Text>
  </ScrollView>;
}

const styles = StyleSheet.create({
  root: {flex: 1},
  content: {paddingBottom: 24},
  section: {fontSize: 12, fontWeight: '600', letterSpacing: 0.8, textTransform: 'uppercase', marginTop: 8, marginBottom: 10},
  themes: {flexDirection: 'row', gap: 10, marginBottom: 24},
  theme: {flex: 1, padding: 6, alignItems: 'center'},
  swatch: {alignSelf: 'stretch', height: 84, padding: 8, justifyContent: 'flex-end'},
  swatchTime: {fontSize: 22, fontVariant: ['tabular-nums']},
  swatchRule: {height: 2, width: 16, marginTop: 4},
  themeLabel: {fontSize: 13, marginTop: 6},
  slot: {flexDirection: 'row', alignItems: 'center', gap: 10, paddingVertical: 12, borderBottomWidth: StyleSheet.hairlineWidth},
  slotMain: {flex: 1},
  slotLabel: {fontSize: 16, fontWeight: '600'},
  state: {fontSize: 12, fontWeight: '600', borderWidth: StyleSheet.hairlineWidth, paddingHorizontal: 8, paddingVertical: 3, overflow: 'hidden'},
  slotAction: {fontSize: 13, fontWeight: '600'},
  note: {fontSize: 12},
  center: {textAlign: 'center', marginTop: 10},
  golden: {marginTop: 28, paddingVertical: 16, alignItems: 'center'},
  goldenText: {fontSize: 16, fontWeight: '700'},
  pressed: {opacity: 0.6},
});
