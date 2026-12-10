// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {fusionPage, registerFusionPage, resetFusionPageForTest} from './fusionPage.ts';
import {conversationChatHost, minusOneChatHost} from '../chat/chatHost.ts';

test('nothing registers a page until the -1 page loads FM-5\'s entry, which registers one', () => {
  // The registry itself starts empty: importing fusionPage.ts alone (the conversation Activity does not) shows no page.
  assert.equal(fusionPage(), null);
  // FM-5: src/fusion/page/index.ts, the module MinusOneFeedRoot imports, registers the page. (It imports React Native
  // components, so a node test reads it instead of loading it.)
  const entry = fs.readFileSync(path.join(import.meta.dirname, 'page/index.ts'), 'utf8');
  assert.match(entry, /registerFusionPage\(FusionPage\);/);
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
