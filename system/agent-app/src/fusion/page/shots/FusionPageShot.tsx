// SPDX-License-Identifier: Apache-2.0
/**
 * The -1 page on the web, for the visual audit (QA ②): the real FusionPageView and tab views, fed the board's
 * content (fixtures.ts) in a 412 × 917 dp frame, so a screenshot lines up with docs/fusion/board/frames. Nothing
 * routes here in the app; to open it, add a one-line route locally (docs/fusion/status/FM-5.md says how):
 *
 *   /fm5?frame=d1|d2|d3|d4|e4|none|one|eight|failed|busy|today|absent&theme=light|dark&lang=zh|en
 *
 * The chat itself is not drawn: it is the app's AgentChatScreen, which needs the phone.
 */
import React, {useEffect, useMemo, useState} from 'react';
import {ActivityIndicator, StyleSheet, View} from 'react-native';
import {fusionTextFor} from '../../../i18n/fusion';
import {useTakuFonts} from '../../../theme/useTakuFonts';
import type {FusionSnapshot} from '../../feed';
import {reducePage, type FusionTab, type PageState} from '../../pageState';
import {RULES_LOADING, reduceRules, type RulesState} from '../../rules';
import {NO_ANSWERS, answerBegan, runRows} from '../../runStrip';
import type {SavedListState} from '../../saved';
import {fusionTokens, type FusionTheme} from '../../tokens';
import {AppsTabView} from '../AppsTab';
import {FusionPageView} from '../FusionPage';
import {SavedTabView} from '../SavedTab';
import {SettingsTabView} from '../SettingsTab';
import {pageTop} from '../pageLayout';
import {PageThemeProvider} from '../pageTheme';
import {
  SHOT_APPS, SHOT_NOW, SHOT_RULES, SHOT_RULES_BARE, SHOT_RULES_TODAY, SHOT_SAVED, SNAPSHOT_EIGHT, SNAPSHOT_FAILED, SNAPSHOT_FIVE, SNAPSHOT_NONE, SNAPSHOT_ONE, SNAPSHOT_TWO,
} from './fixtures';

/** The board's frame and its 60 dp status bar. */
export const SHOT_FRAME = {width: 412, height: 917, statusBar: 60} as const;

type Shot = {tab: FusionTab; open: boolean; snapshot: FusionSnapshot; variant?: 'busy' | 'today' | 'bare' | 'absent' | 'empty'};
const SHOTS: Record<string, Shot> = {
  d1: {tab: 'chat', open: false, snapshot: SNAPSHOT_TWO},
  d2: {tab: 'apps', open: false, snapshot: SNAPSHOT_TWO},
  d3: {tab: 'saved', open: false, snapshot: SNAPSHOT_TWO},
  d4: {tab: 'settings', open: false, snapshot: SNAPSHOT_TWO},
  e4: {tab: 'chat', open: true, snapshot: SNAPSHOT_FIVE},
  none: {tab: 'settings', open: false, snapshot: SNAPSHOT_NONE},
  one: {tab: 'apps', open: false, snapshot: SNAPSHOT_ONE, variant: 'empty'},
  eight: {tab: 'saved', open: true, snapshot: SNAPSHOT_EIGHT, variant: 'empty'},
  failed: {tab: 'chat', open: false, snapshot: SNAPSHOT_FAILED},
  busy: {tab: 'chat', open: false, snapshot: SNAPSHOT_TWO, variant: 'busy'},
  today: {tab: 'settings', open: false, snapshot: SNAPSHOT_TWO, variant: 'today'},
  bare: {tab: 'settings', open: false, snapshot: SNAPSHOT_NONE, variant: 'bare'},
  absent: {tab: 'settings', open: false, snapshot: SNAPSHOT_NONE, variant: 'absent'},
};

const param = (name: string): string | null => typeof window === 'undefined' ? null : new URLSearchParams(window.location.search).get(name);

const FAMILIES = ['TakuBody', 'TakuBodyMedium', 'TakuDisplay', 'TakuChinese', 'TakuChineseMedium'];

/**
 * A browser fetches a face only when some glyph needs it, and until then measures a line by a fallback's metrics.
 * A line of Chinese is measured in the token's Latin face (pageTheme.lineFamily), which that line never draws, so the
 * shot asks for every face first; on the phone the fonts are in the APK and there is nothing to wait for.
 */
