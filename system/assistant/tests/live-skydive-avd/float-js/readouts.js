import React from 'react';
import {AccessibilityInfo, Animated, Easing, View} from 'react-native';

const ink = '#1B1B1B';
const secondary = 'rgba(0,0,0,0.64)';
const body = {includeFontPadding: false, fontSize: 15, lineHeight: 21, color: ink};
const detailText = {...body, fontSize: 13, lineHeight: 18, color: secondary};
const number = {...body, fontVariant: ['tabular-nums']};
const fit = {numberOfLines: 1, adjustsFontSizeToFit: true, minimumFontScale: .72};
const settle = () => Easing.bezier(.3, 0, .15, 1);

// Share one accessibility subscription across all the readouts in a surface.
// Until Android has supplied the preference, show the final state directly.
let motion = false;
let subscription;
const listeners = new Set();
function observeMotion(listener) {
  listeners.add(listener);
  if (!subscription) {
    let changed = false;
    const update = reduced => {
      changed = true;
      motion = !reduced;
      listeners.forEach(notify => notify());
    };
    const current = AccessibilityInfo.addEventListener('reduceMotionChanged', update);
    subscription = current;
    AccessibilityInfo.isReduceMotionEnabled().then(reduced => {
      if (!changed && current === subscription) update(reduced);
    }, () => {});
  }
  return () => {
    listeners.delete(listener);
    if (!listeners.size) {
      subscription.remove();
      subscription = undefined;
      motion = false;
    }
  };
}
const readMotion = () => motion;
const useMotion = () => React.useSyncExternalStore(observeMotion, readMotion, readMotion);

function useShare(target) {
  const enabled = useMotion();
  const [share] = React.useState(() => new Animated.Value(target));
  const lastTarget = React.useRef(target);
  React.useLayoutEffect(() => {
    const same = lastTarget.current === target;
    lastTarget.current = target;
    if (!enabled || same) return share.setValue(target);
    // Layout uses flex weights, so the two ends never drift apart on resize.
    const slide = Animated.timing(share, {
      toValue: target, duration: 320, easing: settle(), isInteraction: false, useNativeDriver: false,
    });
    slide.start();
    return () => slide.stop();
  }, [enabled, share, target]);
  return share;
}

function Track({fraction, color, remainder, style}) {
  const share = useShare(fraction);
  const rest = React.useMemo(() => Animated.subtract(1, share), [share]);
  return <View style={[{height: 4, flexDirection: 'row', borderRadius: 2, overflow: 'hidden',
    columnGap: remainder ? 4 : 0, backgroundColor: remainder ? 'transparent' : '#E9E9E9'}, style]}>
    <Animated.View style={{flexBasis: 0, flexGrow: share, borderRadius: 2, backgroundColor: color}}/>
    <Animated.View style={{flexBasis: 0, flexGrow: rest, borderRadius: 2, backgroundColor: remainder}}/>
  </View>;
}

// Keep only the real value in the host's measured text tree. Never synthesize
// intermediate scores or impart a direction to formatted times and identifiers.
function ChangedValue({value, identity, children, style}) {
  const enabled = useMotion();
  const [pulse] = React.useState(() => new Animated.Value(0));
  const previous = React.useRef({value, identity});
  React.useLayoutEffect(() => {
    const from = previous.current;
    previous.current = {value, identity};
    if (!enabled || identity !== from.identity || value === from.value) return pulse.setValue(0);
    const emphasis = Animated.sequence([
      Animated.timing(pulse, {toValue: 1, duration: 100, useNativeDriver: true, isInteraction: false}),
      Animated.timing(pulse, {toValue: 0, duration: 220, easing: settle(), useNativeDriver: true, isInteraction: false}),
    ]);
    emphasis.start();
    return () => emphasis.stop();
  }, [enabled, identity, value, pulse]);
  return <Animated.View style={[style, {transform: [
    {scale: pulse.interpolate({inputRange: [0, 1], outputRange: [1, 1.055]})},
  ]}]}>{children}</Animated.View>;
}

