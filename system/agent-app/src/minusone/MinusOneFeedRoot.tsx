/** Live UI source of the single -1 page. Home draws the wallpaper and owns the entry below it. */
import React, {memo, useCallback, useLayoutEffect, useMemo, useRef, useState} from 'react';
import {Animated, Easing, Pressable, ScrollView, StatusBar, StyleSheet, Text, View, type LayoutChangeEvent, type TextProps} from 'react-native';
import {requireOptionalNativeModule} from 'expo';
import {useLocales} from 'expo-localization';
import Svg, {Path} from 'react-native-svg';
import {languageFor} from '../i18n';
import {useMotionAllowed} from '../chat/useMotionAllowed';
import {ProgramRegion} from '../motion/ProgramRegion';
import MinusOneProgram from '../livemdx/MinusOne';
import TodayContent from './Today';
import {useFeedContinuity, type FeedContinuity} from './useFeedContinuity';
import {useLiveData} from '../liveshell/useLiveData';
import {useHotBundleFirstFrame} from '../native/hotBundle';
import {content, containsCjk, main, surface, textStyle} from '../ui/tokens';
import {feedTop, presentation, readFeed, type FeedAction, type Update} from './feedModel';
import {rowOffsets, valueDirection, type RowPosition} from './feedMotion';

const home = requireOptionalNativeModule<{feedAction?(op: FeedAction, id: string): Promise<string | null>}>('TakuHome');

const copy = {
  zh: {
    empty: '暂无新动态', loading: '正在载入动态…', unavailable: '暂时无法载入动态', retry: '重试',
    pin: '置顶', unpin: '取消置顶', remove: '移除', removed: '已移除', restore: '撤销',
    failed: '未能更新这条动态', pinned: '已置顶', close: '关闭',
  },
  en: {
    empty: 'No new updates', loading: 'Loading updates…', unavailable: 'Updates unavailable', retry: 'Retry',
    pin: 'Pin', unpin: 'Unpin', remove: 'Remove', removed: 'Removed', restore: 'Undo',
    failed: 'Couldn’t update this item', pinned: 'Pinned', close: 'Close',
  },
};
type Labels = typeof copy.zh;

const Today = memo(TodayContent);

function Action({label, onPress, primary = false}: {label: string; onPress: () => void; primary?: boolean}) {
  return (
    <Pressable accessibilityRole="button" onPress={onPress}
      style={({pressed}) => [s.action, primary && s.primary, pressed && s.down]}>
      <Text style={[textStyle('body-md-medium', containsCjk(label)), primary ? s.white : s.ink]}>{label}</Text>
    </Pressable>
  );
}

// Animated.timing is registered by installHotCut. A barrier stop settles to the latest state;
// a newer animation instead takes over the old one without running its completion callback.
function useTransition(initial: number) {
  const [value] = useState(() => new Animated.Value(initial));
  const running = useRef<Animated.CompositeAnimation | null>(null);
  const stop = useCallback(() => {
    const previous = running.current;
    running.current = null;
    previous?.stop();
  }, []);
  useLayoutEffect(() => stop, [stop]);
  const to = useCallback((target: number, duration: number, from?: number, done?: () => void) => {
    stop();
    if (!duration || from === target) {
      value.setValue(target);
      done?.();
      return;
    }
    if (from != null) value.setValue(from);
    const driver = Animated.timing(value, {
      toValue: target, duration, easing: Easing.out(Easing.cubic), isInteraction: false, useNativeDriver: false,
    });
    running.current = driver;
    driver.start(({finished}) => {
      if (running.current !== driver) return;
      running.current = null;
      if (!finished) value.setValue(target);
      done?.();
    });
  }, [stop, value]);
  return [value, to, stop] as const;
}

type UpdatedTextProps = TextProps & {children: string; motion: boolean; app?: string; metric?: string; quantityId?: string};

