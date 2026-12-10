// SPDX-License-Identifier: Apache-2.0
/**
 * The Saved tab (board `.srch` / `.nb`, contract §3.6): what the user kept from the text menu and the share sheet,
 * with Notebook's screenshots in the same list, newest first, searchable. A row opens in place: a text or a link
 * shows its whole text (read then, once) and a link can be followed. A file, an image or a Notebook entry cannot be
 * handed to the app that owns it yet (the broker has no action for that), so its row says where the original is
 * instead of pretending to open it. The tab only pulls: a page when it opens, more at the end of the list, a new
 * search 300 ms after typing stops (src/fusion/saved.ts).
 */
import React, {useCallback, useEffect, useRef, useState} from 'react';
import {FlatList, Linking, StyleSheet, TextInput, View} from 'react-native';
import {AgentGatewayError} from '../../native/agent';
import {fill, type FusionText} from '../../i18n/fusion';
import {containsChinese} from '../../theme';
import {fusionCall} from '../actions';
import {fusionGroupAbsent} from '../rules';
import {createSavedList, hasFullText, isFresh, parseSavedText, savedIcon, savedKey, savedMeta, type SavedItem, type SavedListState} from '../saved';
import {fusionTokens} from '../tokens';
import {PageHead} from './AppsTab';
import {BODY_TOP, SAVED_META_TOP, SAVED_ROW_GAP, SAVED_SEARCH_GAP, boxShadow, typeStyle} from './pageLayout';
import {FText, PageButton, PageIcon, PressScale, usePageTheme} from './pageTheme';

const spec = fusionTokens.size.saved;
const page = fusionTokens.size.page;
type Language = 'en' | 'zh';

function SearchBox({value, placeholder, clearLabel, onChange}: {value: string; placeholder: string; clearLabel: string; onChange: (value: string) => void}) {
  const {name, color} = usePageTheme();
  const font = typeStyle('savedTitle', containsChinese(value) ? 'cjk' : 'latin');
  return <View style={[styles.search, {backgroundColor: color.card, boxShadow: boxShadow(fusionTokens.shadow[name].card)}]}>
    <PageIcon name="search" size={18} color={color.text3}/>
    <View style={styles.inputBox}>
      {/* The placeholder is the page's own text, so its Latin and Chinese each take their face like every other line. */}
      {value === '' && <View pointerEvents="none" style={[StyleSheet.absoluteFill, styles.placeholder]}>
        <FText type="savedTitle" color={color.text3} numberOfLines={1}>{placeholder}</FText>
      </View>}
      <TextInput testID="fusion-saved-search" value={value} onChangeText={onChange} accessibilityLabel={placeholder} returnKeyType="search"
        autoCapitalize="none" autoCorrect={false} maxLength={120} selectionColor={color.brand} cursorColor={color.brand} underlineColorAndroid="transparent"
        style={[styles.input, {color: color.text, fontFamily: font.fontFamily, fontSize: font.fontSize}]}/>
    </View>
    {value !== '' && <PressScale testID="fusion-saved-clear" onPress={() => onChange('')} hitSlop={12} accessibilityRole="button" accessibilityLabel={clearLabel}>
      <PageIcon name="close" size={16} color={color.text3}/>
    </PressScale>}
  </View>;
}

/** What a row has learned since it was opened: its whole text, or that it could not be read. */
export type SavedBody = {text: string} | {failed: true};

