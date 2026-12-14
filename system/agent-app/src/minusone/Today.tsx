import React, {useEffect, useState} from 'react';
import {StyleSheet, Text, View} from 'react-native';
import {sys} from '../liveshell/liveShellNative';
import {content, main, surface, textStyle} from '../ui/tokens';

// Module evaluation changes the revision. Data refreshes and parent renders do not.
const revision = 'motion-revision:' + Date.now().toString(36);

export default function Today({zh}: {zh: boolean}) {
  const [day, setDay] = useState(() => new Date());
  const [level, setLevel] = useState(() => sys.getQuickState().battery?.level);
  useEffect(() => sys.onQuickStateChanged(state => setLevel(state.battery?.level)), []);
  useEffect(() => {
    const timer = setInterval(() => {
      const now = new Date();
      setDay(prev => prev.toDateString() === now.toDateString() ? prev : now);
    }, 60_000);
    return () => clearInterval(timer);
  }, []);
  const date = zh
    ? `星期${'日一二三四五六'[day.getDay()]} ${day.getMonth() + 1}月${day.getDate()}日`
    : day.toLocaleDateString('en-US', {weekday: 'short', month: 'short', day: 'numeric'});
  const percent: `${number}%` | null = level == null ? null : `${Math.round(level * 100)}%`;
  return (
    <View nativeID={revision} collapsable={false} style={s.today}>
      <View style={s.flex} nativeID="motion:day" collapsable={false}>
        <Text accessibilityRole="header" style={[s.title, textStyle('heading-xl', zh)]}>{date}</Text>
      </View>
      {percent && <View nativeID="motion:energy" collapsable={false} style={s.battery} accessible accessibilityLabel={`${(zh ? '电量' : 'Battery')} ${percent}`}>
        <View style={s.cell}><View style={[s.charge, {width: percent}]} /></View>
        <Text style={[s.ink, textStyle('body-md-medium')]}>{percent}</Text>
      </View>}
    </View>
  );
}

const s = StyleSheet.create({
  today: {flexDirection: 'row', alignItems: 'center', gap: 8, marginBottom: 4},
  title: { color: main.foreground},
  battery: {flexDirection: 'row', alignItems: 'center', backgroundColor: surface[900], gap: 8, paddingHorizontal: 14, paddingVertical: 10, borderRadius: 99},
  cell: {width: 20, height: 12, borderWidth: 1.4, borderColor: content[800], borderRadius: 3, padding: 1.5},
  charge: {backgroundColor: main.foreground, height: '100%', borderRadius: 1},
  flex: {flex: 1},
  ink: {color: main.foreground},
});