function UpdatedText({children, motion, app, metric, quantityId, style, ...props}: UpdatedTextProps) {
  const prior = useRef({children, app, metric, quantityId});
  const [opacity, fade] = useTransition(1);
  const [translateY, slide] = useTransition(0);
  useLayoutEffect(() => {
    const old = prior.current;
    prior.current = {children, app, metric, quantityId};
    if (!motion) { fade(1, 0); slide(0, 0); return; }
    if (children === old.children) return;
    const direction = metric && old.app === app && old.metric === metric && old.quantityId === quantityId
      ? valueDirection(old.children, children, quantityId) : 0;
    // Render only the new value: no old-text overlay survives a redaction or removal.
    fade(1, direction ? 180 : 160, direction ? 0.45 : 0.5);
    slide(0, direction ? 180 : 0, direction * 8);
  }, [app, children, fade, metric, motion, quantityId, slide]);
  return <Animated.Text {...props} style={[style, {opacity, transform: [{translateY}]}]}>{children}</Animated.Text>;
}

function Expander({expanded, motion, children}: {expanded: boolean; motion: boolean; children: React.ReactNode}) {
  const [open, setOpen] = useState(expanded);
  const [height, setHeight] = useState(64);
  const [progress, reveal] = useTransition(expanded ? 1 : 0);
  const target = useRef(expanded);
  // Attach immediately on open; when closing keep only the clipped, inert actions until settled.
  if (expanded && !open) setOpen(true);
  useLayoutEffect(() => {
    if (target.current === expanded && motion) return;
    target.current = expanded;
    reveal(expanded ? 1 : 0, motion ? 180 : 0, undefined, () => { if (!expanded) setOpen(false); });
  }, [expanded, motion, reveal]);
  if (!open) return null;
  return (
    <Animated.View style={{overflow: 'hidden', height: progress.interpolate({inputRange: [0, 1], outputRange: [0, height]}), opacity: progress}}
      pointerEvents={expanded ? 'auto' : 'none'} importantForAccessibility={expanded ? 'auto' : 'no-hide-descendants'}
      accessibilityElementsHidden={!expanded}>
      <View style={s.actions} onLayout={e => setHeight(e.nativeEvent.layout.height)}>{children}</View>
    </Animated.View>
  );
}

type RowProps = Update & {continuity: FeedContinuity; labels: Labels; change: (op: FeedAction, id: string) => void; motion: boolean};

// Only the wrapper moves. Including the inverse translation in the *first* commit prevents a
// frame at the destination followed by a jump back. Retarget the same driver on rapid reversals.
type Placement = {order: string; shift: number; frames: Map<string, RowPosition>};
const FeedRow = memo(function FeedRow({order, shift, frames, ...props}: RowProps & Placement) {
  const {objectId: id, motion} = props;
  const [offset, move] = useTransition(0);
  const [last, setLast] = useState({order, base: 0});
  if (last.order !== order) setLast({order, base: last.base + (motion ? shift : 0)});
  const {base} = last;
  const translateY = useMemo(() => offset.interpolate({
    inputRange: [0, 1], outputRange: [base, base + 1], extrapolate: 'extend',
  }), [base, offset]);
  const previous = useRef(0);
  useLayoutEffect(() => {
    const changed = previous.current !== base;
    previous.current = base;
    if (changed || !motion) move(-base, motion ? 240 : 0);
  }, [base, motion, move]);
  const layout = useCallback((e: LayoutChangeEvent) => {
    const {y, height} = e.nativeEvent.layout;
    frames.set(id, {y, height});
  }, [id, frames]);
  useLayoutEffect(() => () => { frames.delete(id); }, [frames, id]);
  return (
    <Animated.View onLayout={layout} style={{transform: [{translateY}], zIndex: props.pinned ? 1 : 0}}>
      <FeedItem {...props} />
    </Animated.View>
  );
});

