/**
 * Live Clock tool: stopwatch with laps, countdown timer, world clock. All local; state is saved as
 * wall-clock anchors (./clockModel) so a hot swap or a surface restart keeps counting.
 * Not an alarm: a countdown that ends while this surface is gone does not ring (the native Clock app
 * owns alarms); it simply shows "Done" when reopened.
 */
import React, {useEffect, useRef, useState} from 'react';
import {Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import AsyncStorage from '@react-native-async-storage/async-storage';
import {
  elapsed, formatCountdown, formatDuration, initialClockState, isCountdownDone, lapSplits, lapStopwatch, pauseCountdown, pauseStopwatch,
  remaining, resetCountdown, resetStopwatch, restoreClockState, setCountdown, startCountdown, startStopwatch, zoneTime, type ClockState,
} from './clockModel';
import {fill, type LiveCopy} from './liveCopy';
import type {LiveTokens} from './liveTokens';

export const CLOCK_STORAGE_KEY = 'taku.liveapps.clock.v1';
type Mode = 'stopwatch' | 'timer' | 'world';
const PRESETS_MIN = [1, 3, 5, 10, 25, 60];

export default function ClockApp({t, text}: {t: LiveTokens; text: LiveCopy}) {
  const [mode, setMode] = useState<Mode>('stopwatch');
  const [state, setState] = useState<ClockState>(initialClockState);
  const [now, setNow] = useState(() => Date.now());
  const restored = useRef(false);

  useEffect(() => {
    AsyncStorage.getItem(CLOCK_STORAGE_KEY).then(raw => { if (raw) setState(restoreClockState(raw)); })
      .catch(() => undefined).finally(() => { restored.current = true; });
  }, []);
  useEffect(() => {
    if (restored.current) AsyncStorage.setItem(CLOCK_STORAGE_KEY, JSON.stringify(state)).catch(() => undefined);
  }, [state]);

  // Tick only while something visible moves: 10 fps for the stopwatch, 4 fps for the timer, 1/min for world.
  const running = (mode === 'stopwatch' && state.stopwatch.running) || (mode === 'timer' && state.countdown.endsAt !== null);
  const interval = mode === 'world' ? 15_000 : running ? (mode === 'stopwatch' && !t.reduceMotion ? 100 : 250) : 0;
  useEffect(() => {
    const tick = () => setNow(Date.now());
    const first = setTimeout(tick, 0); // catch up at once after a mode switch
    const timer = interval ? setInterval(tick, interval) : null;
    return () => { clearTimeout(first); if (timer) clearInterval(timer); };
  }, [interval]);

  const sw = state.stopwatch, cd = state.countdown;
  const update = (patch: Partial<ClockState>) => setState(s => ({...s, ...patch}));
  const tabs: Mode[] = ['stopwatch', 'timer', 'world'];
  const done = isCountdownDone(cd, now);

  return <View style={styles.root}>
    <View style={[styles.segments, {borderColor: t.hairline}]}>
      {tabs.map(m => <Pressable key={m} accessibilityRole="tab" accessibilityState={{selected: mode === m}} onPress={() => setMode(m)}
        style={[styles.segment, mode === m && {backgroundColor: t.ink}]}>
        <Text style={[styles.segmentText, {color: mode === m ? t.page : t.secondary}]}>{text[m]}</Text>
      </Pressable>)}
    </View>

    {mode === 'stopwatch' ? <>
      <Text style={[styles.big, {color: t.ink, fontWeight: t.displayWeight}]} testID="clock-stopwatch">{formatDuration(elapsed(sw, now))}</Text>
      <View style={styles.row}>
        <Button t={t} label={sw.running ? text.lap : text.reset} onPress={() => update({stopwatch: sw.running ? lapStopwatch(sw, Date.now()) : resetStopwatch()})}/>
        <Button t={t} primary label={sw.running ? text.pause : sw.accumulated ? text.resume : text.start}
          onPress={() => update({stopwatch: sw.running ? pauseStopwatch(sw, Date.now()) : startStopwatch(sw, Date.now())})}/>
      </View>
      <ScrollView style={styles.list}>
        {lapSplits(sw.laps).map((split, i) => <View key={sw.laps.length - i} style={[styles.listRow, {borderColor: t.hairline}]}>
          <Text style={[styles.listLabel, {color: t.secondary}]}>{fill(text.lapN, {n: sw.laps.length - i})}</Text>
          <Text style={[styles.listValue, {color: t.ink}]}>{formatDuration(split)}</Text>
        </View>)}
      </ScrollView>
    </> : null}

    {mode === 'timer' ? <>
      <Text style={[styles.big, {color: done ? t.accent : t.ink, fontWeight: t.displayWeight}]} testID="clock-timer">
        {done ? text.done : formatCountdown(remaining(cd, now))}
      </Text>
      <View style={styles.presets}>
        {PRESETS_MIN.map(min => <Pressable key={min} disabled={cd.endsAt !== null} onPress={() => update({countdown: setCountdown(cd, min * 60_000)})}
          style={[styles.preset, {borderColor: cd.durationMs === min * 60_000 ? t.ink : t.hairline, borderRadius: t.radius, opacity: cd.endsAt !== null ? 0.4 : 1}]}>
          <Text style={[styles.presetText, {color: t.ink}]}>{min} {text.minutesShort}</Text>
        </Pressable>)}
      </View>
      <View style={styles.row}>
        <Button t={t} label={text.reset} onPress={() => update({countdown: resetCountdown(cd)})}/>
        <Button t={t} primary label={cd.endsAt !== null && !done ? text.pause : text.start}
          onPress={() => update({countdown: done ? startCountdown(resetCountdown(cd), Date.now()) : cd.endsAt !== null ? pauseCountdown(cd, Date.now()) : startCountdown(cd, Date.now())})}/>
      </View>
    </> : null}

    {mode === 'world' ? <ScrollView style={styles.list}>
      {state.zones.map(zone => {
        const z = zoneTime(now, zone);
        const day = z.dayOffset === 0 ? text.today : z.dayOffset < 0 ? text.yesterday : text.tomorrow;
        return <View key={zone} style={[styles.worldRow, {borderColor: t.hairline}]}>
          <View>
            <Text style={[styles.city, {color: t.ink}]}>{z.city}</Text>
            <Text style={[styles.listLabel, {color: t.secondary}]}>{day}</Text>
          </View>
          <Text style={[styles.worldTime, {color: t.ink, fontWeight: t.displayWeight}]}>{z.hhmm}</Text>
        </View>;
      })}
    </ScrollView> : null}
  </View>;
}

export function Button({t, label, onPress, primary = false}: {t: LiveTokens; label: string; onPress: () => void; primary?: boolean}) {
  return <Pressable accessibilityRole="button" accessibilityLabel={label} onPress={onPress}
    style={({pressed}) => [styles.button, {borderColor: primary ? t.accent : t.hairline, backgroundColor: primary ? t.accent : 'transparent', borderRadius: t.radius}, pressed && styles.pressed]}>
    <Text style={[styles.buttonText, {color: primary ? t.onAccent : t.ink}]}>{label}</Text>
  </Pressable>;
}

const styles = StyleSheet.create({
  root: {flex: 1},
  segments: {flexDirection: 'row', borderWidth: StyleSheet.hairlineWidth, marginBottom: 24},
  segment: {flex: 1, alignItems: 'center', paddingVertical: 10},
  segmentText: {fontSize: 14, fontWeight: '600'},
  big: {fontSize: 64, letterSpacing: -2, fontVariant: ['tabular-nums'], textAlign: 'center', marginVertical: 24},
  row: {flexDirection: 'row', justifyContent: 'space-between', gap: 12},
  button: {flex: 1, alignItems: 'center', paddingVertical: 14, borderWidth: 1},
  buttonText: {fontSize: 16, fontWeight: '600'},
  pressed: {opacity: 0.6},
  list: {marginTop: 16, flex: 1},
  listRow: {flexDirection: 'row', justifyContent: 'space-between', paddingVertical: 12, borderBottomWidth: StyleSheet.hairlineWidth},
  listLabel: {fontSize: 14},
  listValue: {fontSize: 16, fontVariant: ['tabular-nums']},
  presets: {flexDirection: 'row', flexWrap: 'wrap', justifyContent: 'center', gap: 8, marginBottom: 24},
  preset: {borderWidth: 1, paddingHorizontal: 14, paddingVertical: 8},
  presetText: {fontSize: 14, fontVariant: ['tabular-nums']},
  worldRow: {flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center', paddingVertical: 16, borderBottomWidth: StyleSheet.hairlineWidth},
  city: {fontSize: 18, fontWeight: '600'},
  worldTime: {fontSize: 36, fontVariant: ['tabular-nums']},
});