export function createReadouts({Text, Pressable}) {
  function ScoreSide({label, value, color, onPress}) {
    return <Pressable accessibilityRole="button" accessibilityLabel={`${label} ${value}`} onPress={onPress}
      style={({pressed}) => ({flex: 1, justifyContent: 'center', alignItems: 'center', paddingHorizontal: 10,
        borderRadius: 16, backgroundColor: pressed ? '#F1F1F3' : 'transparent'})}>
      <ChangedValue value={value} identity={label} style={{alignSelf: 'stretch'}}>
        <Text {...fit} style={{...number, fontSize: 64, lineHeight: 78, textAlign: 'center'}}>{value}</Text>
      </ChangedValue>
      <View style={{flexDirection: 'row', alignItems: 'center', gap: 7, paddingTop: 4}}>
        <View style={{width: 10, height: 10, borderRadius: 5, backgroundColor: color}}/>
        <Text {...fit} style={{...body, flexShrink: 1, fontWeight: '500'}}>{label}</Text>
      </View>
    </Pressable>;
  }

  function ScoreBoard({leftLabel, rightLabel, left, right, onPressLeft, onPressRight, detail,
    leftColor = '#FF5A1F', rightColor = '#1B1B1B', style}) {
    const a = Number.isFinite(left) ? Math.max(0, left) : 0;
    const b = Number.isFinite(right) ? Math.max(0, right) : 0;
    const dot = {width: 5, height: 5, borderRadius: 3, backgroundColor: ink};
    return <View style={[{height: 194, paddingVertical: 12, gap: 10}, style]}>
      {detail ? <Text numberOfLines={1} style={{...detailText, textAlign: 'center'}}>{detail}</Text> : null}
      <View style={{flex: 1, flexDirection: 'row'}}>
        <ScoreSide label={leftLabel} value={left} color={leftColor} onPress={onPressLeft}/>
        <ScoreSide label={rightLabel} value={right} color={rightColor} onPress={onPressRight}/>
        <View pointerEvents="none" style={{position: 'absolute', left: '50%', top: '50%',
          marginLeft: -2.5, marginTop: -23, gap: 11}}>
          <View style={dot}/><View style={dot}/>
        </View>
      </View>
      <Track fraction={a + b ? a / (a + b) : .5} color={leftColor} remainder={rightColor}/>
    </View>;
  }

  function FlipCard({front, back, flipped, onPress, detail, style}) {
    const enabled = useMotion();
    const [face, setFace] = React.useState(flipped);
    const [angle] = React.useState(() => new Animated.Value(0));
    React.useLayoutEffect(() => {
      if (!enabled) {
        angle.setValue(0);
        setFace(flipped);
        return;
      }
      let active = true;
      const leaving = face !== flipped;
      const turn = Animated.timing(angle, {
        toValue: leaving ? (flipped ? 90 : -90) : 0, duration: leaving ? 120 : 160,
        easing: leaving ? Easing.in(Easing.quad) : Easing.out(Easing.quad),
        useNativeDriver: true, isInteraction: false,
      });
      turn.start(({finished}) => {
        if (active && finished && leaving) {
          angle.setValue(flipped ? -90 : 90);
          setFace(flipped);
        }
      });
      return () => { active = false; turn.stop(); };
    }, [angle, enabled, face, flipped]);
    const shown = enabled ? face : flipped;
    const content = shown ? back : front;
    const color = shown ? ink : '#FFFFFF';
    return <Pressable accessibilityRole="button" accessibilityLabel={`翻面，${content}`} onPress={onPress}
      style={({pressed}) => [{height: 210}, style, pressed && {opacity: .86}]}>
      <Animated.View style={{flex: 1, borderRadius: 16, padding: 16,
        backgroundColor: shown ? '#F1F1F3' : ink,
        transform: [{perspective: 850}, {rotateY: angle.interpolate({
          inputRange: [-90, 90], outputRange: ['-90deg', '90deg'],
        })}]}}>
        <View style={{flexDirection: 'row', alignItems: 'center', gap: 4, height: 18}}>
          {[false, true].map(side => <View key={String(side)} style={{height: 4, borderRadius: 2,
            width: side === shown ? 18 : 6, opacity: side === shown ? 1 : .3, backgroundColor: color}}/>)}
          {detail ? <Text numberOfLines={1} style={{...detailText, color, opacity: .8,
            flex: 1, textAlign: 'right'}}>{detail}</Text> : null}
        </View>
        <View style={{flex: 1, justifyContent: 'center'}}>
          <Text adjustsFontSizeToFit minimumFontScale={.5} numberOfLines={4}
            style={{...body, color, fontSize: 30, lineHeight: 35, fontWeight: '500', textAlign: 'center'}}>{content}</Text>
        </View>
        <Text style={{...detailText, color, opacity: .76, textAlign: 'center'}}>翻面</Text>
      </Animated.View>
    </Pressable>;
  }

  function MetricValue({label, value, unit, detail, style}) {
    return <View style={[{height: 86, maxHeight: 86, flexGrow: 1, flexShrink: 1, minWidth: 0,
      alignItems: 'center', justifyContent: 'center', gap: 2}, style]}>
      <ChangedValue identity={JSON.stringify([label, unit])} value={value}
        style={{flexDirection: 'row', alignItems: 'baseline', justifyContent: 'center', gap: 4, maxWidth: '96%'}}>
        <Text {...fit} style={{...number, flexShrink: 1, fontSize: 30, lineHeight: 36}}>{value}</Text>
        {unit ? <Text {...fit} style={{...detailText, maxWidth: '40%'}}>{unit}</Text> : null}
      </ChangedValue>
      <Text {...fit} style={{...body, fontSize: 14, lineHeight: 19}}>{label}</Text>
      {detail ? <Text numberOfLines={1} style={detailText}>{detail}</Text> : null}
    </View>;
  }

  function DataRow({label, value, detail, accent, style}) {
    return <View style={[{minHeight: 54, flexDirection: 'row', alignItems: 'center', gap: 10,
      paddingHorizontal: 12, paddingVertical: 8, borderRadius: 12, backgroundColor: 'rgba(0,0,0,0.06)'}, style]}>
      {accent ? <View style={{height: 10, width: 10, borderRadius: 5, backgroundColor: accent}}/> : null}
      <View style={{flex: 1, minWidth: 0, gap: 1}}>
        <Text numberOfLines={1} style={{...body, fontWeight: '500'}}>{label}</Text>
        {detail ? <Text numberOfLines={1} style={detailText}>{detail}</Text> : null}
      </View>
      <Text {...fit} style={{...number, fontSize: 20, lineHeight: 26, maxWidth: '55%', textAlign: 'right'}}>{value}</Text>
    </View>;
  }

  function ProgressTrack({value, total, style}) {
    const ratio = Number.isFinite(value) && Number.isFinite(total) && total > 0 ? value / total : 0;
    return <Track fraction={Math.min(1, Math.max(0, ratio))} color={ink} style={style}/>;
  }

  return {ScoreBoard, FlipCard, MetricValue, DataRow, ProgressTrack};
}
