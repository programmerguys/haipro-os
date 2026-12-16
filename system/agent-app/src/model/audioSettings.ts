/**
 * Typed protocol for `content://org.agentos.audio.open-access` (`method = "settings"`).
 * Action names and payload keys match `system/audio-engine/src/org/agentos/audio/AudioSettings.kt`
 * and `DictationResolver.kt` verbatim.
 */

export const AUDIO_SETTINGS_ROUTE = '/system-ai?section=audio' as const;
export const AUDIO_DICTATION_SCOPE = 'assistant-entry' as const;
export const AUDIO_DICTATION_LANGUAGES = ['system', 'zh-CN', 'en-US'] as const;
export const AUDIO_READING_LANGUAGES = ['zh-CN', 'en-US'] as const;
export const AUDIO_READING_SPEEDS = [0.75, 1.0, 1.25, 1.5] as const;

export const AUDIO_READING_VOICES: Record<AudioReadingLanguage, readonly string[]> = {
  'zh-CN': ['zh-CN-local-3', 'zh-CN-local-20', 'zh-CN-local-58', 'zh-CN-local-80', 'zh-CN-local-200'],
  'en-US': ['en-US-local-0', 'en-US-local-1'],
};

export type AudioLiveProfileId = 'gemini-live' | 'fal-grok';
export type AudioDictationLanguage = (typeof AUDIO_DICTATION_LANGUAGES)[number];
export type AudioReadingLanguage = (typeof AUDIO_READING_LANGUAGES)[number];

export type AudioReadingSettings = {
  voiceId: string;
  speed: number;
};

export type AudioFalModel = {
  id: string;
  name: string;
};

export type AudioFalSettings = {
  configured: boolean;
  masked: string | null;
  model: string;
  models: AudioFalModel[];
  realtimeAvailable: boolean;
  error: string | null;
};

export type AudioGeminiSettings = {
  configured: boolean;
  masked: string | null;
  error: string | null;
};

export type AudioLiveSettings = {
  configured: boolean;
  profileId: AudioLiveProfileId;
  gemini: AudioGeminiSettings;
};

export type AudioDictationError = {
  code: string;
  message: string;
};

export type AudioDictationBackend = {
  profileId: string;
  languages: string[];
  processing: string;
  available: boolean;
  unavailableReasons: string[];
  maxCaptureMs: number | null;
  drainTimeoutMs: number;
};

export type AudioDictationSettings = {
  primaryProfileId: string | null;
  fallbackProfileId: string | null;
  language: string | null;
  resolvedLanguage: string | null;
  isDefault: boolean;
  error: AudioDictationError | null;
  backends: AudioDictationBackend[];
};

export type AudioSettingsSnapshot = {
  enabled: boolean;
  audioEnabled: boolean;
  systemRevision: number;
  audioRevision: number;
  reading: Record<string, AudioReadingSettings>;
  dictation: Record<string, AudioDictationSettings>;
  fal: AudioFalSettings;
  live: AudioLiveSettings;
};

export type AudioSettingsCommand =
  | {action: 'read'}
  | {action: 'saveLiveKey'; key: string}
  | {action: 'removeLiveKey'}
  | {action: 'saveFalKey'; key: string}
  | {action: 'removeFalKey'}
  | {action: 'selectFalModel'; model: string}
  | {action: 'selectLiveProvider'; profileId: AudioLiveProfileId}
  | {action: 'setAudioEnabled'; enabled: boolean}
  | {action: 'configureReading'; language: string; voiceId: string; speed: number}
  | {action: 'resetReading'; language: string}
  | {
      action: 'configureDictation';
      scope: string;
      primaryProfileId: string;
      fallbackProfileId: string | null;
      language: string;
    }
  | {action: 'resetDictation'; scope: string};

export class AudioSettingsError extends Error {
  readonly code: string;

  constructor(code: string, message: string) {
    super(message);
    this.name = 'AudioSettingsError';
    this.code = code;
  }
}

function assertNonEmptyString(value: string, label: string): string {
  const trimmed = value.trim();
  if (!trimmed) {
    throw new AudioSettingsError('INVALID_ARGUMENT', `${label} cannot be empty`);
  }
  return trimmed;
}

