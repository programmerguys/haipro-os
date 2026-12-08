import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {
  AUDIO_DICTATION_SCOPE,
  AUDIO_SETTINGS_ROUTE,
  AudioSettingsError,
  decodeAudioSettingsEnvelope,
  encodeAudioSettingsCommand,
} from './audioSettings.ts';
import {SYSTEM_AI_KEYS, systemAiTextFor} from '../i18n/systemAi.ts';

test('encodeAudioSettingsCommand matches AudioSettings.kt actions and exact field sets', () => {
  assert.deepEqual(JSON.parse(encodeAudioSettingsCommand({action: 'read'})), {action: 'read'});
  assert.deepEqual(
    JSON.parse(encodeAudioSettingsCommand({action: 'saveLiveKey', key: '  test-gemini-key  '})),
    {action: 'saveLiveKey', key: 'test-gemini-key'},
  );
  assert.deepEqual(JSON.parse(encodeAudioSettingsCommand({action: 'removeLiveKey'})), {
    action: 'removeLiveKey',
  });
  assert.deepEqual(
    JSON.parse(encodeAudioSettingsCommand({action: 'saveFalKey', key: 'test-fal-key'})),
    {action: 'saveFalKey', key: 'test-fal-key'},
  );
  assert.deepEqual(JSON.parse(encodeAudioSettingsCommand({action: 'removeFalKey'})), {
    action: 'removeFalKey',
  });
  assert.deepEqual(
    JSON.parse(encodeAudioSettingsCommand({action: 'selectFalModel', model: 'grok'})),
    {action: 'selectFalModel', model: 'grok'},
  );
  assert.deepEqual(
    JSON.parse(encodeAudioSettingsCommand({action: 'selectLiveProvider', profileId: 'gemini-live'})),
    {action: 'selectLiveProvider', profileId: 'gemini-live'},
  );
  assert.deepEqual(
    JSON.parse(encodeAudioSettingsCommand({action: 'selectLiveProvider', profileId: 'fal-grok'})),
    {action: 'selectLiveProvider', profileId: 'fal-grok'},
  );
  assert.deepEqual(
    JSON.parse(encodeAudioSettingsCommand({action: 'setAudioEnabled', enabled: true})),
    {action: 'setAudioEnabled', enabled: true},
  );
  assert.deepEqual(
    JSON.parse(
      encodeAudioSettingsCommand({
        action: 'configureReading',
        language: 'zh-CN',
        voiceId: 'zh-CN-local-3',
        speed: 1.25,
      }),
    ),
    {action: 'configureReading', language: 'zh-CN', voiceId: 'zh-CN-local-3', speed: 1.25},
  );
  assert.deepEqual(
    JSON.parse(encodeAudioSettingsCommand({action: 'resetReading', language: 'en-US'})),
    {action: 'resetReading', language: 'en-US'},
  );
  assert.deepEqual(
    JSON.parse(
      encodeAudioSettingsCommand({
        action: 'configureDictation',
        scope: AUDIO_DICTATION_SCOPE,
        primaryProfileId: 'zipformer',
        fallbackProfileId: null,
        language: 'system',
      }),
    ),
    {
      action: 'configureDictation',
      scope: 'assistant-entry',
      primaryProfileId: 'zipformer',
      fallbackProfileId: null,
      language: 'system',
    },
  );
  assert.deepEqual(
    JSON.parse(
      encodeAudioSettingsCommand({action: 'resetDictation', scope: AUDIO_DICTATION_SCOPE}),
    ),
    {action: 'resetDictation', scope: 'assistant-entry'},
  );
});

test('encodeAudioSettingsCommand rejects empty keys and invalid arguments', () => {
  assert.throws(
    () => encodeAudioSettingsCommand({action: 'saveLiveKey', key: '   '}),
    error => error instanceof AudioSettingsError && error.code === 'INVALID_ARGUMENT',
  );
  assert.throws(
    () => encodeAudioSettingsCommand({action: 'saveFalKey', key: ''}),
    error => error instanceof AudioSettingsError && error.code === 'INVALID_ARGUMENT',
  );
  assert.throws(
    () =>
      encodeAudioSettingsCommand({
        action: 'configureReading',
        language: 'zh-CN',
        voiceId: 'zh-CN-local-3',
        speed: 0,
      }),
    error => error instanceof AudioSettingsError && error.code === 'INVALID_ARGUMENT',
  );
});

