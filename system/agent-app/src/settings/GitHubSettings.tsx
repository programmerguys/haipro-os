import React, {useCallback, useEffect, useRef, useState} from 'react';
import {ActivityIndicator, Alert, AppState, Pressable, StyleSheet, Switch, View} from 'react-native';
import {callAgent} from '../native/agent';
import {SecretField, type SecretFieldHandle} from '../native/SecretField';
import type {Language} from '../i18n';
import {githubTextFor, type GithubText, type GithubTextKey} from '../i18n/github';
import {
  GITHUB_INTERVAL_PRESETS, githubSummary, intervalLabel, parseGithubStatus, repoProblem, type GithubStatus,
} from '../model/githubPoller';
import {colors} from '../theme';
import {Action, Copy, danger, styles as accountStyles, useSecureScreen, type AccountPalette} from './AccountSettings';

const pollMs = 15_000;
const errorKeys: Record<string, GithubTextKey> = {
  GITHUB_TOKEN_INVALID: 'errToken',
  INVALID_CREDENTIAL: 'errToken',
  SECRET_EMPTY: 'errEmpty',
  KEY_SOURCE_REQUIRED: 'errEmpty',
  UNSUPPORTED_ACTION: 'unavailable',
  HAIPRO_ACTION_INVALID: 'unavailable',
  GITHUB_UNAVAILABLE: 'unavailable',
  NATIVE_UNAVAILABLE: 'unavailable',
};

const codeOf = (problem: unknown): string => {
  const code = typeof problem === 'object' && problem !== null ? (problem as {code?: unknown}).code : undefined;
  return typeof code === 'string' && code ? code : problem instanceof Error ? problem.message : '';
};

const time = (ms: number): string => new Date(ms).toLocaleString();

/** A status as read, with when it was read (so rendering never asks the clock). */
export interface GithubReading {status: GithubStatus; readAtMs: number}

/** The settings entry's subtitle: whether a token is set and what the watcher is doing. */
export function githubEntrySummary(reading: GithubReading | null, t: GithubText): string {
  if (!reading) return t('title');
  return t(githubSummary(reading.status, reading.readAtMs), {count: reading.status.watchedRepos.length});
}

/** Reads `github/status` for the settings list's entry (null until answered or on a system without the watcher). */
export function useGithubStatus(active: boolean): GithubReading | null {
  const [reading, setReading] = useState<GithubReading | null>(null);
  useEffect(() => {
    if (!active) return;
    let current = true;
    const read = () => {
      void callAgent('github/status').then(answer => {
        if (current) setReading({status: parseGithubStatus(answer), readAtMs: Date.now()});
      }, () => {});
    };
    read();
    const subscription = AppState.addEventListener('change', state => { if (state === 'active') read(); });
    return () => { current = false; subscription.remove(); };
  }, [active]);
  return reading;
}

/**
 * GitHub polling and its read-only token (broker GitHubPoller): on/off, how often, check now, the quota and each watched
 * repository's state. The token goes from a native credential field straight to the system and is never shown again;
 * the page stays out of screenshots while it is open.
 */
