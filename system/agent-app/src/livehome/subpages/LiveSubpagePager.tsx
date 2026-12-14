/**
 * The live desktop with its subpages (./subpageModel.ts): one horizontal pager, the stock icon page among the
 * registered boards, opening on the icon page. LiveHomeRoot only uses it when the registry is not empty; with no
 * subpage the desktop renders alone, exactly as the stock one.
 *
 * The icon page is handed in as it is (the same `LiveHomeDesktop` element, same props): the pager never touches its
 * grid, menus, first-frame report or fallback. Every subpage renders inside its own `SubpageBoundary`: a page that
 * throws becomes a small card saying so, and the desktop and the other pages keep working. A failure here never
 * reaches LiveHomeRoot's own boundary, which would hand Home back to its native desktop.
 */
import React, {useCallback, useEffect, useRef, useState} from 'react';
import {ScrollView, StyleSheet, Text, View, useWindowDimensions, type NativeScrollEvent, type NativeSyntheticEvent} from 'react-native';
import type {Language} from '../../i18n';
import {tone, type} from '../liveHomeTheme';
import {pageAt, pageKey, type LiveSubpage, type PageOrder} from './subpageModel';

const fallbackCopy = {
  en: {failed: (title: string) => `${title} stopped working`, hint: 'The desktop is fine. Ask the agent to fix or remove this page.'},
  zh: {failed: (title: string) => `「${title}」出错了`, hint: '桌面不受影响。让 Agent 修好或移除这一页即可。'},
} as const;

export function LiveSubpagePager({order, desktop, topInset = 65, bottomInset = 150, language, initialIndex, onPageChange}: {
  order: PageOrder;
  /** The stock icon page, rendered as it is. */
  desktop: React.ReactNode;
  topInset?: number;
  bottomInset?: number;
  language: Language;
  /** The page it opens on (default: the icon page); the streaming board after a hot cut that brought it news. */
  initialIndex?: number;
  /** The page settled on, by its key (`desktop`, `subpage:<id>`), so the next hot cut can reopen it. */
  onPageChange?: (key: string) => void;
}) {
  const opening = initialIndex !== undefined && initialIndex >= 0 && initialIndex < order.pages.length ? initialIndex : order.desktopIndex;
  const {width: windowWidth} = useWindowDimensions();
  const [size, setSize] = useState<{width: number; height: number}>({width: windowWidth, height: 0});
  const [current, setCurrent] = useState(opening);
  const scroller = useRef<React.ComponentRef<typeof ScrollView>>(null);
  const placed = useRef(false);
  const width = size.width > 0 ? size.width : windowWidth;

  useEffect(() => {
    if (order.skipped.length > 0) console.warn('LiveSubpagePager: registry entries skipped', order.skipped);
  }, [order]);

  // Opens on the icon page (or `initialIndex`): the first layout scrolls there without animation (contentOffset alone
  // is not honoured by every Android ScrollView build).
  const onLayout = useCallback((event: {nativeEvent: {layout: {width: number; height: number}}}) => {
    const {width: w, height: h} = event.nativeEvent.layout;
    setSize(was => (was.width === w && was.height === h ? was : {width: w, height: h}));
    if (!placed.current && w > 0) {
      placed.current = true;
      scroller.current?.scrollTo({x: opening * w, y: 0, animated: false});
    }
  }, [opening]);

  const onSettled = useCallback((event: NativeSyntheticEvent<NativeScrollEvent>) => {
    const index = pageAt(event.nativeEvent.contentOffset.x, width, order.pages.length);
    setCurrent(index);
    const page = order.pages[index];
    if (page) onPageChange?.(pageKey(page));
  }, [width, order.pages, onPageChange]);

  return <ScrollView ref={scroller} testID="live-home-pager" horizontal pagingEnabled showsHorizontalScrollIndicator={false}
    style={styles.fill} contentOffset={{x: opening * width, y: 0}} onLayout={onLayout} onMomentumScrollEnd={onSettled}
    keyboardShouldPersistTaps="handled" overScrollMode="never">
    {order.pages.map((page, index) => <View key={pageKey(page)} style={{width, height: size.height || undefined}} collapsable={false}>
      {page.kind === 'desktop' ? desktop : <SubpageBoundary subpage={page.subpage} language={language}>
        <page.subpage.component width={width} height={size.height} topInset={topInset} bottomInset={bottomInset} language={language} active={index === current}/>
      </SubpageBoundary>}
    </View>)}
  </ScrollView>;
}

/** One subpage's own error boundary: a render error degrades that page to a card, nothing else. */
export class SubpageBoundary extends React.Component<{subpage: LiveSubpage; language: Language; children: React.ReactNode}, {failed: boolean}> {
  state = {failed: false};

  static getDerivedStateFromError() { return {failed: true}; }

  componentDidCatch(error: unknown) {
    console.warn(`LiveSubpagePager: subpage ${this.props.subpage.id} failed; only that page is replaced`, error);
  }

  render() {
    if (!this.state.failed) return this.props.children;
    const text = fallbackCopy[this.props.language] ?? fallbackCopy.en;
    return <View style={styles.center} accessibilityRole="alert">
      <View style={styles.card}>
        <Text style={styles.title}>{text.failed(this.props.subpage.title)}</Text>
        <Text style={styles.hint}>{text.hint}</Text>
      </View>
    </View>;
  }
}

const styles = StyleSheet.create({
  // See-through like the desktop root: Home's wallpaper stays behind every page.
  fill: {flex: 1, backgroundColor: 'transparent'},
  center: {flex: 1, alignItems: 'center', justifyContent: 'center', paddingHorizontal: 24},
  card: {alignSelf: 'stretch', borderRadius: 24, padding: 20, backgroundColor: tone.card},
  title: {...type.bodyLg, color: tone.textPrimary},
  hint: {...type.bodySm, marginTop: 6, color: tone.textSecondary},
});