test('decodeAudioSettingsEnvelope parses a full AudioSettingsSnapshot response', () => {
  const payload = JSON.stringify({
    ok: true,
    result: {
      enabled: true,
      audioEnabled: true,
      systemRevision: 4,
      audioRevision: 12,
      reading: {
        'zh-CN': {voiceId: 'zh-CN-local-3', speed: 1.0},
        'en-US': {voiceId: 'en-US-local-0', speed: 1.25},
      },
      dictation: {
        'assistant-entry': {
          primaryProfileId: 'zipformer',
          fallbackProfileId: null,
          language: 'system',
          resolvedLanguage: 'zh-CN',
          isDefault: true,
          error: null,
          backends: [
            {
              profileId: 'zipformer',
              languages: ['zh-CN', 'en-US'],
              processing: 'local',
              available: true,
              unavailableReasons: [],
              maxCaptureMs: 60000,
              drainTimeoutMs: 2500,
            },
          ],
        },
      },
      fal: {
        configured: true,
        masked: 'fal_****9876',
        model: 'grok',
        models: [{id: 'grok', name: 'Grok Voice'}],
        realtimeAvailable: false,
        error: null,
      },
      live: {
        configured: true,
        profileId: 'gemini-live',
        gemini: {
          configured: true,
          masked: 'AIza****1234',
          error: null,
        },
      },
    },
  });

  const snapshot = decodeAudioSettingsEnvelope(payload);
  assert.equal(snapshot.enabled, true);
  assert.equal(snapshot.audioEnabled, true);
  assert.equal(snapshot.systemRevision, 4);
  assert.equal(snapshot.audioRevision, 12);
  assert.equal(snapshot.live.profileId, 'gemini-live');
  assert.equal(snapshot.live.gemini.configured, true);
  assert.equal(snapshot.live.gemini.masked, 'AIza****1234');
  assert.equal(snapshot.fal.configured, true);
  assert.equal(snapshot.fal.masked, 'fal_****9876');
  assert.equal(snapshot.fal.models.length, 1);
  assert.equal(snapshot.reading['zh-CN']?.voiceId, 'zh-CN-local-3');
  assert.equal(snapshot.dictation['assistant-entry']?.primaryProfileId, 'zipformer');
  assert.equal(snapshot.dictation['assistant-entry']?.backends[0]?.available, true);
});

test('decodeAudioSettingsEnvelope surfaces structured errors and rejects malformed envelopes', () => {
  assert.throws(
    () =>
      decodeAudioSettingsEnvelope(
        JSON.stringify({
          ok: false,
          code: 'PERMISSION_DENIED',
          message: 'Voice credential changes require Taku Audio settings',
        }),
      ),
    error =>
      error instanceof AudioSettingsError &&
      error.code === 'PERMISSION_DENIED' &&
      error.message.includes('Taku Audio'),
  );
  assert.throws(
    () => decodeAudioSettingsEnvelope('not-json'),
    error => error instanceof AudioSettingsError && error.code === 'CONFIG_UNAVAILABLE',
  );
  assert.throws(
    () => decodeAudioSettingsEnvelope(JSON.stringify({ok: true})),
    error => error instanceof AudioSettingsError && error.code === 'CONFIG_UNAVAILABLE',
  );
});

test('systemAi i18n copy is complete and placeholder-consistent in English and Chinese', () => {
  const en = systemAiTextFor('en');
  const zh = systemAiTextFor('zh');
  const placeholders = (text) => [...text.matchAll(/\{[a-zA-Z0-9_]+\}/g)].map(m => m[0]).sort();

  for (const key of SYSTEM_AI_KEYS) {
    const enValue = en(key);
    const zhValue = zh(key);
    assert.equal(typeof enValue, 'string', `missing en key: ${key}`);
    assert.equal(typeof zhValue, 'string', `missing zh key: ${key}`);
    assert.ok(enValue.trim().length > 0, `empty en key: ${key}`);
    assert.ok(zhValue.trim().length > 0, `empty zh key: ${key}`);
    assert.deepEqual(
      placeholders(zhValue),
      placeholders(enValue),
      `placeholder mismatch for key: ${key}`,
    );
  }
});

test('native bridge, routing, and in-app audio settings honor security and navigation contracts', () => {
  const voiceModule = readFileSync(
    new URL(
      '../../modules/taku-home/android/src/main/java/org/agentos/agent/home/TakuVoiceModule.kt',
      import.meta.url,
    ),
    'utf8',
  );
  const voiceTs = readFileSync(new URL('../native/voice.ts', import.meta.url), 'utf8');
  const systemAi = readFileSync(new URL('../app/system-ai.tsx', import.meta.url), 'utf8');
  const audioSection = readFileSync(
    new URL('../settings/AudioSettingsSection.tsx', import.meta.url),
    'utf8',
  );

  assert.equal(AUDIO_SETTINGS_ROUTE, '/system-ai?section=audio');
  assert.match(voiceModule, /AsyncFunction\("callAudioSettings"\)/);
  assert.match(voiceModule, /content:\/\/org\.agentos\.audio\.open-access/);
  assert.doesNotMatch(voiceModule, /Log\.[dvie]\([^)]*commandJson/);

  assert.match(voiceTs, /export async function openAudioSettings\(\)/);
  assert.match(voiceTs, /router\.push\(AUDIO_SETTINGS_ROUTE\)/);
  assert.doesNotMatch(voiceTs, /nativeModule\.openSettings\(\)/);

  assert.match(systemAi, /type Section = "connection" \| "account" \| "audio"/);
  assert.match(systemAi, /onPress=\{\(\) => setSection\("audio"\)\}/);
  assert.doesNotMatch(systemAi, /openFeature\("audio"\)/);

  assert.match(audioSection, /holdSecureScreen\(\)/);
  assert.match(audioSection, /secureTextEntry/);
  assert.doesNotMatch(audioSection, /console\.(log|info|warn|error|debug)/);
});