/**
 * Serializes a typed command to the exact JSON object shape expected by `AudioSettings.decode`.
 * Credential keys are validated as non-empty and never logged.
 */
export function encodeAudioSettingsCommand(command: AudioSettingsCommand): string {
  switch (command.action) {
    case 'read':
      return JSON.stringify({action: 'read'});
    case 'saveLiveKey':
      return JSON.stringify({
        action: 'saveLiveKey',
        key: assertNonEmptyString(command.key, 'key'),
      });
    case 'removeLiveKey':
      return JSON.stringify({action: 'removeLiveKey'});
    case 'saveFalKey':
      return JSON.stringify({
        action: 'saveFalKey',
        key: assertNonEmptyString(command.key, 'key'),
      });
    case 'removeFalKey':
      return JSON.stringify({action: 'removeFalKey'});
    case 'selectFalModel':
      return JSON.stringify({
        action: 'selectFalModel',
        model: assertNonEmptyString(command.model, 'model'),
      });
    case 'selectLiveProvider':
      if (command.profileId !== 'gemini-live' && command.profileId !== 'fal-grok') {
        throw new AudioSettingsError('INVALID_ARGUMENT', 'Unsupported Live Talk provider');
      }
      return JSON.stringify({
        action: 'selectLiveProvider',
        profileId: command.profileId,
      });
    case 'setAudioEnabled':
      return JSON.stringify({
        action: 'setAudioEnabled',
        enabled: Boolean(command.enabled),
      });
    case 'configureReading':
      if (!Number.isFinite(command.speed) || command.speed <= 0) {
        throw new AudioSettingsError('INVALID_ARGUMENT', 'Invalid reading speed');
      }
      return JSON.stringify({
        action: 'configureReading',
        language: assertNonEmptyString(command.language, 'language'),
        voiceId: assertNonEmptyString(command.voiceId, 'voiceId'),
        speed: command.speed,
      });
    case 'resetReading':
      return JSON.stringify({
        action: 'resetReading',
        language: assertNonEmptyString(command.language, 'language'),
      });
    case 'configureDictation':
      return JSON.stringify({
        action: 'configureDictation',
        scope: assertNonEmptyString(command.scope, 'scope'),
        primaryProfileId: assertNonEmptyString(command.primaryProfileId, 'primaryProfileId'),
        fallbackProfileId:
          command.fallbackProfileId === null
            ? null
            : assertNonEmptyString(command.fallbackProfileId, 'fallbackProfileId'),
        language: assertNonEmptyString(command.language, 'language'),
      });
    case 'resetDictation':
      return JSON.stringify({
        action: 'resetDictation',
        scope: assertNonEmptyString(command.scope, 'scope'),
      });
  }
}

function asRecord(value: unknown): Record<string, unknown> | null {
  return value && typeof value === 'object' && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : null;
}

function asString(value: unknown, fallback = ''): string {
  return typeof value === 'string' ? value : fallback;
}

function asNullableString(value: unknown): string | null {
  return typeof value === 'string' && value.length > 0 ? value : null;
}

function asStringArray(value: unknown): string[] {
  return Array.isArray(value) ? value.filter((item): item is string => typeof item === 'string') : [];
}

function parseReading(raw: unknown): Record<string, AudioReadingSettings> {
  const obj = asRecord(raw);
  if (!obj) return {};
  const result: Record<string, AudioReadingSettings> = {};
  for (const [language, entry] of Object.entries(obj)) {
    const item = asRecord(entry);
    if (!item) continue;
    const voiceId = asString(item.voiceId);
    const speed = typeof item.speed === 'number' && Number.isFinite(item.speed) ? item.speed : 1.0;
    result[language] = {voiceId, speed};
  }
  return result;
}

function parseDictationBackend(raw: unknown): AudioDictationBackend | null {
  const obj = asRecord(raw);
  if (!obj) return null;
  const profileId = asString(obj.profileId);
  if (!profileId) return null;
  return {
    profileId,
    languages: asStringArray(obj.languages),
    processing: asString(obj.processing),
    available: Boolean(obj.available),
    unavailableReasons: asStringArray(obj.unavailableReasons),
    maxCaptureMs: typeof obj.maxCaptureMs === 'number' ? obj.maxCaptureMs : null,
    drainTimeoutMs: typeof obj.drainTimeoutMs === 'number' ? obj.drainTimeoutMs : 0,
  };
}