// Memo compares scalar props even when a new bus snapshot recreates every Update object.
const FeedItem = memo(function FeedItem({labels, change, motion, continuity, ...item}: RowProps) {
  const [expanded, setExpanded] = useState(() => continuity.expanded.has(item.motionKey));
  useLayoutEffect(() => {
    if (expanded && item.motionKey) continuity.expanded.add(item.motionKey);
    return () => { continuity.expanded.delete(item.motionKey); };
  }, [continuity, expanded, item.motionKey]);
  const {title, subtitle, value} = presentation(item, expanded);
  const op = item.pinned ? 'unpin' : 'pin';
  return (
    <View nativeID={item.motionKey ? `motion:card-${item.motionKey}` : undefined} collapsable={false} style={s.card}>
      <Pressable accessibilityRole="button" accessibilityState={{expanded}} onPress={() => setExpanded(!expanded)}
        style={({pressed}) => [s.body, pressed && s.down]}>
        <View style={s.row}>
          <UpdatedText motion={motion} numberOfLines={1} style={[s.meta, s.flex, textStyle('body-sm-medium', containsCjk(item.app))]}>
            {[item.pinned ? labels.pinned : '', item.app].filter(Boolean).join(' · ')}
          </UpdatedText>
          {item.createdAt != null && <Text style={[s.meta, textStyle('body-sm')]}>
            {new Date(item.createdAt).toTimeString().slice(0, 5)}
          </Text>}
          <Svg width={16} height={16} viewBox="0 0 16 16">
            <Path d={expanded ? 'M4 10L8 6L12 10' : 'M4 6L8 10L12 6'} fill="none" stroke={content[700]} strokeWidth={1.5} strokeLinecap="round" />
          </Svg>
        </View>
        <View style={s.row}>
          <UpdatedText motion={motion} numberOfLines={expanded ? undefined : 3} style={[s.ink, s.flex, textStyle('body-xl-medium', containsCjk(title))]}>{title}</UpdatedText>
          {!!value && <UpdatedText motion={motion} app={item.app} metric={item.quantityId || item.label || item.summary} quantityId={item.quantityId}
            numberOfLines={expanded ? undefined : 1} style={[s.ink, s.value, textStyle('body-lg-medium', containsCjk(value))]}>{value}</UpdatedText>}
        </View>
        {!!subtitle && <UpdatedText motion={motion} numberOfLines={expanded ? undefined : 2} style={[s.meta, textStyle('body-md', containsCjk(subtitle))]}>{subtitle}</UpdatedText>}
      </Pressable>
      {home?.feedAction && <Expander motion={motion} expanded={expanded}>
        <Action primary label={labels[op]} onPress={() => change(op, item.id)} />
        <Action label={labels.remove} onPress={() => change('remove', item.id)} />
      </Expander>}
    </View>
  );
});

export default function MinusOneFeedRoot({homeLocale, motionSession}: {homeLocale?: string; motionSession?: string} = {}) {
  useHotBundleFirstFrame();
  const locales = useLocales();
  const lang = languageFor(homeLocale ?? locales[0]?.languageTag);
  return (
    <View style={s.flex} nativeID="taku-live-feed" collapsable={false}>
      <FeedBoundary labels={copy[lang]}><FeedPage lang={lang} session={motionSession} /></FeedBoundary>
    </View>
  );
}

// A broken feed extension must never take the independent conversation down with it.
class FeedBoundary extends React.Component<{children: React.ReactNode; labels: Labels}, {failed: boolean}> {
  state = {failed: false};
  static getDerivedStateFromError() { return {failed: true}; }
  render() {
    if (!this.state.failed) return this.props.children;
    const {labels} = this.props;
    return (
      <View style={[s.notice, {margin: 16, marginTop: feedTop(StatusBar.currentHeight)}]}>
        <Text style={[s.flex, s.ink]}>{labels.unavailable}</Text>
        <Action label={labels.retry} onPress={() => this.setState({failed: false})} />
      </View>
    );
  }
}