export function GitHubPollerSettings({palette, language}: {palette: AccountPalette; language: Language}) {
  const t = githubTextFor(language);
  const [reading, setReading] = useState<GithubReading | null>(null);
  const status = reading?.status ?? null;
  const setStatus = useCallback((next: GithubStatus) => setReading({status: next, readAtMs: Date.now()}), []);
  const [unavailable, setUnavailable] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const field = useRef<SecretFieldHandle>(null);
  const mounted = useRef(true);
  const running = useRef(false);
  useSecureScreen(true);

  const read = useCallback(async () => {
    try {
      const next = parseGithubStatus(await callAgent('github/status'));
      if (mounted.current) { setStatus(next); setUnavailable(false); }
    } catch (problem) {
      if (mounted.current && errorKeys[codeOf(problem)] === 'unavailable') setUnavailable(true);
    }
  }, [setStatus]);

  useEffect(() => {
    mounted.current = true;
    let foreground = AppState.currentState === 'active';
    // Reads the system's watcher state (an external system); state is set only after the async read resolves.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    void read();
    const timer = setInterval(() => { if (foreground && !running.current) void read(); }, pollMs);
    const subscription = AppState.addEventListener('change', state => {
      foreground = state === 'active';
      if (foreground) void read();
    });
    return () => { mounted.current = false; clearInterval(timer); subscription.remove(); };
  }, [read]);

  const work = async (operation: () => Promise<void>) => {
    if (running.current) return;
    running.current = true;
    setBusy(true);
    setError('');
    setNotice('');
    try { await operation(); }
    catch (problem) { if (mounted.current) setError(t(errorKeys[codeOf(problem)] ?? 'errGeneric')); }
    finally {
      running.current = false;
      if (mounted.current) setBusy(false);
    }
  };

  const configure = (fields: Record<string, unknown>) => void work(async () => {
    const next = parseGithubStatus(await callAgent('github/config', fields));
    if (mounted.current) setStatus(next);
  });

  const saveToken = () => {
    const entry = field.current;
    if (!entry) return;
    void work(async () => {
      await entry.submit('github/token/set');
      if (mounted.current) setNotice(t('tokenSaved'));
      await read();
    });
  };

  const clearToken = () => Alert.alert(t('clearConfirmTitle'), t('clearConfirmBody'), [
    {text: t('cancel'), style: 'cancel'},
    {text: t('clearToken'), style: 'destructive', onPress: () => void work(async () => {
      await callAgent('github/token/clear');
      if (mounted.current) setNotice(t('tokenCleared'));
      await read();
    })},
  ]);

  const pollNow = () => void work(async () => {
    const next = parseGithubStatus(await callAgent('github/config', {pollNow: true}));
    if (mounted.current) { setStatus(next); setNotice(t('pollRequested')); }
    setTimeout(() => { if (mounted.current) void read(); }, 4000);
  });

  const now = reading?.readAtMs ?? 0;
  const rate = status?.rateLimit;
  return <View style={accountStyles.block} testID="github-poller-settings">
    <Copy color={palette.ink} size={16} medium>{t('title')}</Copy>
    <Copy color={palette.sub} size={13}>{t('intro')}</Copy>
    {!status && !unavailable ? <ActivityIndicator color={colors.brand}/> : null}
    {unavailable ? <Copy color={danger}>{t('unavailable')}</Copy> : null}
    {status ? <>
      <Copy color={status.tokenConfigured ? palette.ink : danger} medium>{t(status.tokenConfigured ? 'tokenConfigured' : 'tokenMissing')}</Copy>
      <Copy color={palette.sub} size={13}>{t(githubSummary(status, now), {count: status.watchedRepos.length})}</Copy>

      <View style={local.switchRow}>
        <View style={{flex: 1, gap: 4}}>
          <Copy color={palette.ink} medium>{t('enabled')}</Copy>
          <Copy color={palette.sub} size={13}>{t('enabledSub')}</Copy>
        </View>
        <Switch accessibilityLabel={t('enabled')} disabled={busy} value={status.enabled}
          onValueChange={enabled => configure({enabled})} trackColor={{true: colors.brand, false: palette.line}} thumbColor="#fff"/>
      </View>

      <Copy color={palette.ink} size={14} medium>{t('interval')}</Copy>
      <View style={accountStyles.choices}>
        {GITHUB_INTERVAL_PRESETS.map(seconds => <Pressable key={seconds} accessibilityRole="radio"
          accessibilityState={{selected: status.intervalSeconds === seconds, disabled: busy}} disabled={busy}
          onPress={() => { if (status.intervalSeconds !== seconds) configure({intervalSeconds: seconds}); }}
          style={[accountStyles.choice, {borderColor: status.intervalSeconds === seconds ? colors.brand : palette.line}]}>
          <Copy color={palette.ink} size={13}>{intervalLabel(seconds, language)}</Copy>
        </Pressable>)}
      </View>

      <Copy color={palette.sub} size={13}>{status.lastPollAtMs ? t('lastPoll', {time: time(status.lastPollAtMs)}) : t('neverPolled')}</Copy>
      {rate?.remaining !== undefined ? <Copy color={palette.sub} size={13}>
        {t('quota', {remaining: rate.remaining, limit: rate.limit ?? '—', time: rate.resetAt ? time(rate.resetAt) : '—'})}
      </Copy> : null}
      {status.pausedUntilMs && status.pausedUntilMs > now ? <Copy color={danger} size={13}>{t('pausedUntil', {time: time(status.pausedUntilMs)})}</Copy> : null}

      <Copy color={palette.ink} size={14} medium>{t('repos')}</Copy>
      {status.watchedRepos.length === 0 ? <Copy color={palette.sub} size={13}>{t('noRepos')}</Copy> : null}
      {status.watchedRepos.map(row => {
        const problem = repoProblem(row);
        return <View key={row.repo} style={[local.repoRow, {borderColor: palette.line}]}>
          <Copy color={palette.ink} size={13} selectable>{row.repo}</Copy>
          <Copy color={problem ? danger : palette.sub} size={12}>
            {problem ? t(problem) : row.seeded ? t('repoBaseline', {open: row.openPullRequests ?? 0}) : t('repoPending')}
          </Copy>
        </View>;
      })}
      {status.tokenConfigured && status.enabled ? <Action palette={palette} label={t('pollNow')} disabled={busy} onPress={pollNow}/> : null}

      <Copy color={palette.sub} size={13}>{t('tokenHint')}</Copy>
      <View style={[accountStyles.field, {borderColor: palette.line}]}>
        <SecretField ref={field} placeholder={t('tokenField')} textColor={palette.ink} placeholderColor={palette.sub}
          onSubmitEditing={saveToken} style={accountStyles.input}/>
      </View>
      <Action palette={palette} primary label={t(status.tokenConfigured ? 'replaceToken' : 'saveToken')} disabled={busy} onPress={saveToken}/>
      {status.tokenConfigured ? <Action palette={palette} destructive label={t('clearToken')} disabled={busy} onPress={clearToken}/> : null}
    </> : null}
    {busy ? <ActivityIndicator accessibilityLabel={t('working')} color={colors.brand}/> : null}
    {error ? <View accessibilityLiveRegion="polite"><Copy color={danger}>{error}</Copy></View> : null}
    {notice && !error ? <View accessibilityLiveRegion="polite"><Copy color={palette.sub}>{notice}</Copy></View> : null}
    <Action palette={palette} label={t('refresh')} disabled={busy} onPress={() => void read()}/>
  </View>;
}

const local = StyleSheet.create({
  switchRow: {flexDirection: 'row', alignItems: 'center', gap: 12},
  repoRow: {borderWidth: StyleSheet.hairlineWidth, borderRadius: 12, paddingHorizontal: 12, paddingVertical: 8, gap: 4},
});
