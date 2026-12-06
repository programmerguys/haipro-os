import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {CHAT_BACKDROPS, contrast, statusPalette} from './statusPalette.ts';
import {content, tones} from './feedTokens.ts';

const STATES = ['info', 'pending', 'error', 'review'];

test('the old feed status colours were unreadable on the dark chat (the reported "Reply updates stopped" line)', () => {
  for (const backdrop of CHAT_BACKDROPS.dark) assert.ok(contrast(tones.secondary, content[50], backdrop) < 1.5);
});

test('every status line reads at WCAG AA (4.5:1) on both chat appearances', () => {
  for (const appearance of ['light', 'dark']) for (const state of STATES) for (const backdrop of CHAT_BACKDROPS[appearance]) {
    const {text, background} = statusPalette(state, appearance);
    const ratio = contrast(text, background, backdrop);
    assert.ok(ratio >= 4.5, `${appearance} ${state} on ${backdrop}: ${ratio.toFixed(2)}`);
  }
});

test('errors use the error hues of each appearance; feed cards stay light by default', () => {
  assert.notEqual(statusPalette('error', 'dark').background, statusPalette('info', 'dark').background);
  assert.deepEqual(statusPalette('error'), statusPalette('error', 'light'));
  assert.match(statusPalette('info', 'dark').text, /^rgba\(255,255,255,/);
});

test('the chat card passes its appearance to every status line it draws', () => {
  const source = readFileSync(new URL('../components/GenUiCard.tsx', import.meta.url), 'utf8');
  const lines = source.match(/<FeedStatus [^>]*>/g) ?? [];
  const own = lines.filter(line => !line.includes('cardUpdatedBelow'));
  assert.ok(own.length >= 6);
  for (const line of own) assert.match(line, /appearance=\{statusAppearance\}/, line);
});