function useEveryFace(ready: boolean): boolean {
  const [loaded, setLoaded] = useState(false);
  useEffect(() => {
    if (!ready || typeof document === 'undefined' || !document.fonts) return;
    let current = true;
    void Promise.all(FAMILIES.map(family => document.fonts.load(`16px ${family}`).catch(() => null))).then(() => { if (current) setLoaded(true); });
    return () => { current = false; };
  }, [ready]);
  return loaded;
}

export default function FusionPageShot() {
  const [fonts] = useTakuFonts();
  const faces = useEveryFace(fonts);
  const shot = SHOTS[param('frame') ?? 'd1'] ?? SHOTS.d1;
  const theme: FusionTheme = param('theme') === 'dark' ? 'dark' : 'light';
  const language = param('lang') === 'en' ? 'en' : 'zh';
  const text = fusionTextFor(language);
  const [state, setState] = useState<PageState>({tab: shot.tab, stripOpen: shot.open});
  const [rules, setRules] = useState<RulesState>(() => shot.variant === 'absent' ? {...RULES_LOADING, status: 'absent'}
    : reduceRules(RULES_LOADING, {type: 'loaded', model: shot.variant === 'today' ? SHOT_RULES_TODAY : shot.variant === 'bare' ? SHOT_RULES_BARE : SHOT_RULES}));
  const [search, setSearch] = useState('');
  const [opened, setOpened] = useState<ReadonlySet<string>>(() => new Set());
  const rows = useMemo(() => runRows(shot.snapshot, SHOT_NOW), [shot.snapshot]);
  const marks = shot.variant === 'busy' ? answerBegan(NO_ANSWERS, 'dlg-148', 'q-19', SHOT_NOW) : NO_ANSWERS;
  const savedState: SavedListState = {query: '', items: shot.variant === 'empty' ? [] : SHOT_SAVED, phase: 'idle', nextOffset: null, failed: false,
    absent: false, loaded: true, notebookMissing: false, at: SHOT_NOW};
  if (!fonts || !faces) return <View style={styles.loading}><ActivityIndicator/></View>;
  const bottom = 48;
  const body = state.tab === 'apps' ? <AppsTabView apps={shot.variant === 'empty' ? [] : SHOT_APPS} notice="" text={text} bottom={bottom} onOpen={() => {}} onMake={() => setState(s => reducePage(s, {type: 'tab', tab: 'chat'}))}/>
    : state.tab === 'saved' ? <SavedTabView state={savedState} search={search} language={language} text={text} bottom={bottom} opened={opened} bodies={{}}
      failedLink={null} onSearch={setSearch} onLink={() => {}} onEnd={() => {}} onRetry={() => {}}
      onPress={item => setOpened(current => { const next = new Set(current); const key = `${item.kind}/${item.id}`; if (next.has(key)) next.delete(key); else next.add(key); return next; })}/>
      : state.tab === 'settings' ? <SettingsTabView state={rules} text={text} bottom={bottom} onTellTaku={() => {}}
        onChange={change => setRules(current => reduceRules(reduceRules(current, {type: 'change', change}), {type: 'saved', model: null}))}/> : null;
  return <View style={[styles.stage, {backgroundColor: fusionTokens.color[theme].canvas}]}>
    <View testID="fusion-shot" style={styles.frame}>
      <PageThemeProvider theme={theme}>
        <FusionPageView state={state} rows={rows} marks={marks} now={SHOT_NOW} top={pageTop(SHOT_FRAME.statusBar)} text={text} language={language}
          chat={null} body={body} underChat={fusionTokens.color[theme].page}
          onTab={tab => setState(s => reducePage(s, {type: 'tab', tab}))} onToggleStrip={() => setState(s => reducePage(s, {type: 'strip'}))}
          onAnswer={() => {}} onView={() => {}} onMore={() => {}}/>
      </PageThemeProvider>
    </View>
  </View>;
}

const styles = StyleSheet.create({
  stage: {flex: 1, alignItems: 'flex-start'},
  frame: {width: SHOT_FRAME.width, height: SHOT_FRAME.height, overflow: 'hidden'},
  loading: {flex: 1, alignItems: 'center', justifyContent: 'center'},
});