function FeedPage({lang, session}: {lang: keyof typeof copy; session?: string}) {
  const labels = copy[lang];
  const motion = useMotionAllowed();
  const feed = readFeed(useLiveData('feed.cards', null));
  const [above, setAbove] = useState(false);
  const [below, setBelow] = useState(false);
  const [frames] = useState(() => new Map<string, RowPosition>());
  const {continuity, scrollProps, removed, setRemoved, beginAction} = useFeedContinuity(session, feed);
  const ids = feed.updates.map(item => item.objectId);
  // A row can stay at the same index but move when a taller sibling crosses it.
  // Consume each permutation once, even if another data update arrives before onLayout.
  const order = ids.map(id => id.length + ':' + id).join('');
  const shifts = motion ? rowOffsets(ids, frames) : [];
  const [failed, setFailed] = useState(false);
  const busy = useRef(false);
  const list = useRef<React.ComponentRef<typeof ScrollView>>(null);
  const change = useCallback(async (op: FeedAction, id: string) => {
    if (busy.current || !home?.feedAction) return;
    busy.current = true;
    const finish = beginAction();
    try {
      const error = await home.feedAction(op, id);
      setFailed(!!error);
      if (error || op === 'remove' || op === 'pin') list.current?.scrollTo({y: 0, animated: motion});
      if (!error && op === 'remove') setRemoved(id);
      if (!error && op === 'restore') setRemoved(null);
    } catch {
      setFailed(true);
      list.current?.scrollTo({y: 0, animated: motion});
    } finally {
      busy.current = false;
      finish();
    }
  }, [motion, beginAction, setRemoved]);
  if (MinusOneProgram) {
    return <MinusOneProgram lang={lang} labels={labels} updates={feed.updates} status={feed.status}
      topInset={feedTop(StatusBar.currentHeight)} motion={motion} scrollProps={scrollProps} listRef={list}
      change={change} canChange={!!home?.feedAction} failed={failed} removed={removed}
      clearFailure={() => setFailed(false)} clearUndo={() => setRemoved(null)}
      today={<Today zh={lang === 'zh'} />}
      before={<ProgramRegion target="feed" gap={12} onOccupied={setAbove} />}
      after={<ProgramRegion target="feed.end" gap={12} onOccupied={setBelow} />} />;
  }
  const status = feed.status === 'error' ? labels.unavailable :
    feed.status === 'loading' ? labels.loading : feed.updates.length || removed || above || below ? null : labels.empty;
  return (
    <ScrollView {...scrollProps} ref={list} showsVerticalScrollIndicator={false} contentContainerStyle={[s.list, {paddingTop: feedTop(StatusBar.currentHeight)}]}>
      <Today zh={lang === 'zh'} />
      <ProgramRegion target="feed" gap={12} onOccupied={setAbove} />
      {removed && <View style={s.notice}>
        <Text accessibilityLiveRegion="polite" style={[s.flex, s.ink, textStyle('body-lg', lang === 'zh')]}>{labels.removed}</Text>
        <Action primary label={labels.restore} onPress={() => change('restore', removed)} />
        <Action label={labels.close} onPress={() => setRemoved(null)} />
      </View>}
      {failed && <View style={s.notice}>
        <Text accessibilityLiveRegion="polite" style={[s.flex, s.ink, textStyle('body-lg', lang === 'zh')]}>{labels.failed}</Text>
        <Action label={labels.close} onPress={() => setFailed(false)} />
      </View>}
      {feed.updates.map((item, index) => <FeedRow key={item.objectId} continuity={continuity} order={order} shift={shifts[index] ?? 0} frames={frames} {...item} labels={labels} change={change} motion={motion} />)}
      <ProgramRegion target="feed.end" gap={12} onOccupied={setBelow} />
      {status && <View style={s.notice}>
        <Text style={[s.flex, s.meta, textStyle('body-lg', lang === 'zh')]}>{status}</Text>
        {feed.status === 'error' && home?.feedAction && <Action label={labels.retry} onPress={() => change('retry', '')} />}
      </View>}
    </ScrollView>
  );
}

const s = StyleSheet.create({
  list: {paddingHorizontal: 16, paddingBottom: 16, gap: 12},
  row: {flexDirection: 'row', alignItems: 'center', gap: 8},
  card: {borderRadius: 20, backgroundColor: main.surface},
  body: {gap: 6, padding: 16},
  actions: {position: 'absolute', left: 0, right: 0, top: 0, flexDirection: 'row', paddingHorizontal: 16, paddingBottom: 16, gap: 8},
  action: {minHeight: 48, justifyContent: 'center', backgroundColor: content[100], borderRadius: 24, paddingHorizontal: 18},
  primary: {backgroundColor: main.foreground},
  notice: {flexDirection: 'row', gap: 8, alignItems: 'center', backgroundColor: surface[900], borderRadius: 20, padding: 16},
  flex: {flex: 1},
  value: {maxWidth: '40%'},
  ink: {color: main.foreground},
  white: {color: main.surface},
  meta: {color: content[700]},
  down: {opacity: 0.62},
});
