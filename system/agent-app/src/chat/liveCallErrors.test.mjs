import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {CALL_ERRORS, callErrorText} from './liveCallErrors.ts';

const sheet = readFileSync(new URL('./LiveVisionCallSheet.tsx', import.meta.url), 'utf8');
const engine = readFileSync(new URL('../../../audio-engine/src/org/agentos/audio/GeminiLiveProtocol.kt', import.meta.url), 'utf8');

test('a failed call names the real cause with the provider words, not a bare "Connection failed"', () => {
  assert.deepEqual(callErrorText('PROVIDER_AUTH_FAILED', 'WebSocket 1007: API key not valid. Please pass a valid API key.', 'en'), {
    message: 'The provider refused the API key. Check or replace it in Audio settings.',
    detail: 'WebSocket 1007: API key not valid. Please pass a valid API key. · PROVIDER_AUTH_FAILED',
  });
  assert.equal(callErrorText('NETWORK_TLS_FAILED', null, 'zh').message, '安全连接失败，可能被代理拦截。');
  assert.equal(callErrorText('NETWORK_TLS_FAILED', null, 'zh').detail, 'NETWORK_TLS_FAILED');
  // Unknown codes still say something exact.
  assert.deepEqual(callErrorText('SOMETHING_NEW', 'HTTP 418', 'en'), {message: 'SOMETHING_NEW', detail: 'HTTP 418'});
  assert.equal(callErrorText(null, 'x', 'en'), null);
  assert.ok(callErrorText('NETWORK_FAILED', 'y'.repeat(900), 'en').detail.length <= 300 + ' · NETWORK_FAILED'.length);
});

test('every code the Gemini Live classifier can produce has an English and a Chinese reason', () => {
  const produced = new Set([...engine.matchAll(/"((?:PROVIDER|NETWORK)_[A-Z_]+)"/g)].map(m => m[1]));
  assert.ok(produced.size >= 9, [...produced].join());
  for (const code of produced) {
    assert.ok(CALL_ERRORS[code], `missing reason for ${code}`);
    assert.ok(CALL_ERRORS[code][0] && /[一-鿿]/.test(CALL_ERRORS[code][1]), code);
  }
});

test('the call screen shows the reason card only for a failed or dropped call', () => {
  assert.match(sheet, /const failure = callErrorText\(voice\?\.error, voice\?\.errorDetail, language\);/);
  assert.match(sheet, /\{!!failure && \(phase === 'failed' \|\| phase === 'disconnected'\) && \(\s*<View testID="live-call-error"/);
  assert.match(sheet, /testID="live-call-error-detail" selectable/);
});
