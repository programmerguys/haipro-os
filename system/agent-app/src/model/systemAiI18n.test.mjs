import assert from 'node:assert/strict';
import test from 'node:test';
import {languageFor} from '../i18n/index.ts';
import {permissionTextFor} from '../i18n/permissions.ts';
import {systemAiTextFor} from '../i18n/systemAi.ts';

/** @type {const} */
const SCENES = [
  'assistant',
  'ime.vision',
  'screen',
  'memory.text',
  'org.agentos.assistant.text',
];

test('system AI settings copy covers both English and Chinese without empty strings', () => {
  const en = systemAiTextFor(languageFor('en-US'));
  const zh = systemAiTextFor(languageFor('zh-CN'));

  assert.equal(en('enableTitle'), 'Enable Taku AI');
  assert.equal(zh('enableTitle'), '启用 Taku AI');
  assert.equal(en('featuresTitle'), 'Features');
  assert.equal(zh('featuresTitle'), '功能路由');
  assert.equal(en('followsDefault', {model: 'gemini-4-neon'}), 'Default · gemini-4-neon');
  assert.equal(zh('followsDefault', {model: 'gemini-4-neon'}), '默认 · gemini-4-neon');

  for (const scene of SCENES) {
    assert.ok(en.scene(scene).length > 0);
    assert.ok(zh.scene(scene).length > 0);
  }
  for (const t of [en, zh]) {
    for (const key of ['featuresSubtitle', 'noModelsBody', 'selectModel', 'useDefault'])
      assert.ok(!/chatgpt|openai|openrouter|provider|服务商|模型组/i.test(t(key)), key);
  }
});

test('permission copy localizes deterministic Agent auto-review reasons', () => {
  const en = permissionTextFor('en');
  const zh = permissionTextFor('zh');
  const raw = 'Built or installed locally and declares no network access.';
  assert.equal(en.autoReason(raw), raw);
  assert.equal(zh.autoReason(raw), '本地构建或安装，且未声明网络访问权限。');
  assert.equal(zh.autoReason('Custom LLM explanation'), 'Custom LLM explanation');
});
