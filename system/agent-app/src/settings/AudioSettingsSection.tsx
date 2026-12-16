import React, {useCallback, useEffect, useRef, useState} from 'react';
import {
  ActivityIndicator,
  AppState,
  Pressable,
  StyleSheet,
  Switch,
  Text,
  TextInput,
  View,
} from 'react-native';
import type {SystemAiText, SystemAiTextKey} from '../i18n/systemAi';
import {
  AUDIO_DICTATION_LANGUAGES,
  AUDIO_DICTATION_SCOPE,
  AUDIO_READING_LANGUAGES,
  AUDIO_READING_SPEEDS,
  AUDIO_READING_VOICES,
  AudioSettingsError,
  type AudioLiveProfileId,
  type AudioReadingLanguage,
  type AudioSettingsSnapshot,
} from '../model/audioSettings';
import {holdSecureScreen} from '../native/agent';
import {
  clearFalKey,
  clearLiveKey,
  configureDictation,
  configureReading,
  readAudioSettings,
  resetDictation,
  resetReading,
  saveFalKey,
  saveLiveKey,
  selectFalModel,
  setAudioEnabled,
  setLiveProfile,
} from '../native/voice';
import {engineLabel, LIVE_PROVIDERS} from '../chat/useLiveTalk';
import {colors} from '../theme';

export type AudioPalette = {
  bg: string;
  card: string;
  ink: string;
  sub: string;
  line: string;
  soft: string;
};

const DANGER = '#CC2A4A';

const ERROR_KEYS: Record<string, SystemAiTextKey> = {
  INVALID_ARGUMENT: 'audioErrInvalidArgument',
  PERMISSION_DENIED: 'audioErrPermissionDenied',
  PROVIDER_NOT_CONFIGURED: 'audioErrProviderNotConfigured',
  SETTINGS_UNREADABLE: 'audioErrSettingsUnreadable',
  UNSUPPORTED_LANGUAGE: 'audioErrUnsupportedLanguage',
  SETTINGS_NOT_SAVED: 'audioErrSettingsNotSaved',
  CONFIG_UNAVAILABLE: 'audioErrUnavailable',
  UNSUPPORTED_OPERATION: 'audioErrUnavailable',
};

const VOICE_LABEL_KEYS: Record<string, SystemAiTextKey> = {
  'zh-CN-local-3': 'audioVoiceZhFemaleOne',
  'zh-CN-local-20': 'audioVoiceZhFemaleTwo',
  'zh-CN-local-58': 'audioVoiceZhMaleOne',
  'zh-CN-local-80': 'audioVoiceZhMaleTwo',
  'zh-CN-local-200': 'audioVoiceZhEnFemale',
  'en-US-local-0': 'audioVoiceEnFemaleOne',
  'en-US-local-1': 'audioVoiceEnFemaleTwo',
};

function audioErrorText(problem: unknown, t: SystemAiText): string {
  const code = problem instanceof AudioSettingsError ? problem.code : '';
  return t(ERROR_KEYS[code] ?? 'audioErrUnavailable');
}

function Copy({
  children,
  color,
  size = 15,
  medium = false,
  style,
}: {
  children: React.ReactNode;
  color: string;
  size?: number;
  medium?: boolean;
  style?: object;
}) {
  return (
    <Text
      style={[
        {
          fontFamily: medium ? 'TakuChineseMedium' : 'TakuChinese',
          color,
          fontSize: size,
          includeFontPadding: false,
        },
        style,
      ]}
    >
      {children}
    </Text>
  );
}

function Chip({
  label,
  selected,
  disabled,
  palette,
  onPress,
}: {
  label: string;
  selected: boolean;
  disabled?: boolean;
  palette: AudioPalette;
  onPress: () => void;
}) {
  return (
    <Pressable
      accessibilityRole="button"
      accessibilityState={{selected, disabled}}
      disabled={disabled}
      onPress={onPress}
      style={({pressed}) => [
        styles.chip,
        {
          backgroundColor: selected ? colors.brand : palette.soft,
          opacity: disabled ? 0.45 : pressed ? 0.7 : 1,
        },
      ]}
    >
      <Copy color={selected ? '#1B1B1B' : palette.ink} size={13} medium={selected}>
        {label}
      </Copy>
    </Pressable>
  );
}