function Row({item, fresh, open, body, linkFailed, meta, text, onPress, onLink}: {
  item: SavedItem; fresh: boolean; open: boolean; body: SavedBody | undefined; linkFailed: boolean; meta: string; text: FusionText;
  onPress: (item: SavedItem) => void; onLink: (item: SavedItem) => void;
}) {
  const {name, color} = usePageTheme();
  const shadow = boxShadow(fusionTokens.shadow[name].card, fresh ? {width: spec.freshBorder, color: color.text} : undefined);
  // Opened: the whole text once it has arrived, else what the list already had.
  const whole = body && 'text' in body ? body.text : item.kind === 'text' || item.kind === 'link' ? item.preview : '';
  const shown = open && item.kind === 'text' ? whole || item.title : item.title;
  return <PressScale testID={`fusion-saved-${item.kind}-${item.id}`} onPress={() => onPress(item)} outerStyle={styles.rowOuter} accessibilityRole="button"
    accessibilityLabel={`${item.title}, ${meta}`} accessibilityState={{expanded: open}} style={[styles.row, {backgroundColor: color.card, boxShadow: shadow}]}>
    <View style={[styles.tray, {backgroundColor: color.page}]}><PageIcon name={savedIcon(item)} size={18} color={color.text2}/></View>
    <View style={styles.rowText}>
      <FText type="savedTitle" color={color.text} numberOfLines={open ? undefined : fusionTokens.type.savedTitle.maxLines}>{shown}</FText>
      {open && item.kind !== 'text' && !!(whole || item.preview) && <FText type="savedMeta" color={color.text2} style={styles.meta}>{whole || item.preview}</FText>}
      {open && !!item.note && <FText type="savedMeta" color={color.text2} style={styles.meta}>{item.note}</FText>}
      {open && !!item.url && <FText type="savedMeta" color={color.text2} style={styles.meta}>{item.url}</FText>}
      {open && item.cut && <FText type="savedMeta" color={color.text3} style={styles.meta}>{text.savedCut}</FText>}
      {open && body && 'failed' in body && <FText type="savedMeta" color={color.text3} style={styles.meta}>{text.savedTextFailed}</FText>}
      {open && item.kind === 'notebook' && <FText type="savedMeta" color={color.text3} style={styles.meta}>{text.savedInNotebook}</FText>}
      {open && (item.kind === 'file' || item.kind === 'image' || item.kind === 'screen') && <FText type="savedMeta" color={color.text3} style={styles.meta}>{text.savedNoOpen}</FText>}
      {linkFailed && <FText type="savedMeta" color={color.error} style={styles.meta}>{text.savedLinkFailed}</FText>}
      <FText type="savedMeta" color={color.text3} numberOfLines={1} style={styles.meta}>{meta}</FText>
      {open && !!item.url && <View style={styles.rowAction}>
        <PageButton testID={`fusion-saved-open-${item.id}`} kind="quiet" label={text.savedOpenLink} onPress={() => onLink(item)}/>
      </View>}
    </View>
  </PressScale>;
}

export function SavedTabView({state, search, language, text, bottom, opened, bodies, failedLink, onSearch, onPress, onLink, onEnd, onRetry}: {
  state: SavedListState;
  /** The text in the search box (the rows may still belong to the search before it). */
  search: string;
  language: Language;
  text: FusionText;
  bottom: number;
  opened: ReadonlySet<string>;
  bodies: Readonly<Record<string, SavedBody>>;
  failedLink: string | null;
  onSearch: (value: string) => void;
  onPress: (item: SavedItem) => void;
  onLink: (item: SavedItem) => void;
  onEnd: () => void;
  onRetry: () => void;
}) {
  const {color} = usePageTheme();
  const now = state.at;
  const settled = state.loaded && state.phase !== 'loading';
  const note = state.failed && state.items.length === 0 ? text.savedFailed
    : !settled || state.items.length > 0 ? ''
      : state.absent ? text.savedAbsent : state.query ? fill(text.savedNoMatch, {query: state.query}) : text.savedEmpty;
  const head = <View>
    <PageHead title={text.savedTitle} sub={text.savedSub}/>
    <SearchBox value={search} placeholder={text.savedSearch} clearLabel={text.savedClear} onChange={onSearch}/>
    {!!note && (state.failed
      ? <PressScale testID="fusion-saved-retry" onPress={onRetry} accessibilityRole="button" accessibilityLabel={note} style={styles.note}>
        <FText type="savedMeta" color={color.text3}>{note}</FText>
      </PressScale>
      : <View style={styles.note}><FText type="savedMeta" color={color.text3}>{note}</FText></View>)}
  </View>;
  // Notebook did not answer: the list is right as far as it goes, and says what is missing from it.
  const foot = settled && state.notebookMissing ? <View style={styles.note}><FText type="savedMeta" color={color.text3}>{text.savedNotebookMissing}</FText></View> : undefined;
  return <FlatList testID="fusion-saved" style={styles.fill} data={state.items} keyExtractor={savedKey} ListHeaderComponent={head} ListFooterComponent={foot}
    contentContainerStyle={[styles.content, {paddingBottom: bottom}]} showsVerticalScrollIndicator={false} keyboardShouldPersistTaps="handled"
    keyboardDismissMode="on-drag" onEndReached={onEnd} onEndReachedThreshold={0.4} initialNumToRender={10} windowSize={7}
    renderItem={({item, index}) => <Row item={item} fresh={!state.query && isFresh(item, index, now)} open={opened.has(savedKey(item))}
      body={bodies[savedKey(item)]} linkFailed={failedLink === savedKey(item)} meta={savedMeta(item, now, language, text)} text={text} onPress={onPress} onLink={onLink}/>}/>;
}

