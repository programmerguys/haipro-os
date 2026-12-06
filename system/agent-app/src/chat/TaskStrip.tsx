/**
 * The subtasks pinned under TAKU's title row (Figma "Single Chat Flow" 1-0 1725:1986): one glass
 * capsule for each Task at work, newest first, with its name and what it is doing now ("Searching a
 * hotel"), scrolling sideways. As the row runs off either side of the screen it passes through the
 * Home feed's edge lens (EdgeBlur `refraction`): magnified slightly, its colours split, softened.
 * A capsule opens its Task. A Task waiting on the user keeps its capsule, its second line saying so
 * in the attention colour; a finished Task leaves the row (the drawer lists it), and nothing about it
 * is drawn in the conversation. It shows only what the status board read from the native threads;
 * with no Task at work there is no row.
 */
import React, {useEffect, useState} from 'react';
import {Animated, Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import {ChromeIcon} from './ChromeIcon';
import {GlassRim} from './ChatSurfaces';
import {chatColors, chatMetrics, chatMotion, chatType, themedStyles} from './chatTheme';
import {chatText} from './chatText';
import {stepIcon, stepText} from './taskStep';
import {EdgeBlur} from '../native/EdgeBlur';
import {textFor, type TextKey} from '../i18n';
import {containsChinese} from '../theme';
import type {LiveTaskStatus, TaskStep} from '../model/taskStatus';

export interface TaskCapsule {
  id: string;
  title: string;
  /** Absent: working. */
  status?: LiveTaskStatus;
  step?: TaskStep;
}

/** The status word and its colour, shared by the sidebar and the capsules. */
export function taskStatusLabel(status: LiveTaskStatus, language: 'en' | 'zh'): {text: string; color: string} {
  const t = chatText(language);
  return status === 'needsYou' ? {text: t('needsYou'), color: chatColors.statusAttention}
    : {text: t('inProgress'), color: chatColors.statusProgress};
}

/** Room above and below the capsules, so the lens's vertical magnification is not cut off. */
const LENS_ROOM = 12;
/** Body/Medium/lg (24) + 4 + Body/sm (15.6) inside 8 dp padding. */
const CAPSULE = 60;

export function TaskStrip({tasks, language, top, onOpen}: {
  tasks: readonly TaskCapsule[];
  language: 'en' | 'zh';
  /** The title row's bottom edge (window dp). */
  top: number;
  onOpen: (id: string) => void;
}) {
  const t = chatText(language), app = textFor(language);
  const [shown] = useState(() => new Animated.Value(0));
  useEffect(() => {
    Animated.timing(shown, {toValue: 1, duration: chatMotion.colorMs, useNativeDriver: true}).start();
  }, [shown]);
  return <Animated.View pointerEvents="box-none" style={[styles.strip, {top: top - LENS_ROOM, opacity: shown}]}>
    <EdgeBlur refraction style={styles.lens}>
      <ScrollView testID="task-strip" horizontal showsHorizontalScrollIndicator={false} keyboardShouldPersistTaps="handled"
        accessibilityLabel={t('activeTasks')} contentContainerStyle={styles.content}>
        {tasks.map(task => {
          const waiting = task.status === 'needsYou';
          const step = waiting ? taskStatusLabel('needsYou', language).text : stepText(task.step, key => app(key as TextKey));
          const stepColor = waiting ? chatColors.statusAttention : chatColors.placeholder;
          return <Pressable key={task.id} testID={`task-capsule-${task.id}`} accessibilityRole="button"
            accessibilityLabel={`${task.title}, ${step}`} onPress={() => onOpen(task.id)}
            style={({pressed}) => [styles.capsule, pressed && styles.pressed]}>
            <GlassRim radius={16}/>
            <Text numberOfLines={1} style={[chatType.bodyLgMedium(containsChinese(task.title)), styles.title]}>{task.title}</Text>
            <View style={styles.stepRow}>
              <ChromeIcon name={stepIcon(task.step)} size={14} color={stepColor}/>
              <Text numberOfLines={1} style={[chatType.bodySm(containsChinese(step)), styles.step, {color: stepColor}]}>{step}</Text>
            </View>
          </Pressable>;
        })}
      </ScrollView>
    </EdgeBlur>
  </Animated.View>;
}

const styles = themedStyles(() => StyleSheet.create({
  strip: {position: 'absolute', left: 0, right: 0, height: chatMetrics.strip + LENS_ROOM},
  lens: {height: CAPSULE + 2 * LENS_ROOM},
  // 16 dp from the edge, 8 dp between capsules; the last one runs off the edge into the lens.
  content: {paddingHorizontal: chatMetrics.side, paddingVertical: LENS_ROOM, gap: 8, alignItems: 'flex-start'},
  // 1725:1987: #202020 / 64 % glass, Rounded/2xl, 12 × 8 dp padding, 4 dp between the lines.
  capsule: {height: CAPSULE, borderRadius: 16, paddingHorizontal: 12, paddingVertical: 8, gap: 4, justifyContent: 'center',
    backgroundColor: chatColors.glass},
  title: {color: chatColors.textPrimary, maxWidth: 240},
  stepRow: {flexDirection: 'row', alignItems: 'center', gap: 4, maxWidth: 240},
  step: {color: chatColors.placeholder, flexShrink: 1},
  pressed: {opacity: 0.7},
}));
