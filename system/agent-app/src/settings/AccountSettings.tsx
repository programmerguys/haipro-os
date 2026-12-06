import React, {useCallback, useEffect, useRef, useState} from 'react';
import {ActivityIndicator, AppState, Linking, Pressable, StyleSheet, Text, View} from 'react-native';
import {callAgent, holdSecureScreen} from '../native/agent';
import {SecretField, type SecretFieldHandle} from '../native/SecretField';
import type {AccountText, AccountTextKey} from '../i18n/accounts';
import {agyView, type AgyStatus} from '../model/agyGemini';
import {colors} from '../theme';

export const danger = '#CC2A4A';
export type AccountPalette = {ink: string; sub: string; line: string; soft: string; card: string};
type Shared = {palette: AccountPalette; t: AccountText; onChanged?: () => void};

const idlePollMs = 15_000;
const errorKeys: Record<string, AccountTextKey> = {
  INVALID_CREDENTIAL: 'errorInvalidCode',
  SECRET_EMPTY: 'errorInvalidCode',
  USER_UNAVAILABLE: 'errorUser',
  AGY_SIGN_IN_REQUIRED: 'errorAgySignIn',
  AGY_STATUS_CHECKING: 'errorAgyChecking',
  AGY_MODEL_UNAVAILABLE: 'errorAgyModel',
  AGY_BINARY_UNTRUSTED: 'errorAgyUntrusted',
  AGY_NOT_INSTALLED: 'agyMissing',
  AGY_UNAVAILABLE: 'errorAgy',
  AGY_OPERATION_FAILED: 'errorAgy',
  SIGN_IN_NOT_PENDING: 'errorAgy',
  TASKS_RUNNING: 'errorTasksRunning',
  BROWSER_UNAVAILABLE: 'browserRequired',
};

function failure(problem: unknown, t: AccountText): string {
  const code = problem instanceof Error ? problem.message : String(problem);
  return t(errorKeys[code] ?? 'errorGeneric');
}

/** Holds the secure window flag for as long as [active] stays true. */
export function useSecureScreen(active: boolean) {
  useEffect(() => (active ? holdSecureScreen() : undefined), [active]);
}

/** One operation at a time; a second tap while one is running is ignored. */
export function useWork(t: AccountText) {
  const running = useRef(false);
  const mounted = useRef(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);
  const work = useCallback(async (operation: () => Promise<void>) => {
    if (running.current) return;
    running.current = true;
    setBusy(true);
    setError('');
    try {
      await operation();
    } catch (problem) {
      if (mounted.current) setError(failure(problem, t));
    } finally {
      running.current = false;
      if (mounted.current) setBusy(false);
    }
  }, [t]);
  const isMounted = useCallback(() => mounted.current, []);
  return {busy, error, setError, work, running, mounted, isMounted};
}

export function Copy({children, color, size = 14, medium = false, selectable = false}: {
  children: React.ReactNode; color: string; size?: number; medium?: boolean; selectable?: boolean;
}) {
  return <Text selectable={selectable} style={{fontFamily: medium ? 'TakuChineseMedium' : 'TakuChinese', color, fontSize: size, includeFontPadding: false}}>
    {children}
  </Text>;
}

export function Action({label, onPress, palette, primary = false, destructive = false, disabled = false}: {
  label: string; onPress: () => void; palette: AccountPalette; primary?: boolean; destructive?: boolean; disabled?: boolean;
}) {
  return <Pressable accessibilityRole="button" accessibilityState={{disabled}} disabled={disabled} onPress={onPress}
    style={({pressed}) => [styles.action, {backgroundColor: primary ? colors.brand : palette.soft, opacity: disabled ? 0.45 : pressed ? 0.65 : 1}]}>
    <Copy color={primary ? '#FFFFFF' : destructive ? danger : palette.ink} size={15} medium>{label}</Copy>
  </Pressable>;
}

export function Status({busy, error, notice, palette, t}: {busy: boolean; error: string; notice: string; palette: AccountPalette; t: AccountText}) {
  return <>
    {busy ? <ActivityIndicator accessibilityLabel={t('working')} color={colors.brand}/> : null}
    {error ? <View accessibilityLiveRegion="polite"><Copy color={danger}>{error}</Copy></View> : null}
    {notice && !error ? <View accessibilityLiveRegion="polite"><Copy color={palette.sub}>{notice}</Copy></View> : null}
  </>;
}

/**
 * Gemini (Antigravity), direct: Taku runs `agy acp` from a trusted system path with a private Google
 * sign-in (`agy acp --login`; the page agy prints opens in the browser, and a code Google shows goes
 * back through a native field and never reaches JavaScript). The card shows the trusted path,
 * `agy --version`, the ACP negotiation and the models and thinking levels the session offers, and
 * "Use" makes the picked Gemini model the main assistant's model.
 */
