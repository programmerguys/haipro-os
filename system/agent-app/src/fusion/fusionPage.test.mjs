// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {fusionPage, registerFusionPage, resetFusionPageForTest} from './fusionPage.ts';
import {conversationChatHost, minusOneChatHost} from '../chat/chatHost.ts';

test('no page is registered in FM-0, so the -1 page shows the chat alone', async () => {
  await import('./page/index.ts');
  assert.equal(fusionPage(), null);
});

test('a registered page is returned, and a later registration replaces it', () => {
  const first = () => null;
  const second = () => null;
  registerFusionPage(first);
  assert.equal(fusionPage(), first);
  registerFusionPage(second);
  assert.equal(fusionPage(), second);
  resetFusionPageForTest();
  assert.equal(fusionPage(), null);
});

test('both chat hosts keep their full chrome (bare is only for a Fusion page that asks for it)', () => {
  assert.equal(conversationChatHost(() => {}, true).chrome, 'full');
  assert.equal(minusOneChatHost(async () => {}).chrome, 'full');
  assert.equal(minusOneChatHost(async () => {}).topInset, undefined);
});

test('the bare chrome only adds conditions to AgentChatScreen', () => {
  const screen = fs.readFileSync(path.join(import.meta.dirname, '../components/AgentChatScreen.tsx'), 'utf8');
  assert.match(screen, /const bareChrome = host\.chrome === 'bare';/);
  assert.match(screen, /const stripShown = !bareChrome && stripList\.length > 0;/);
  assert.match(screen, /\{!bareChrome && <View style=\{\[styles\.header, \{top: insets\.top\}\]\}/);
});
