/**
 * HaiPro Mini Apps (`taku-agent://mini-apps`): the single-file tools the Agent published to the mini-app
 * library, newest first. Tapping one reads its current HTML and opens it in the native sandbox, where its
 * only capability is its own `haipro.storage`. Publishing, rollback and archive happen through the Agent
 * (`miniapps/*` on open access); this page only lists and opens.
 */
import React, {useCallback, useRef, useState} from 'react';
import {ActivityIndicator, FlatList, Pressable, StyleSheet, Text, View} from 'react-native';
import {useFocusEffect, useRouter} from 'expo-router';
import {SafeAreaView} from 'react-native-safe-area-context';
import {AgentGatewayError, openMiniApp} from '../native/agent';
import {colors, layout, typography} from '../theme';
import {listMiniApps, readMiniApp, wrapMiniAppHtml, type MiniAppSummary} from './miniApps';

/** User-facing text for the gateway and library codes this page can meet. */
export function miniAppErrorText(error: unknown): string {
  const code = error instanceof AgentGatewayError ? error.code : String((error as {code?: unknown; message?: unknown})?.code ?? (error as Error)?.message ?? '');
  switch (code) {
    case 'USER_LOCKED': return 'Unlock the phone to open mini apps.';
    case 'USER_UNAVAILABLE': return 'Mini apps are unavailable for this Android user.';
    case 'MINIAPP_NOT_FOUND': return 'This mini app no longer exists. Refresh the list.';
    case 'MINIAPPS_UNAVAILABLE': case 'HAIPRO_UNAVAILABLE': return 'The mini-app library is not available on this system.';
    case 'UNKNOWN_METHOD': case 'UNSUPPORTED_ACTION': return 'This Assistant cannot show mini apps. Update it to continue.';
    default: return 'Could not load mini apps. Try again.';
  }
}

const updated = (at: number) => at > 0 ? new Date(at).toLocaleDateString(undefined, {month: 'short', day: 'numeric'}) : '';

export function MiniAppsScreen() {
  const router = useRouter();
  const [apps, setApps] = useState<MiniAppSummary[] | null>(null);
  const [error, setError] = useState('');
  const [opening, setOpening] = useState<string | null>(null);
  const generation = useRef(0);

  const refresh = useCallback(async () => {
    const current = ++generation.current;
    try {
      const value = await listMiniApps();
      if (current === generation.current) { setApps(value); setError(''); }
    } catch (problem) {
      if (current === generation.current) setError(miniAppErrorText(problem));
    }
  }, []);

  useFocusEffect(useCallback(() => {
    void refresh();
    return () => { generation.current++; };
  }, [refresh]));

  const open = async (app: MiniAppSummary) => {
    if (opening) return;
    setOpening(app.slug);
    setError('');
    try {
      const document = await readMiniApp(app.slug);
      await openMiniApp(app.slug, document.app.title, wrapMiniAppHtml(document.html));
    } catch (problem) {
      setError(miniAppErrorText(problem));
    } finally {
      setOpening(null);
    }
  };

  return <SafeAreaView style={styles.screen}>
    <View style={styles.header}>
      <Pressable accessibilityRole="button" accessibilityLabel="Back" onPress={() => router.canGoBack() ? router.back() : router.replace('/')} style={styles.back}>
        <Text style={styles.secondary}>Back</Text>
      </Pressable>
      <Text accessibilityRole="header" style={styles.title}>Mini Apps</Text>
      <View style={styles.back}/>
    </View>
    {error ? <View accessibilityLiveRegion="polite" style={styles.problem}>
      <Text style={styles.error}>{error}</Text>
      <Pressable accessibilityRole="button" onPress={() => { void refresh(); }} style={styles.button}>
        <Text style={styles.label}>Retry</Text>
      </Pressable>
    </View> : null}
    {apps === null && !error ? <ActivityIndicator style={styles.loading} color={colors.brand} accessibilityLabel="Loading mini apps"/> : null}
    {apps !== null ? <FlatList data={apps} keyExtractor={app => app.slug} contentContainerStyle={styles.list}
      ListEmptyComponent={<View style={styles.card}>
        <Text style={styles.label}>No mini apps yet</Text>
        <Text style={styles.secondary}>Ask Taku to build one, for example a focus timer or a habit log. It appears here once published.</Text>
      </View>}
      renderItem={({item}) => <Pressable testID={`mini-app-${item.slug}`} accessibilityRole="button" accessibilityLabel={`Open ${item.title}`}
        disabled={!!opening} onPress={() => { void open(item); }} style={({pressed}) => [styles.card, pressed && styles.pressed]}>
        <View style={styles.row}>
          <Text numberOfLines={1} style={[styles.label, styles.grow]}>{item.title}</Text>
          {opening === item.slug ? <ActivityIndicator color={colors.brand}/> : <Text style={styles.meta}>v{item.version}</Text>}
        </View>
        {item.subtitle ? <Text numberOfLines={2} style={styles.secondary}>{item.subtitle}</Text> : null}
        <Text style={styles.meta}>{item.slug}{item.updatedAt ? ` · ${updated(item.updatedAt)}` : ''}</Text>
      </Pressable>}/> : null}
  </SafeAreaView>;
}

const styles = StyleSheet.create({
  screen: {flex: 1, backgroundColor: colors.page},
  header: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', paddingHorizontal: layout.gutter},
  back: {minHeight: layout.touch, minWidth: 64, justifyContent: 'center'},
  title: {...typography('context')},
  list: {padding: layout.gutter, gap: layout.gap},
  card: {backgroundColor: colors.surface, borderRadius: layout.radius, padding: 16, gap: 6},
  pressed: {opacity: 0.7},
  row: {flexDirection: 'row', alignItems: 'center', gap: layout.gap},
  grow: {flex: 1},
  label: {...typography('label')},
  secondary: {...typography('meta'), color: colors.secondary},
  meta: {...typography('caption'), color: colors.secondary},
  loading: {marginTop: 48},
  problem: {gap: layout.gap, padding: layout.gutter},
  error: {...typography('meta'), color: colors.error},
  button: {minHeight: layout.touch, borderRadius: layout.buttonRadius, padding: 12, alignItems: 'center', justifyContent: 'center', backgroundColor: colors.control},
});