export function AgyGeminiAccount({palette, t, onChanged}: Shared) {
  const [status, setStatus] = useState<AgyStatus | null>(null);
  const [unavailable, setUnavailable] = useState(false);
  const [notice, setNotice] = useState('');
  const [picked, setPicked] = useState<string | undefined>(undefined);
  const field = useRef<SecretFieldHandle>(null);
  const {busy, error, setError, work, running, mounted, isMounted} = useWork(t);
  const reading = useRef(false);
  const following = useRef(false);
  const lastRead = useRef(0);

  const show = useCallback((next: AgyStatus) => {
    if (!isMounted()) return;
    setStatus(next);
    setUnavailable(false);
    const view = agyView(next);
    following.current = view.signingIn || next.checking;
  }, [isMounted]);

  useEffect(() => {
    let foreground = AppState.currentState === 'active';
    const read = (now = false) => {
      if (!foreground || reading.current || running.current) return;
      // Follow a sign-in or a status check closely; otherwise only look occasionally.
      if (!now && !following.current && Date.now() - lastRead.current < idlePollMs) return;
      lastRead.current = Date.now();
      reading.current = true;
      void callAgent<AgyStatus>('accounts/agyRead')
        .then(show, () => { if (mounted.current) setUnavailable(true); })
        .finally(() => { reading.current = false; });
    };
    read(true);
    const timer = setInterval(() => read(), 1000);
    const subscription = AppState.addEventListener('change', state => {
      foreground = state === 'active';
      if (foreground) read(true);
    });
    return () => { clearInterval(timer); subscription.remove(); };
  }, [mounted, running, show]);

  const view = status ? agyView(status, picked) : null;
  // Google's page and the code it shows must not reach screenshots or the recents preview.
  useSecureScreen(!!view?.signingIn);

  const command = (action: 'accounts/agyRefresh' | 'accounts/agySignIn' | 'accounts/agyCancel') =>
    void work(async () => {
      setNotice('');
      show(await callAgent<AgyStatus>(action));
    });
  const open = () => {
    if (!view?.page) { setError(t('pageUnavailable')); return; }
    void Linking.openURL(view.page).catch(() => { if (mounted.current) setError(t('browserRequired')); });
  };
  const submit = () => {
    const entry = field.current;
    if (!entry) return;
    void work(async () => {
      setNotice('');
      show(await entry.submit<AgyStatus>('accounts/agyCode'));
    });
  };
  const use = () => {
    if (!view) return;
    void work(async () => {
      setNotice('');
      show(await callAgent<AgyStatus>('accounts/agyUse', {model: view.model}));
      if (mounted.current) { setNotice(t('agyUsed')); setPicked(undefined); }
      onChanged?.();
    });
  };

  return <View style={styles.block}>
    <Copy color={palette.ink} size={16} medium>{t('agyTitle')}</Copy>
    <Copy color={palette.sub} size={13}>{t('agyIntro')}</Copy>
    {!status && !unavailable ? <ActivityIndicator color={colors.brand}/> : null}
    {unavailable ? <Copy color={danger}>{t('statusUnavailable')}</Copy> : null}
    {view ? <Copy color={palette.sub}>{t(view.summary, {plan: view.plan})}</Copy> : null}
    {view?.binary ? <Copy color={palette.sub} size={13}>{t('agyPath', {value: view.binary})}</Copy> : null}
    {view?.version ? <Copy color={palette.sub} size={13}>{t('agyVersion', {value: view.version})}</Copy> : null}
    {view?.acp ? <Copy color={palette.sub} size={13}>{t('agyAcp', {value: view.acp})}</Copy> : null}
    {view?.restingUntil ? <Copy color={danger}>{t('agyResting', {until: new Date(view.restingUntil).toLocaleString()})}</Copy> : null}
    {view?.awaitingCode ? <>
      <Action palette={palette} primary label={t('agyOpenPage')} disabled={busy} onPress={open}/>
      <View style={[styles.field, {borderColor: palette.line}]}>
        <SecretField ref={field} placeholder={t('agyCodeField')} textColor={palette.ink} placeholderColor={palette.sub}
          revealed onSubmitEditing={submit} style={styles.input}/>
      </View>
      <Action palette={palette} label={t('agySubmitCode')} disabled={busy} onPress={submit}/>
    </> : null}
    {view?.signingIn ? <Action palette={palette} destructive label={t('cancelSignIn')} disabled={busy} onPress={() => command('accounts/agyCancel')}/> : null}
    {view?.canSignIn ? <Action palette={palette} primary label={t('agySignIn')} disabled={busy} onPress={() => command('accounts/agySignIn')}/> : null}
    {view && status?.state === 'ready' ? <>
      <Copy color={palette.ink} size={14} medium>{t('agyModels')}</Copy>
      {view.models.length ? <View style={styles.choices}>
        {view.models.map(model => <Pressable key={model.id} accessibilityRole="radio" accessibilityState={{selected: model.id === view.model, disabled: busy}}
          disabled={busy} onPress={() => setPicked(model.id)}
          style={[styles.choice, {borderColor: model.id === view.model ? colors.brand : palette.line}]}>
          <Copy color={palette.ink} size={13}>{model.name || model.id}</Copy>
        </Pressable>)}
      </View> : <Copy color={palette.sub} size={13}>{t('agyNoModels')}</Copy>}
      {view.efforts.length ? <Copy color={palette.sub} size={13}>{t('agyEfforts', {value: view.efforts.map(effort => effort.name || effort.id).join(' · ')})}</Copy> : null}
    </> : null}
    {view?.canUse ? <Action palette={palette} primary label={t('agyUse', {model: view.models.find(model => model.id === view.model)?.name || view.model})} disabled={busy} onPress={use}/> : null}
    <Status busy={busy} error={error} notice={notice} palette={palette} t={t}/>
    <Action palette={palette} label={t('refreshStatus')} disabled={busy} onPress={() => command('accounts/agyRefresh')}/>
  </View>;
}

export const styles = StyleSheet.create({
  block: {gap: 10},
  action: {minHeight: 48, borderRadius: 12, paddingHorizontal: 16, paddingVertical: 10, alignItems: 'center', justifyContent: 'center'},
  field: {flexDirection: 'row', alignItems: 'center', borderWidth: 1, borderRadius: 12, paddingLeft: 12},
  input: {flex: 1, height: 48},
  choices: {flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  choice: {borderWidth: 1, borderRadius: 12, paddingHorizontal: 12, paddingVertical: 8},
});
