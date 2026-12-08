import {useCallback, useEffect, useRef, useState, type ReactNode} from 'react';
import {ActivityIndicator, Alert, Pressable, StyleSheet, Text, TextInput, View, type TextInputProps} from 'react-native';
import {getLocales, useLocales} from 'expo-localization';
import {languageFromLocales} from '../i18n';
import {assistantScreensTextFor, type AssistantScreensText} from '../i18n/assistantScreens';
import {callAgent} from '../native/agent';
import {colors, typography} from '../theme';

export function manage<T>(operation: string, params: Record<string, unknown> = {}) {
  return callAgent<T>('manageAssistant', {operation, ...params});
}

function managementError(code: string, t: AssistantScreensText): string {
  const errors: Record<string, string> = {
    INVALID_ARGUMENT: t.errMgmtInvalidArgument,
    INVALID_THREAD_ID: t.errMgmtInvalidThread,
    THREAD_UNAVAILABLE: t.errMgmtThreadUnavailable,
    TASK_THREAD_MISMATCH: t.errMgmtTaskMismatch,
    TASK_NOT_FOUND: t.errMgmtTaskNotFound,
    TASK_UNAVAILABLE: t.errMgmtTaskUnavailable,
    INVALID_FILE_PATH: t.errMgmtInvalidPath,
    UNSUPPORTED_FILE_TYPE: t.errMgmtUnsupportedFile,
    FILE_NOT_FOUND: t.errMgmtFileNotFound,
    FILE_TOO_LARGE: t.errMgmtFileTooLarge,
    FILES_UNAVAILABLE: t.errMgmtFilesUnavailable,
    USER_UNAVAILABLE: t.errMgmtUserUnavailable,
    INVALID_CREDENTIAL: t.errMgmtInvalidCredential,
    SECRET_EMPTY: t.errMgmtSecretEmpty,
    REQUEST_EXPIRED: t.errMgmtRequestExpired,
    REQUEST_RESPONSE_FAILED: t.errMgmtRequestFailed,
    REQUEST_UNAVAILABLE: t.errMgmtRequestUnavailable,
    SECURE_INPUT_REQUIRED: t.errMgmtSecureInput,
    RUNTIME_UNAVAILABLE: t.errMgmtRuntimeUnavailable,
  };
  return errors[code] ?? code;
}

export function useOperation() {
  const t = assistantScreensTextFor(languageFromLocales(useLocales()));
  const pending = useRef(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const run = useCallback(async (action: () => Promise<void>) => {
    if (pending.current) return;
    pending.current = true;
    setBusy(true);
    setError('');
    try {
      await action();
    } catch (failure) {
      const message = failure instanceof Error ? failure.message : String(failure);
      setError(managementError(message, t));
    } finally {
      pending.current = false;
      setBusy(false);
    }
  }, [t]);
  return {busy, error, run, setError};
}

export function useManagementData<T>(load: () => Promise<T>) {
  const state = useOperation();
  const [data, setData] = useState<T>();
  const refresh = useCallback(async () => { setData(await load()); }, [load]);
  const {run} = state;
  useEffect(() => { void run(refresh); }, [run, refresh]);
  return {...state, data, setData, refresh};
}

export function confirm(title: string, description: string, execute: () => void, destructive = false) {
  const t = assistantScreensTextFor(languageFromLocales(getLocales()));
  Alert.alert(title, description, [{text: t.cancel, style: 'cancel'}, {text: t.confirm, style: destructive ? 'destructive' : 'default', onPress: execute}]);
}

export function Copy({children, muted = false}: {children: ReactNode; muted?: boolean}) {
  return <Text selectable style={muted ? styles.secondary : styles.copy}>{children}</Text>;
}

export function Card({title, children}: {title?: string; children: ReactNode}) {
  return <View style={styles.card}>{title ? <Text style={styles.title}>{title}</Text> : null}{children}</View>;
}

export function Button({label, onPress, disabled = false}: {label: string; onPress: () => void; disabled?: boolean}) {
  return <Pressable accessibilityRole="button" accessibilityState={{disabled}} disabled={disabled} onPress={onPress}
    style={({pressed}) => [styles.button, (pressed || disabled) && styles.dim]}>
    <Text style={styles.buttonText}>{label}</Text>
  </Pressable>;
}

export function Field({label, multiline, ...props}: TextInputProps & {label: string}) {
  return <View style={styles.field}>
    <Text style={styles.secondary}>{label}</Text>
    <TextInput accessibilityLabel={label} multiline={multiline} autoCapitalize="none" placeholderTextColor={colors.secondary}
      style={[styles.input, multiline && styles.multiline]} {...props}/>
  </View>;
}

export function Status({busy, error}: {busy: boolean; error: string}) {
  const t = assistantScreensTextFor(languageFromLocales(useLocales()));
  return <>{busy && <ActivityIndicator accessibilityLabel={t.working} color={colors.brand}/>}
    {error ? <Text selectable accessibilityLiveRegion="polite" style={styles.error}>{error}</Text> : null}</>;
}

export function Details({label, value}: {label: string; value: string | object | undefined}) {
  const t = assistantScreensTextFor(languageFromLocales(useLocales()));
  const [open, setOpen] = useState(false);
  if (value === undefined) return null;
  return <View style={styles.field}>
    <Button label={(open ? t.hideDetails : t.viewDetails).replace('{label}', label)} onPress={() => setOpen(!open)}/>
    {open && <Copy>{typeof value === 'string' ? value : JSON.stringify(value, null, 2)}</Copy>}
  </View>;
}

const styles = StyleSheet.create({
  card: {backgroundColor: colors.surface, padding: 16, borderRadius: 16, gap: 12},
  title: typography('context'),
  copy: typography(),
  secondary: {...typography('meta'), color: colors.secondary},
  button: {minHeight: 48, borderRadius: 8, paddingHorizontal: 12, paddingVertical: 10, justifyContent: 'center', backgroundColor: colors.control},
  buttonText: typography('label'),
  dim: {opacity: 0.5},
  field: {gap: 6},
  input: {...typography(), minHeight: 48, padding: 10, borderWidth: 1, borderColor: colors.border, borderRadius: 8},
  multiline: {minHeight: 110, textAlignVertical: 'top'},
  error: {...typography('meta'), color: colors.error, backgroundColor: colors.errorSurface, borderRadius: 8, padding: 12},
});
