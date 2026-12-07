/**
 * The Task list's filter button and the light panel it opens. The panel is also the legend: each device with its
 * glyph, number, name and presence (`🖥① Mac mini •`), so the list itself needs no legend row. Below it the origin
 * (everything, HaiPro's own, imported and not yet taken over) and the order (recent first by default, running first,
 * by device). The button carries a small dot while anything is other than the default.
 */
import React, {memo} from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';
import type {Computer, DeviceFilter} from '../model/computers';
import {nodeFilter} from '../model/computers';
import {DEFAULT_VIEW, ORIGIN_FILTERS, TASK_SORTS, isDefaultView, type OriginFilter, type TaskListView, type TaskSort} from '../model/taskListView';
import {taskListTextFor, type TaskListText} from '../i18n/taskList';
import {fill} from '../i18n/taskTrace';
import {containsChinese} from '../theme';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {CheckIcon, DeviceBadge, FilterIcon} from './TaskGlyphs';

type Language = 'en' | 'zh';

/** 18 dp glyph in the New task button's own footprint; the dot sits at its upper right. */
export function FilterButton({view, open, language, onPress}: {view: TaskListView; open: boolean; language: Language; onPress: () => void}) {
  const t = taskListTextFor(language);
  const on = !isDefaultView(view);
  return <Pressable testID="sidebar-filter" accessibilityRole="button" accessibilityLabel={on ? t.filterSortOn : t.filterSort}
    accessibilityState={{expanded: open}} onPress={onPress} hitSlop={15} style={({pressed}) => [styles.button, pressed && styles.pressedOpacity]}>
    <FilterIcon size={18}/>
    {on && <View testID="sidebar-filter-dot" style={styles.buttonDot}/>}
  </Pressable>;
}

const originLabel = (origin: OriginFilter, t: TaskListText) => ({all: t.all, native: t.originNative, imported: t.originImported})[origin];
const sortLabel = (sort: TaskSort, t: TaskListText) => ({recent: t.sortRecent, running: t.sortRunning, device: t.sortDevice})[sort];

/** The panel's content; the sidebar places it under the button. */
export const TaskFilterPanel = memo(function TaskFilterPanel({roster, view, showOrigin, language, onChange}: {
  roster: readonly Computer[]; view: TaskListView; showOrigin: boolean; language: Language; onChange: (view: TaskListView) => void;
}) {
  const t = taskListTextFor(language);
  const device = (key: DeviceFilter, label: string, glyph: React.ReactNode, computer?: Computer) => {
    const on = view.device === key;
    const presence = computer && computer.presence !== 'unknown' ? computer.presence : null;
    const spoken = [label, computer?.running ? fill(t.running, {count: computer.running}) : '', on ? t.selected : ''].filter(Boolean).join(', ');
    return <Pressable key={key} testID={`filter-device-${key}`} accessibilityRole="radio" accessibilityState={{checked: on}} accessibilityLabel={spoken}
      onPress={() => onChange({...view, device: key})} style={({pressed}) => [styles.deviceRow, pressed && styles.pressed]}>
      <View style={styles.glyph}>{glyph}</View>
      <Text numberOfLines={1} style={[chatType.bodyMd(containsChinese(label)), on ? styles.primary : styles.secondary, styles.grow]}>{label}</Text>
      {presence && <View testID={`filter-presence-${key}-${presence}`} style={[styles.presence, presence === 'online' ? styles.online : styles.offline]}/>}
      <View style={styles.check}>{on && <CheckIcon size={16}/>}</View>
    </Pressable>;
  };
  const chips = <K extends string>(group: string, keys: readonly K[], chosen: K, label: (key: K) => string, pick: (key: K) => void) =>
    <View accessibilityRole="radiogroup" style={styles.chips}>
      {keys.map(key => {
        const on = key === chosen;
        return <Pressable key={key} testID={`filter-${group}-${key}`} accessibilityRole="radio" accessibilityState={{checked: on}} accessibilityLabel={label(key)}
          onPress={() => pick(key)} style={({pressed}) => [styles.chip, on && styles.chipOn, pressed && !on && styles.pressed]}>
          <Text numberOfLines={1} style={[chatType.bodySm(language === 'zh'), on ? styles.chipTextOn : styles.secondary]}>{label(key)}</Text>
        </Pressable>;
      })}
    </View>;
  return <View testID="task-filter-panel" style={styles.panel}>
    {roster.length > 0 && <View style={styles.section}>
      <Text accessibilityRole="header" style={[chatType.bodySm(language === 'zh'), styles.label]}>{t.device}</Text>
      <View>
        {device('all', t.all, <View style={styles.allGlyph}><View style={styles.allDot}/><View style={styles.allDot}/><View style={styles.allDot}/></View>)}
        {device('local', t.thisPhone, <DeviceBadge kind="phone" size={16} color={chatColors.textSecondary}/>)}
        {roster.map(computer => device(nodeFilter(computer.nodeId), computer.label,
          <DeviceBadge testID={`filter-badge-${computer.nodeId}`} kind={computer.kind} number={computer.number} size={16} color={chatColors.textSecondary}/>, computer))}
      </View>
    </View>}
    {showOrigin && <View style={styles.section}>
      <Text accessibilityRole="header" style={[chatType.bodySm(language === 'zh'), styles.label]}>{t.origin}</Text>
      {chips('origin', ORIGIN_FILTERS, view.origin, key => originLabel(key, t), origin => onChange({...view, origin}))}
    </View>}
    <View style={styles.section}>
      <Text accessibilityRole="header" style={[chatType.bodySm(language === 'zh'), styles.label]}>{t.order}</Text>
      {chips('sort', TASK_SORTS, view.sort, key => sortLabel(key, t), sort => onChange({...view, sort}))}
    </View>
    {!isDefaultView(view) && <Pressable testID="filter-reset" accessibilityRole="button" accessibilityLabel={t.reset} hitSlop={8}
      onPress={() => onChange(DEFAULT_VIEW)} style={({pressed}) => [styles.reset, pressed && styles.pressedOpacity]}>
      <Text style={[chatType.bodySmMedium(language === 'zh'), styles.secondary]}>{t.reset}</Text>
    </Pressable>}
  </View>;
});