function parseDictation(raw: unknown): Record<string, AudioDictationSettings> {
  const obj = asRecord(raw);
  if (!obj) return {};
  const result: Record<string, AudioDictationSettings> = {};
  for (const [scope, entry] of Object.entries(obj)) {
    const item = asRecord(entry);
    if (!item) continue;
    const errObj = asRecord(item.error);
    const error = errObj
      ? {code: asString(errObj.code), message: asString(errObj.message)}
      : null;
    const backends = Array.isArray(item.backends)
      ? item.backends
          .map(parseDictationBackend)
          .filter((b): b is AudioDictationBackend => b !== null)
      : [];
    result[scope] = {
      primaryProfileId: asNullableString(item.primaryProfileId),
      fallbackProfileId: asNullableString(item.fallbackProfileId),
      language: asNullableString(item.language),
      resolvedLanguage: asNullableString(item.resolvedLanguage),
      isDefault: Boolean(item.isDefault),
      error,
      backends,
    };
  }
  return result;
}

function parseFal(raw: unknown): AudioFalSettings {
  const obj = asRecord(raw);
  const modelsRaw = Array.isArray(obj?.models) ? obj.models : [];
  const models: AudioFalModel[] = [];
  for (const entry of modelsRaw) {
    const item = asRecord(entry);
    if (!item) continue;
    const id = asString(item.id);
    if (!id) continue;
    models.push({id, name: asString(item.name, id)});
  }
  return {
    configured: Boolean(obj?.configured),
    masked: asNullableString(obj?.masked),
    model: asString(obj?.model),
    models,
    realtimeAvailable: Boolean(obj?.realtimeAvailable),
    error: asNullableString(obj?.error),
  };
}

function parseLive(raw: unknown): AudioLiveSettings {
  const obj = asRecord(raw);
  const geminiObj = asRecord(obj?.gemini);
  const rawProfile = asString(obj?.profileId);
  const profileId: AudioLiveProfileId = rawProfile === 'fal-grok' ? 'fal-grok' : 'gemini-live';
  return {
    configured: Boolean(obj?.configured),
    profileId,
    gemini: {
      configured: Boolean(geminiObj?.configured),
      masked: asNullableString(geminiObj?.masked),
      error: asNullableString(geminiObj?.error),
    },
  };
}

/**
 * Decodes the JSON envelope returned by `AudioOpenAccessProvider.call("settings", ...)`.
 * Throws `AudioSettingsError` on malformed envelopes or `{ok: false}` responses.
 */
export function decodeAudioSettingsEnvelope(rawJson: string): AudioSettingsSnapshot {
  let parsed: unknown;
  try {
    parsed = JSON.parse(rawJson);
  } catch {
    throw new AudioSettingsError('CONFIG_UNAVAILABLE', 'Malformed audio settings response');
  }
  const envelope = asRecord(parsed);
  if (!envelope || typeof envelope.ok !== 'boolean') {
    throw new AudioSettingsError('CONFIG_UNAVAILABLE', 'Malformed audio settings response');
  }
  if (!envelope.ok) {
    const code = asString(envelope.code, 'CONFIG_UNAVAILABLE');
    const message = asString(envelope.message, 'Audio settings request failed');
    throw new AudioSettingsError(code, message);
  }
  const result = asRecord(envelope.result);
  if (!result) {
    throw new AudioSettingsError('CONFIG_UNAVAILABLE', 'Missing audio settings snapshot');
  }
  return {
    enabled: Boolean(result.enabled),
    audioEnabled: Boolean(result.audioEnabled),
    systemRevision: typeof result.systemRevision === 'number' ? result.systemRevision : 0,
    audioRevision: typeof result.audioRevision === 'number' ? result.audioRevision : 0,
    reading: parseReading(result.reading),
    dictation: parseDictation(result.dictation),
    fal: parseFal(result.fal),
    live: parseLive(result.live),
  };
}
