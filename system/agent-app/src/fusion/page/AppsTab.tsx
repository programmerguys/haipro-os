// SPDX-License-Identifier: Apache-2.0
/**
 * The Apps tab (board `.grid2` / `.appc`, contract §3.6): what the user had Taku make, two cards a row, and a last
 * tile that hands them back to the chat to make another. The cards are the Assistant's Panel directory
 * (src/panels): this tab neither stores nor invents one, and opening a card takes the Panel's own open path. No
 * feed, no suggestions, no "recommended" slot.
 */
import React, {useCallback, useMemo, useState} from 'react';
import {ScrollView, StyleSheet, View} from 'react-native';
import {fill, type FusionText} from '../../i18n/fusion';
import {openPanel} from '../../panels/client';
import {usePanelCatalog} from '../../panels/usePanelCatalog';
import {savedWhen} from '../saved';
import {fusionTokens, type FusionColorName} from '../tokens';
import type {PageIconName} from './pageIcons';
import {APP_MAKE_GAP, APP_TITLE_TOP, BODY_TOP, HEAD_PADDING, appTone, boxShadow} from './pageLayout';
import {FText, PageIcon, PressScale, usePageTheme} from './pageTheme';

const spec = fusionTokens.size.apps;
const page = fusionTokens.size.page;

export interface AppCard {id: string; title: string; sub: string; icon: PageIconName; tone: FusionColorName}

export function PageHead({title, sub}: {title: string; sub: string}) {
  const {color} = usePageTheme();
  return <View style={styles.head}>
    <FText type="pageTitle" color={color.text} accessibilityRole="header" numberOfLines={1}>{title}</FText>
    <FText type="pageSub" color={color.text3} numberOfLines={1} style={styles.headSub}>{sub}</FText>
  </View>;
}

function Card({app, onOpen}: {app: AppCard; onOpen: (id: string) => void}) {
  const {color} = usePageTheme();
  return <View style={styles.cell}>
    <PressScale testID={`fusion-app-${app.id}`} onPress={() => onOpen(app.id)} outerStyle={styles.grow} accessibilityRole="button"
      accessibilityLabel={app.sub ? `${app.title}, ${app.sub}` : app.title} style={[styles.card, {backgroundColor: color[app.tone]}]}>
      <View style={[styles.tray, {backgroundColor: color.appIconTray}]}><PageIcon name={app.icon} size={22} color={color.text}/></View>
      <FText type="sheetTitle" color={color.text} numberOfLines={1} style={styles.title}>{app.title}</FText>
      {!!app.sub && <FText type="setSub" color={color.text2} numberOfLines={1}>{app.sub}</FText>}
    </PressScale>
  </View>;
}

export function AppsTabView({apps, notice, text, bottom, onOpen, onMake}: {
  apps: readonly AppCard[];
  /** One quiet line when the directory could not be read or a card did not open. */
  notice: string;
  text: FusionText;
  bottom: number;
  onOpen: (id: string) => void;
  onMake: () => void;
}) {
  const {color} = usePageTheme();
  const make = <View key="make" style={styles.cell}>
    <PressScale testID="fusion-app-make" onPress={onMake} outerStyle={styles.grow} accessibilityRole="button" accessibilityLabel={text.appsMake}
      style={[styles.card, styles.make, {boxShadow: boxShadow([], {width: spec.makeBorder, color: color.line2})}]}>
      <PageIcon name="plus" size={20} color={color.text2}/>
      <FText type="runState" color={color.text2} numberOfLines={1}>{text.appsMake}</FText>
    </PressScale>
  </View>;
  const cells = [...apps.map(app => <Card key={app.id} app={app} onOpen={onOpen}/>), make];
  const rows: React.ReactNode[][] = [];
  for (let index = 0; index < cells.length; index += spec.columns) rows.push(cells.slice(index, index + spec.columns));
  return <ScrollView testID="fusion-apps" style={styles.fill} contentContainerStyle={[styles.content, {paddingBottom: bottom}]} showsVerticalScrollIndicator={false}>
    <PageHead title={text.appsTitle} sub={text.appsSub}/>
    {!!notice && <FText type="setSub" color={color.text3} style={styles.notice}>{notice}</FText>}
    <View style={styles.grid}>
      {rows.map((row, index) => <View key={index} style={styles.gridRow}>
        {row}
        {row.length < spec.columns && <View style={styles.cell}/>}
      </View>)}
    </View>
  </ScrollView>;
}

/** The tab bound to the Panel directory. Mounted only while it shows, so it listens to the directory only then. */
export function AppsTab({text, language, bottom, onMake}: {text: FusionText; language: 'en' | 'zh'; bottom: number; onMake: () => void}) {
  const catalog = usePanelCatalog(true);
  // The directory revision an open failed at: a newer directory clears the line by itself.
  const [failedAt, setFailedAt] = useState<number | null>(null);
  const failed = failedAt === catalog.listRevision;
  const [now] = useState(() => Date.now());
  const apps = useMemo<AppCard[]>(() => [...catalog.items].sort((a, b) => a.position - b.position).map((panel, index) => ({
    id: panel.panelId, title: panel.title.trim() || text.appsTitle,
    sub: panel.updatedAt > 0 ? fill(text.appUpdated, {when: savedWhen(now, panel.updatedAt, language)}) : '',
    icon: 'app', tone: appTone(index),
  })), [catalog.items, text, language, now]);
  const revision = catalog.listRevision;
  const open = useCallback((id: string) => {
    setFailedAt(null);
    openPanel(id).catch(() => setFailedAt(revision));
  }, [revision]);
  // An Assistant without Panels, or one that cannot be reached, is an empty directory here: the make tile still works.
  const notice = failed ? text.appOpenFailed : catalog.error && !catalog.loading && catalog.items.length === 0 && catalog.error !== 'NATIVE_UNAVAILABLE' ? text.appsUnreadable : '';
  return <AppsTabView apps={apps} notice={notice} text={text} bottom={bottom} onOpen={open} onMake={onMake}/>;
}

const styles = StyleSheet.create({
  fill: {flex: 1},
  content: {paddingHorizontal: page.sideInset, paddingTop: BODY_TOP},
  head: {flexDirection: 'row', alignItems: 'baseline', justifyContent: 'space-between', gap: 12,
    paddingTop: HEAD_PADDING.top, paddingHorizontal: HEAD_PADDING.side, paddingBottom: HEAD_PADDING.bottom},
  headSub: {flexShrink: 1},
  notice: {paddingHorizontal: HEAD_PADDING.side, paddingBottom: 12},
  grid: {gap: spec.gap},
  gridRow: {flexDirection: 'row', gap: spec.gap},
  cell: {flex: 1, minWidth: 0},
  grow: {flexGrow: 1},
  card: {flexGrow: 1, borderRadius: spec.cardRadius, padding: spec.cardPadding, minHeight: spec.cardMinHeight},
  tray: {width: spec.trayIcon, height: spec.trayIcon, borderRadius: spec.trayRadius, alignItems: 'center', justifyContent: 'center'},
  title: {marginTop: 'auto', paddingTop: APP_TITLE_TOP},
  make: {flexDirection: 'row', alignItems: 'center', justifyContent: 'center', gap: APP_MAKE_GAP},
});
