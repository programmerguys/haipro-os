/**
 * Smoothly crossfading translucent gradient overlay for Bot conversations.
 *
 * Sits directly behind the conversation list inside the sliding chat pane: TAKU's Single Chat
 * passes `bot={null}` and renders nothing, while any Bot session softly washes the frosted window
 * backdrop in the hue of that Bot's avatar—updating in real time when the Bot's look changes.
 */
import React, {useEffect, useState} from 'react';
import {Animated, Easing, StyleSheet, View} from 'react-native';
import Svg, {Defs, LinearGradient, Rect, Stop} from 'react-native-svg';
import {botBackdropGradient, type BotBackdropGradient, type BotTintSource} from './botBackdropTint';
import {chatMotion, useChatAppearance} from './chatTheme';
import {useMotionAllowed} from './useMotionAllowed';

interface TransitionState {
  active: BotBackdropGradient | null;
  previous: BotBackdropGradient | null;
  revision: number;
}

function GradientWash({gradient, id}: {gradient: BotBackdropGradient; id: string}) {
  return <Svg width="100%" height="100%" preserveAspectRatio="none" style={StyleSheet.absoluteFill}>
    <Defs>
      <LinearGradient id={id} x1={gradient.x1} y1={gradient.y1} x2={gradient.x2} y2={gradient.y2}>
        {gradient.stops.map(stop => <Stop key={stop.offset} offset={stop.offset} stopColor={stop.color} stopOpacity={stop.opacity}/>)}
      </LinearGradient>
    </Defs>
    <Rect x={0} y={0} width="100%" height="100%" fill={`url(#${id})`}/>
  </Svg>;
}

/**
 * Renders the Bot-tinted translucent gradient backdrop when [bot] is non-null, with a restrained
 * crossfade on session or avatar-colour changes.
 */
export function BotBackdropTint({bot}: {bot: BotTintSource | null | undefined}) {
  const appearance = useChatAppearance();
  const motionAllowed = useMotionAllowed();
  const next = botBackdropGradient(bot, appearance);
  const [transition, setTransition] = useState<TransitionState>(() => ({active: next, previous: null, revision: 0}));
  const [progress] = useState(() => new Animated.Value(1));

  let state = transition;
  if (state.active?.key !== next?.key || state.active?.appearance !== next?.appearance) {
    state = {active: next, previous: motionAllowed ? state.active : null, revision: state.revision + 1};
    setTransition(state);
  }

  useEffect(() => {
    if (state.revision === 0) return;
    if (!motionAllowed) {
      progress.setValue(1);
      return;
    }
    progress.setValue(0);
    const animation = Animated.timing(progress, {
      toValue: 1,
      duration: chatMotion.colorMs,
      easing: Easing.out(Easing.cubic),
      useNativeDriver: true,
    });
    animation.start(({finished}) => {
      if (finished) setTransition(current => current.revision === state.revision && current.previous ? {...current, previous: null} : current);
    });
    return () => { animation.stop(); };
  }, [state.revision, motionAllowed, progress]);

  if (!state.active && !state.previous) return null;

  return <View testID={state.active ? `bot-backdrop-${state.active.key}` : 'bot-backdrop-exiting'}
    pointerEvents="none" importantForAccessibility="no-hide-descendants" style={StyleSheet.absoluteFill}>
    {state.previous && <Animated.View style={[StyleSheet.absoluteFill, {opacity: progress.interpolate({inputRange: [0, 1], outputRange: [1, 0]})}]}>
      <GradientWash gradient={state.previous} id="bot-backdrop-prev"/>
    </Animated.View>}
    {state.active && <Animated.View style={[StyleSheet.absoluteFill, {opacity: progress}]}>
      <GradientWash gradient={state.active} id="bot-backdrop-curr"/>
    </Animated.View>}
  </View>;
}
