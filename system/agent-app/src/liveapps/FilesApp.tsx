/**
 * Live Files: a read-only browser over a few logical roots the host owns. The page never sees or
 * builds an absolute path; every move goes through ./filePolicy (no `..`, no absolute/`~`, no encoded
 * separators, no secrets) and the bridge re-checks. There is no open/delete/rename/share here.
 */
import React, {useCallback, useEffect, useState, type MutableRefObject} from 'react';
import {Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import {FILE_ROOTS, joinPath, parentPath, type FileRoot} from './filePolicy';
import type {LiveCopy} from './liveCopy';
import type {LiveTokens} from './liveTokens';
import type {FileEntry, SysAppsBridge} from './SysAppsBridge';

export function formatSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  const units = ['KB', 'MB', 'GB', 'TB'];
  let value = bytes / 1024, i = 0;
  while (value >= 1024 && i < units.length - 1) { value /= 1024; i++; }
  return `${value < 10 ? value.toFixed(1) : Math.round(value)} ${units[i]}`;
}

export default function FilesApp({t, text, bridge, backRef}: {t: LiveTokens; text: LiveCopy; bridge: SysAppsBridge; backRef: MutableRefObject<(() => boolean) | null>}) {
  const [root, setRoot] = useState<FileRoot>('workspace');
  const [path, setPath] = useState('');
  // A listing belongs to the (root, path) it was asked for; any other key means "still loading".
  const [listing, setListing] = useState<{key: string; entries: FileEntry[]; error: string | null} | null>(null);
  const [refused, setRefused] = useState<string | null>(null);
  const key = `${root}:${path}`;
  const entries = listing?.key === key ? listing.entries : null;
  const error = refused ?? (listing?.key === key ? listing.error : null);

  useEffect(() => {
    let live = true;
    bridge.listDir(root, path).then(result => {
      if (live) setListing(result.ok ? {key: `${root}:${path}`, entries: result.entries, error: null} : {key: `${root}:${path}`, entries: [], error: result.error});
    }).catch(() => { if (live) setListing({key: `${root}:${path}`, entries: [], error: 'NATIVE_ERROR'}); });
    return () => { live = false; };
  }, [bridge, root, path]);

  const up = useCallback(() => {
    if (!path) return false;
    setRefused(null);
    setPath(parentPath(path));
    return true;
  }, [path]);
  useEffect(() => {
    backRef.current = up;
    return () => { backRef.current = null; };
  }, [backRef, up]);

  const open = (entry: FileEntry) => {
    if (entry.kind !== 'dir') return;
    const next = joinPath(path, entry.name);
    if (next.ok) { setRefused(null); setPath(next.path); } else setRefused(next.error);
  };

  return <View style={styles.root}>
    <ScrollView horizontal showsHorizontalScrollIndicator={false} style={styles.roots} contentContainerStyle={styles.rootsContent}>
      {FILE_ROOTS.map(r => <Pressable key={r} accessibilityRole="tab" accessibilityState={{selected: r === root}}
        onPress={() => { setRefused(null); setRoot(r); setPath(''); }}
        style={[styles.chip, {borderColor: r === root ? t.ink : t.hairline, backgroundColor: r === root ? t.ink : 'transparent', borderRadius: t.radius}]}>
        <Text style={[styles.chipText, {color: r === root ? t.page : t.ink}]}>{text[`root_${r}`]}</Text>
      </Pressable>)}
    </ScrollView>

    <View style={[styles.crumbs, {borderColor: t.hairline}]}>
      {path ? <Pressable accessibilityRole="button" accessibilityLabel={text.up} onPress={up} hitSlop={8}>
        <Text style={[styles.upText, {color: t.accent}]}>‹ {text.up}</Text>
      </Pressable> : null}
      <Text style={[styles.crumb, {color: t.secondary}]} numberOfLines={1}>{text[`root_${root}`]}{path ? ` / ${path.split('/').join(' / ')}` : ''}</Text>
      <Text style={[styles.badge, {color: t.secondary, borderColor: t.hairline}]}>{text.readOnly}</Text>
    </View>

    {!bridge.native ? <Text style={[styles.note, {color: t.secondary}]}>{text.mockNote}</Text> : null}
    {error ? <Text style={[styles.note, {color: t.danger}]}>{text.listFailed} · {error}</Text> : null}

    <ScrollView style={styles.list}>
      {entries && entries.length === 0 && !error ? <Text style={[styles.empty, {color: t.secondary}]}>{text.emptyDir}</Text> : null}
      {(entries ?? []).map(entry => <Pressable key={entry.name} disabled={entry.kind !== 'dir'} onPress={() => open(entry)}
        accessibilityRole={entry.kind === 'dir' ? 'button' : 'text'} accessibilityLabel={entry.name}
        style={({pressed}) => [styles.row, {borderColor: t.hairline}, pressed && styles.pressed]}>
        <Text style={[styles.glyph, {color: entry.kind === 'dir' ? t.ink : t.secondary}]}>{entry.kind === 'dir' ? '▸' : '·'}</Text>
        <Text style={[styles.name, {color: t.ink}]} numberOfLines={1}>{entry.name}</Text>
        {entry.kind === 'file' ? <Text style={[styles.size, {color: t.secondary}]}>{formatSize(entry.size)}</Text> : null}
      </Pressable>)}
    </ScrollView>
  </View>;
}

const styles = StyleSheet.create({
  root: {flex: 1},
  roots: {flexGrow: 0},
  rootsContent: {gap: 8},
  chip: {borderWidth: 1, paddingHorizontal: 12, paddingVertical: 6},
  chipText: {fontSize: 14, fontWeight: '600'},
  crumbs: {flexDirection: 'row', alignItems: 'center', gap: 10, paddingVertical: 12, borderBottomWidth: StyleSheet.hairlineWidth},
  upText: {fontSize: 14, fontWeight: '600'},
  crumb: {flex: 1, fontSize: 14},
  badge: {fontSize: 11, borderWidth: StyleSheet.hairlineWidth, paddingHorizontal: 6, paddingVertical: 2},
  note: {fontSize: 12, marginTop: 8},
  list: {flex: 1},
  empty: {textAlign: 'center', marginTop: 32},
  row: {flexDirection: 'row', alignItems: 'center', paddingVertical: 14, borderBottomWidth: StyleSheet.hairlineWidth},
  glyph: {width: 20, fontSize: 16},
  name: {flex: 1, fontSize: 16},
  size: {fontSize: 13, fontVariant: ['tabular-nums']},
  pressed: {opacity: 0.6},
});
