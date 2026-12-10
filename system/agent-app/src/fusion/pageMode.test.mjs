// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {fusionPage, registerFusionPage, resetFusionPageForTest} from './fusionPage.ts';
import {MINUS_ONE_PAGE_MODE, minusOnePage} from './pageMode.ts';

const root = fs.readFileSync(path.join(import.meta.dirname, '../minusone/MinusOneFeedRoot.tsx'), 'utf8');

test('by default the -1 page is the classic chat: FM-5 registers its page, but the switch shows none', () => {
  assert.equal(MINUS_ONE_PAGE_MODE, 'classic', '刘海 2026-12-10: keep the BOT chat -1 page, not the four-tab Fusion page');
  const FourTabs = () => null;
  registerFusionPage(FourTabs);
  try {
    assert.equal(fusionPage(), FourTabs, 'the FM-5 entry still registers (src/fusion/page/index.ts)');
    assert.equal(minusOnePage(fusionPage()), null, 'default: no page around the chat');
    assert.equal(minusOnePage(fusionPage(), 'classic'), null);
  } finally {
    resetFusionPageForTest();
  }
});

test('only an explicit `fusion` switch brings the four-tab page back', () => {
  const FourTabs = () => null;
  assert.equal(minusOnePage(FourTabs, 'fusion'), FourTabs);
  assert.equal(minusOnePage(null, 'fusion'), null, 'nothing registered: the chat alone either way');
});

test('MinusOneFeedRoot asks the switch, and with no page renders the classic chat (MinusOneChat) alone', () => {
  assert.match(root, /^import \{minusOnePage\} from '\.\.\/fusion\/pageMode';$/m);
  assert.match(root, /^const FusionPage = minusOnePage\(fusionPage\(\)\);$/m);
  assert.match(root, /\{FusionPage\n\s+\? <FusionPage chat=\{<MinusOneChat navigationBarBottom=\{navigationBarBottom\}\/>\} navigationBarBottom=\{navigationBarBottom\}\/>\n\s+: <MinusOneChat navigationBarBottom=\{navigationBarBottom\}\/>\}/);
  // The classic chat keeps its full chrome (title row, its own edge blur), not the page's bare chat.
  assert.doesNotMatch(root, /chrome: 'bare'|bareChrome/);
});