function ActionButton({
  label,
  onPress,
  palette,
  primary = false,
  destructive = false,
  disabled = false,
  testID,
}: {
  label: string;
  onPress: () => void;
  palette: AudioPalette;
  primary?: boolean;
  destructive?: boolean;
  disabled?: boolean;
  testID?: string;
}) {
  return (
    <Pressable
      testID={testID}
      accessibilityRole="button"
      accessibilityState={{disabled}}
      disabled={disabled}
      onPress={onPress}
      style={({pressed}) => [
        styles.actionButton,
        {
          backgroundColor: primary ? colors.brand : palette.soft,
          opacity: disabled ? 0.42 : pressed ? 0.68 : 1,
        },
      ]}
    >
      <Copy
        color={primary ? '#1B1B1B' : destructive ? DANGER : palette.ink}
        size={14}
        medium
      >
        {label}
      </Copy>
    </Pressable>
  );
}

export function AudioSettingsSection({
  palette,
  t,
  onChanged,
}: {
  palette: AudioPalette;
  t: SystemAiText;
  onChanged?: () => void;
}) {
  const [snapshot, setSnapshot] = useState<AudioSettingsSnapshot | null>(null);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [geminiDraft, setGeminiDraft] = useState('');
  const [falDraft, setFalDraft] = useState('');
  const [readingLang, setReadingLang] = useState<AudioReadingLanguage>('zh-CN');

  const mounted = useRef(true);
  const running = useRef(false);

  // Protect API key input fields from screenshots and recents previews.
  useEffect(() => holdSecureScreen(), []);

  const refresh = useCallback(async () => {
    if (running.current) return;
    running.current = true;
    setBusy(true);
    try {
      const next = await readAudioSettings();
      if (mounted.current) {
        setSnapshot(next);
        setError('');
      }
    } catch (problem) {
      if (mounted.current) setError(audioErrorText(problem, t));
    } finally {
      running.current = false;
      if (mounted.current) {
        setLoading(false);
        setBusy(false);
      }
    }
  }, [t]);

  useEffect(() => {
    mounted.current = true;
    // Read the owning Taku Audio provider when this section opens or returns to the foreground.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    void refresh();
    const sub = AppState.addEventListener('change', state => {
      if (state === 'active') void refresh();
    });
    return () => {
      mounted.current = false;
      sub.remove();
    };
  }, [refresh]);

  const runMutation = useCallback(
    async (
      operation: () => Promise<AudioSettingsSnapshot>,
      successNotice: string,
      afterSuccess?: () => void,
    ) => {
      if (running.current) return;
      running.current = true;
      setBusy(true);
      setError('');
      setNotice('');
      try {
        const next = await operation();
        if (mounted.current) {
          setSnapshot(next);
          setNotice(successNotice);
          afterSuccess?.();
        }
        onChanged?.();
      } catch (problem) {
        if (mounted.current) setError(audioErrorText(problem, t));
      } finally {
        running.current = false;
        if (mounted.current) setBusy(false);
      }
    },
    [onChanged, t],
  );

  if (loading && !snapshot) {
    return (
      <View style={styles.center}>
        <ActivityIndicator color={colors.brand} />
        <Copy color={palette.sub} size={14} style={{marginTop: 12}}>
          {t('audioLoading')}
        </Copy>
      </View>
    );
  }

  if (!snapshot) {
    return (
      <View style={[styles.card, styles.cardPad, {backgroundColor: palette.card}]}>
        <Copy color={palette.ink} size={16} medium>
          {t('audioUnavailableTitle')}
        </Copy>
        <Copy color={palette.sub} size={13} style={{marginTop: 6}}>
          {error || t('audioUnavailableBody')}
        </Copy>
        <View style={{marginTop: 16, alignSelf: 'flex-start'}}>
          <ActionButton label={t('retry')} onPress={() => void refresh()} palette={palette} primary />
        </View>
      </View>
    );
  }

  const dictation = snapshot.dictation[AUDIO_DICTATION_SCOPE];
  const reading = snapshot.reading[readingLang];
  const voices = AUDIO_READING_VOICES[readingLang];
  const activeVoiceId = reading?.voiceId || voices[0];
  const activeSpeed = reading?.speed ?? 1.0;

  const geminiStatus = snapshot.live.gemini.error
    ? t('audioKeyUnreadable')
    : snapshot.live.gemini.configured
      ? snapshot.live.gemini.masked
        ? t('audioKeyConfigured', {masked: snapshot.live.gemini.masked})
        : t('audioKeyConfiguredPlain')
      : t('audioKeyNotConfigured');

  const falStatus = snapshot.fal.error === 'KEY_UNREADABLE'
    ? t('audioKeyUnreadable')
    : snapshot.fal.configured
      ? snapshot.fal.masked
        ? t('audioKeyConfigured', {masked: snapshot.fal.masked})
        : t('audioKeyConfiguredPlain')
      : t('audioKeyNotConfigured');

  const dictationLangLabel = (lang: string): string => {
    if (lang === 'zh-CN') return t('audioDictationLangZh');
    if (lang === 'en-US') return t('audioDictationLangEn');
    return t('audioDictationLangSystem');
  };

  return (
    <View testID="audio-settings-section" style={{gap: 20}}>
      {!snapshot.enabled ? (
        <View style={[styles.banner, {backgroundColor: palette.soft}]}>
          <Copy color={palette.sub} size={13}>
            {t('audioSystemPaused')}
          </Copy>
        </View>
      ) : null}

      {error ? (
        <View accessibilityLiveRegion="polite" style={[styles.banner, {backgroundColor: palette.card}]}>
          <Copy color={DANGER} size={13}>
            {error}
          </Copy>
        </View>
      ) : notice ? (
        <View accessibilityLiveRegion="polite" style={[styles.banner, {backgroundColor: palette.card}]}>
          <Copy color={palette.sub} size={13}>
            {notice}
          </Copy>
        </View>
      ) : null}

      {/* Master voice switch */}
      <View style={[styles.card, {backgroundColor: palette.card}]}>
        <View style={styles.switchRow}>
          <View style={{flex: 1, gap: 4}}>
            <Copy color={palette.ink} size={16} medium>
              {t('audioEnableTitle')}
            </Copy>
            <Copy color={palette.sub} size={13}>
              {t('audioEnableSub')}
            </Copy>
          </View>
          <Switch
            testID="audio-enabled-switch"
            accessibilityLabel={t('audioEnableTitle')}
            disabled={busy}
            value={snapshot.audioEnabled}
            onValueChange={enabled =>
              void runMutation(() => setAudioEnabled(enabled), t('updated'))
            }
            trackColor={{true: colors.brand, false: palette.line}}
            thumbColor="#fff"
          />
        </View>
      </View>

      {/* Live Talk provider */}
      <View style={{gap: 10}}>
        <View style={{gap: 3}}>
          <Copy color={palette.ink} size={17} medium>
            {t('audioLiveProviderTitle')}
          </Copy>
          <Copy color={palette.sub} size={13}>
            {t('audioLiveProviderSub')}
          </Copy>
        </View>
        <View style={[styles.card, {backgroundColor: palette.card}]}>
          {LIVE_PROVIDERS.map((option: AudioLiveProfileId, index) => {
            const selected = snapshot.live.profileId === option;
            const isLast = index === LIVE_PROVIDERS.length - 1;
            return (
              <Pressable
                key={option}
                testID={`audio-live-provider-${option}`}
                accessibilityRole="button"
                accessibilityState={{selected, disabled: busy}}
                disabled={busy}
                onPress={() => {
                  if (!selected) {
                    void runMutation(() => setLiveProfile(option), t('updated'));
                  }
                }}
                style={({pressed}) => [
                  styles.row,
                  !isLast && {borderBottomWidth: StyleSheet.hairlineWidth, borderBottomColor: palette.line},
                  {opacity: pressed ? 0.65 : 1},
                ]}
              >
                <View style={{flex: 1, gap: 3}}>
                  <Copy color={palette.ink} size={15} medium>
                    {engineLabel(option)}
                    {option === 'gemini-live' ? t('liveEngineDefault') : t('liveEngineFallback')}
                  </Copy>
                  <Copy color={palette.sub} size={13}>
                    {option === 'gemini-live' ? t('liveEngineGeminiSub') : t('liveEngineFalSub')}
                  </Copy>
                </View>
                {selected ? (
                  <Copy color={colors.brand} size={20} medium>
                    ✓
                  </Copy>
                ) : null}
              </Pressable>
            );
          })}
        </View>
      </View>

      {/* API Keys */}
      <View style={{gap: 10}}>
        <View style={{gap: 3}}>
          <Copy color={palette.ink} size={17} medium>
            {t('audioKeysTitle')}
          </Copy>
          <Copy color={palette.sub} size={13}>
            {t('audioKeysSub')}
          </Copy>
        </View>
        <View style={[styles.card, {backgroundColor: palette.card}]}>
          {/* Gemini Live API Key */}
          <View style={[styles.keyBlock, {borderBottomWidth: StyleSheet.hairlineWidth, borderBottomColor: palette.line}]}>
            <View style={styles.keyHeader}>
              <Copy color={palette.ink} size={15} medium>
                {t('audioGeminiKeyTitle')}
              </Copy>
              <Copy
                color={snapshot.live.gemini.error ? DANGER : palette.sub}
                size={12}
              >
                {geminiStatus}
              </Copy>
            </View>
            <TextInput
              testID="audio-gemini-key-input"
              value={geminiDraft}
              onChangeText={setGeminiDraft}
              placeholder={t('audioGeminiKeyPlaceholder')}
              placeholderTextColor={palette.sub}
              secureTextEntry
              autoCapitalize="none"
              autoCorrect={false}
              autoComplete="off"
              textContentType="none"
              importantForAutofill="no"
              editable={!busy}
              style={[
                styles.input,
                {backgroundColor: palette.soft, color: palette.ink, borderColor: palette.line},
              ]}
            />
            <View style={styles.buttonRow}>
              <ActionButton
                testID="audio-gemini-key-save"
                label={t('audioKeySave')}
                palette={palette}
                primary
                disabled={busy || geminiDraft.trim().length === 0}
                onPress={() => {
                  const keyToSave = geminiDraft.trim();
                  void runMutation(
                    () => saveLiveKey(keyToSave),
                    t('audioKeySaved'),
                    () => setGeminiDraft(''),
                  );
                }}
              />
              {snapshot.live.gemini.configured ? (
                <ActionButton
                  testID="audio-gemini-key-clear"
                  label={t('audioKeyClear')}
                  palette={palette}
                  destructive
                  disabled={busy}
                  onPress={() =>
                    void runMutation(() => clearLiveKey(), t('audioKeyCleared'))
                  }
                />
              ) : null}
            </View>
          </View>

          {/* FAL API Key */}
          <View style={styles.keyBlock}>
            <View style={styles.keyHeader}>
              <Copy color={palette.ink} size={15} medium>
                {t('audioFalKeyTitle')}
              </Copy>
              <Copy
                color={snapshot.fal.error === 'KEY_UNREADABLE' ? DANGER : palette.sub}
                size={12}
              >
                {falStatus}
              </Copy>
            </View>
            <TextInput
              testID="audio-fal-key-input"
              value={falDraft}
              onChangeText={setFalDraft}
              placeholder={t('audioFalKeyPlaceholder')}
              placeholderTextColor={palette.sub}
              secureTextEntry
              autoCapitalize="none"
              autoCorrect={false}
              autoComplete="off"
              textContentType="none"
              importantForAutofill="no"
              editable={!busy}
              style={[
                styles.input,
                {backgroundColor: palette.soft, color: palette.ink, borderColor: palette.line},
              ]}
            />
            <View style={styles.buttonRow}>
              <ActionButton
                testID="audio-fal-key-save"
                label={t('audioKeySave')}
                palette={palette}
                primary
                disabled={busy || falDraft.trim().length === 0}
                onPress={() => {
                  const keyToSave = falDraft.trim();
                  void runMutation(
                    () => saveFalKey(keyToSave),
                    t('audioKeySaved'),
                    () => setFalDraft(''),
                  );
                }}
              />
              {snapshot.fal.configured ? (
                <ActionButton
                  testID="audio-fal-key-clear"
                  label={t('audioKeyClear')}
                  palette={palette}
                  destructive
                  disabled={busy}
                  onPress={() =>
                    void runMutation(() => clearFalKey(), t('audioKeyCleared'))
                  }
                />
              ) : null}
            </View>
            {snapshot.fal.models.length > 0 ? (
              <View style={{marginTop: 8, gap: 8}}>
                <Copy color={palette.sub} size={12}>
                  {t('audioFalModelTitle')}
                </Copy>
                <View style={styles.chipRow}>
                  {snapshot.fal.models.map(model => (
                    <Chip
                      key={model.id}
                      label={model.name}
                      selected={snapshot.fal.model === model.id}
                      disabled={busy}
                      palette={palette}
                      onPress={() => {
                        if (snapshot.fal.model !== model.id) {
                          void runMutation(() => selectFalModel(model.id), t('updated'));
                        }
                      }}
                    />
                  ))}
                </View>
              </View>
            ) : null}
          </View>
        </View>
      </View>

      {/* Dictation basics */}
      {dictation ? (
        <View style={{gap: 10}}>
          <View style={{gap: 3}}>
            <Copy color={palette.ink} size={17} medium>
              {t('audioDictationTitle')}
            </Copy>
            <Copy color={palette.sub} size={13}>
              {t('audioDictationSub')}
            </Copy>
          </View>
          <View style={[styles.card, styles.cardPad, {backgroundColor: palette.card, gap: 14}]}>
            {dictation.error ? (
              <Copy color={DANGER} size={13}>
                {dictation.error.message}
              </Copy>
            ) : null}
            <View style={{gap: 8}}>
              <Copy color={palette.sub} size={12}>
                {t('audioDictationLanguage')}
              </Copy>
              <View style={styles.chipRow}>
                {AUDIO_DICTATION_LANGUAGES.map(lang => (
                  <Chip
                    key={lang}
                    label={dictationLangLabel(lang)}
                    selected={dictation.language === lang}
                    disabled={busy || !dictation.primaryProfileId}
                    palette={palette}
                    onPress={() => {
                      if (dictation.primaryProfileId && dictation.language !== lang) {
                        void runMutation(
                          () =>
                            configureDictation(
                              dictation.primaryProfileId!,
                              dictation.fallbackProfileId,
                              lang,
                            ),
                          t('updated'),
                        );
                      }
                    }}
                  />
                ))}
              </View>
            </View>
            {dictation.backends.length > 0 ? (
              <View style={{gap: 8}}>
                <Copy color={palette.sub} size={12}>
                  {t('audioDictationBackend')}
                </Copy>
                <View style={styles.chipRow}>
                  {dictation.backends.map(backend => {
                    const selected = dictation.primaryProfileId === backend.profileId;
                    const label = backend.available
                      ? backend.profileId
                      : `${backend.profileId} · ${t('audioDictationUnavailable')}`;
                    return (
                      <Chip
                        key={backend.profileId}
                        label={label}
                        selected={selected}
                        disabled={busy || !backend.available}
                        palette={palette}
                        onPress={() => {
                          if (!selected) {
                            const nextFallback =
                              dictation.fallbackProfileId === backend.profileId
                                ? null
                                : dictation.fallbackProfileId;
                            void runMutation(
                              () =>
                                configureDictation(
                                  backend.profileId,
                                  nextFallback,
                                  dictation.language ?? 'system',
                                ),
                              t('updated'),
                            );
                          }
                        }}
                      />
                    );
                  })}
                </View>
              </View>
            ) : null}
            <View style={{alignSelf: 'flex-start'}}>
              <ActionButton
                label={t('audioDictationReset')}
                palette={palette}
                disabled={busy}
                onPress={() => void runMutation(() => resetDictation(), t('updated'))}
              />
            </View>
          </View>
        </View>
      ) : null}

      {/* Local reading basics */}
      <View style={{gap: 10}}>
        <View style={{gap: 3}}>
          <Copy color={palette.ink} size={17} medium>
            {t('audioReadingTitle')}
          </Copy>
          <Copy color={palette.sub} size={13}>
            {t('audioReadingSub')}
          </Copy>
        </View>
        <View style={[styles.card, styles.cardPad, {backgroundColor: palette.card, gap: 14}]}>
          <View style={{gap: 8}}>
            <Copy color={palette.sub} size={12}>
              {t('audioReadingLanguage')}
            </Copy>
            <View style={styles.chipRow}>
              {AUDIO_READING_LANGUAGES.map(lang => (
                <Chip
                  key={lang}
                  label={lang === 'zh-CN' ? t('audioDictationLangZh') : t('audioDictationLangEn')}
                  selected={readingLang === lang}
                  disabled={busy}
                  palette={palette}
                  onPress={() => setReadingLang(lang)}
                />
              ))}
            </View>
          </View>
          <View style={{gap: 8}}>
            <Copy color={palette.sub} size={12}>
              {t('audioReadingVoice')}
            </Copy>
            <View style={styles.chipRow}>
              {voices.map(voiceId => (
                <Chip
                  key={voiceId}
                  label={VOICE_LABEL_KEYS[voiceId] ? t(VOICE_LABEL_KEYS[voiceId]) : voiceId}
                  selected={activeVoiceId === voiceId}
                  disabled={busy}
                  palette={palette}
                  onPress={() => {
                    if (activeVoiceId !== voiceId) {
                      void runMutation(
                        () => configureReading(readingLang, voiceId, activeSpeed),
                        t('updated'),
                      );
                    }
                  }}
                />
              ))}
            </View>
          </View>
          <View style={{gap: 8}}>
            <Copy color={palette.sub} size={12}>
              {t('audioReadingSpeed')}
            </Copy>
            <View style={styles.chipRow}>
              {AUDIO_READING_SPEEDS.map(speed => (
                <Chip
                  key={speed}
                  label={`${speed}×`}
                  selected={Math.abs(activeSpeed - speed) < 0.01}
                  disabled={busy}
                  palette={palette}
                  onPress={() => {
                    if (Math.abs(activeSpeed - speed) >= 0.01) {
                      void runMutation(
                        () => configureReading(readingLang, activeVoiceId, speed),
                        t('updated'),
                      );
                    }
                  }}
                />
              ))}
            </View>
          </View>
          <View style={{alignSelf: 'flex-start'}}>
            <ActionButton
              label={t('audioReadingReset')}
              palette={palette}
              disabled={busy}
              onPress={() => void runMutation(() => resetReading(readingLang), t('updated'))}
            />
          </View>
        </View>
      </View>

      {busy ? <ActivityIndicator color={colors.brand} /> : null}
      <Pressable
        accessibilityRole="button"
        disabled={busy}
        style={styles.refreshLink}
        onPress={() => void refresh()}
      >
        <Copy color={palette.ink} size={15} medium>
          {t('refresh')}
        </Copy>
      </Pressable>
    </View>
  );
}

