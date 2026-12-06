import assert from 'node:assert/strict';
import test from 'node:test';
import {turnError, turnErrorKey, turnErrorKind} from './turnError.ts';

// A long model error with a catalog and a loopback URL, as an ACP session may report it.
const unknownModel = 'AGY_MODEL_UNAVAILABLE: unknown model "gemini-4-neon-preview"; the session offers '
  + 'gemini-4-neon, gemini-4-pro, gemini-3.8-flash, gemini-3.8-flash-lite, gemini-3.5-pro, gemini-3.5-flash, '
  + 'gemini-embedding-2, gemini-live-2, url: http://127.0.0.1:8123/v1/sessions/prompt';

test('a long gateway error becomes a short localized summary with the full text as details', () => {
  for (const zh of [false, true]) {
    const view = turnError(unknownModel, zh);
    assert.equal(view.kind, 'model');
    assert.equal(view.detail, unknownModel);
    assert.ok(!view.summary.includes('127.0.0.1') && !view.summary.includes('gemini-4-pro'), view.summary);
    assert.ok(view.summary.length < 80, view.summary);
  }
  assert.match(turnError(unknownModel, true).summary, /模型/);
});

test('every summary fits the banner', () => {
  const samples = [unknownModel, '401 Unauthorized', '429 Too Many Requests', 'maximum context length', 'connection refused', '502 Bad Gateway', 'x'.repeat(200)];
  for (const sample of samples) for (const zh of [false, true]) {
    const {summary} = turnError(sample, zh);
    assert.ok(summary.length <= (zh ? 32 : 80), summary);
  }
});

test('common provider failures are recognized', () => {
  assert.equal(turnErrorKind('unexpected status 401 Unauthorized: invalid_api_key'), 'auth');
  assert.equal(turnErrorKind('unexpected status 429 Too Many Requests'), 'rateLimit');
  assert.equal(turnErrorKind('This model maximum context length is 128000 tokens'), 'context');
  assert.equal(turnErrorKind('error sending request: connection refused (os error 111)'), 'network');
  assert.equal(turnErrorKind('unexpected status 502 Bad Gateway'), 'server');
  assert.equal(turnErrorKind('stream disconnected before completion'), 'network');
  assert.equal(turnErrorKind('The address was redacted'), 'other');
});

test('a short plain error keeps its own wording and has no details', () => {
  const text = 'The conversation was interrupted. Check the results of any actions.';
  assert.deepEqual(turnError(text, true), {kind: 'other', summary: text, detail: ''});
});

test('a long or URL-bearing unknown error is summarized and kept as details', () => {
  const withUrl = 'request failed, url: http://127.0.0.1:8123/v1/sessions/prompt';
  const view = turnError(withUrl, false);
  assert.equal(view.kind, 'other');
  assert.equal(view.detail, withUrl);
  assert.ok(!view.summary.includes('http'));
  assert.equal(turnError('x'.repeat(200), false).detail, 'x'.repeat(200));
});

test('a dismissed error stays dismissed across refreshes until a new turn fails', () => {
  const dismissed = turnErrorKey('thread-1', ['turn-1', 'turn-2'], unknownModel);
  assert.equal(turnErrorKey('thread-1', ['turn-1', 'turn-2'], unknownModel), dismissed, 'a refresh reads the same error');
  assert.notEqual(turnErrorKey('thread-1', ['turn-1', 'turn-2', 'turn-3'], unknownModel), dismissed, 'a new failure shows again');
  assert.notEqual(turnErrorKey('thread-2', ['turn-1', 'turn-2'], unknownModel), dismissed, 'another conversation is separate');
  assert.equal(turnErrorKey('thread-1', ['turn-1'], ''), '', 'no error, nothing to dismiss');
});