const codeOf = (error: unknown): string => error instanceof AgentGatewayError ? error.code : '';

/**
 * The tab bound to the broker. Mounted only while it shows: leaving it drops its timer and any answer still out.
 * [refreshKey] changes when the snapshot says the store changed (something was just saved): the list reads again.
 */
export function SavedTab({text, language, bottom, refreshKey}: {text: FusionText; language: Language; bottom: number; refreshKey: string}) {
  const [state, setState] = useState<SavedListState | null>(null);
  const [search, setSearch] = useState('');
  const [opened, setOpened] = useState<ReadonlySet<string>>(() => new Set());
  const [bodies, setBodies] = useState<Readonly<Record<string, SavedBody>>>({});
  const [failedLink, setFailedLink] = useState<string | null>(null);
  const [list] = useState(() => createSavedList({
    fetch: args => fusionCall('saved/list', args),
    absent: error => fusionGroupAbsent(codeOf(error)),
    onChange: next => setState(next),
  }));
  const alive = useRef(true);
  useEffect(() => {
    alive.current = true;
    return () => { alive.current = false; list.dispose(); };
  }, [list]);
  useEffect(() => { list.refresh(); }, [list, refreshKey]);
  const onSearch = useCallback((value: string) => { setSearch(value); list.setQuery(value); }, [list]);
  const onPress = useCallback((item: SavedItem) => {
    const key = savedKey(item);
    setFailedLink(null);
    const opening = !opened.has(key);
    setOpened(current => { const next = new Set(current); if (next.has(key)) next.delete(key); else next.add(key); return next; });
    // The list carries the first 200 characters; the rest is read once, when the row is first opened.
    if (!opening || !hasFullText(item) || bodies[key]) return;
    fusionCall('saved/get', {id: item.id}).then(answer => {
      const whole = parseSavedText(answer);
      if (alive.current) setBodies(current => ({...current, [key]: whole ? {text: whole} : {failed: true}}));
    }).catch(() => { if (alive.current) setBodies(current => ({...current, [key]: {failed: true}})); });
  }, [opened, bodies]);
  const onLink = useCallback((item: SavedItem) => {
    Linking.openURL(item.url).catch(() => { if (alive.current) setFailedLink(savedKey(item)); });
  }, []);
  return <SavedTabView state={state ?? list.get()} search={search} language={language} text={text} bottom={bottom} opened={opened} bodies={bodies}
    failedLink={failedLink} onSearch={onSearch} onPress={onPress} onLink={onLink} onEnd={list.loadMore} onRetry={list.refresh}/>;
}

const styles = StyleSheet.create({
  fill: {flex: 1},
  content: {paddingHorizontal: page.sideInset, paddingTop: BODY_TOP},
  search: {flexDirection: 'row', alignItems: 'center', gap: 10, height: spec.searchHeight, borderRadius: spec.searchRadius, paddingHorizontal: 16,
    marginBottom: SAVED_SEARCH_GAP},
  inputBox: {flex: 1, minWidth: 0, height: spec.searchHeight},
  placeholder: {justifyContent: 'center'},
  input: {flex: 1, minWidth: 0, padding: 0, includeFontPadding: false},
  note: {paddingHorizontal: 4, paddingTop: 6, paddingBottom: 12},
  rowOuter: {marginBottom: SAVED_ROW_GAP},
  row: {flexDirection: 'row', gap: spec.itemGap, borderRadius: spec.itemRadius, paddingVertical: spec.itemPaddingY, paddingHorizontal: spec.itemPaddingX},
  tray: {width: spec.tray, height: spec.tray, borderRadius: spec.trayRadius, alignItems: 'center', justifyContent: 'center', flexShrink: 0},
  rowText: {flex: 1, minWidth: 0},
  meta: {marginTop: SAVED_META_TOP},
  rowAction: {flexDirection: 'row', marginTop: 10},
});