const styles = StyleSheet.create({
  center: {paddingVertical: 48, alignItems: 'center', justifyContent: 'center'},
  card: {borderRadius: 16, overflow: 'hidden'},
  cardPad: {padding: 16},
  banner: {borderRadius: 12, paddingHorizontal: 14, paddingVertical: 10},
  switchRow: {
    minHeight: 64,
    paddingHorizontal: 16,
    paddingVertical: 10,
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
  },
  row: {
    minHeight: 60,
    paddingHorizontal: 16,
    paddingVertical: 10,
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
  },
  keyBlock: {padding: 16, gap: 10},
  keyHeader: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: 12,
    flexWrap: 'wrap',
  },
  input: {
    minHeight: 44,
    borderRadius: 12,
    borderWidth: StyleSheet.hairlineWidth,
    paddingHorizontal: 12,
    fontFamily: 'TakuChinese',
    fontSize: 14,
  },
  buttonRow: {flexDirection: 'row', alignItems: 'center', gap: 10},
  actionButton: {
    minHeight: 38,
    paddingHorizontal: 16,
    borderRadius: 10,
    alignItems: 'center',
    justifyContent: 'center',
  },
  chipRow: {flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  chip: {
    minHeight: 34,
    paddingHorizontal: 12,
    borderRadius: 10,
    alignItems: 'center',
    justifyContent: 'center',
  },
  refreshLink: {paddingVertical: 12, alignItems: 'center'},
});