export const FILTER_PANEL_WIDTH = 288;

const styles = themedStyles(() => StyleSheet.create({
  button: {width: 18, height: 18, alignItems: 'center', justifyContent: 'center'},
  buttonDot: {position: 'absolute', top: -2, right: -3, width: 6, height: 6, borderRadius: 3, backgroundColor: chatColors.brand},
  panel: {width: FILTER_PANEL_WIDTH, maxWidth: '100%', paddingHorizontal: 8, paddingTop: 12, paddingBottom: 12, gap: 14, borderRadius: 16,
    backgroundColor: chatColors.popover, borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline,
    shadowColor: '#000', shadowOpacity: 0.18, shadowRadius: 24, shadowOffset: {width: 0, height: 8}, elevation: 12},
  section: {gap: 6},
  label: {color: chatColors.textPlaceholder, paddingHorizontal: 8},
  deviceRow: {flexDirection: 'row', alignItems: 'center', gap: 10, height: 40, paddingHorizontal: 8, borderRadius: 10},
  glyph: {width: 24, alignItems: 'flex-start', justifyContent: 'center'},
  allGlyph: {flexDirection: 'row', gap: 2.5, paddingLeft: 1},
  allDot: {width: 3.5, height: 3.5, borderRadius: 1.75, backgroundColor: chatColors.textSecondary},
  presence: {width: 6, height: 6, borderRadius: 3},
  online: {backgroundColor: chatColors.statusDone},
  offline: {backgroundColor: chatColors.textPlaceholder},
  check: {width: 16, alignItems: 'center'},
  chips: {flexDirection: 'row', flexWrap: 'wrap', gap: 6, paddingHorizontal: 8},
  chip: {height: 28, paddingHorizontal: 12, borderRadius: 14, justifyContent: 'center', backgroundColor: chatColors.fillControl},
  chipOn: {backgroundColor: chatColors.chosen},
  chipTextOn: {color: chatColors.onChosen},
  reset: {alignSelf: 'flex-end', paddingHorizontal: 8, paddingVertical: 2},
  pressed: {backgroundColor: chatColors.fillControl},
  pressedOpacity: {opacity: 0.7},
  primary: {color: chatColors.textPrimary},
  secondary: {color: chatColors.textSecondary},
  grow: {flex: 1},
}));
