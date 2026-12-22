import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  detectEngine,
  extractAndValidateHtml,
  normalizeWidgetBody,
  compileValidatedRegions,
} from './widget_bridge.mjs';

test('dual-engine routing sends creative/interactive apps to HTML5 and calculators to RN', () => {
  assert.equal(detectEngine({}, '绘画板', '做一个自由画板，支持选颜色和粗细'), 'html');
  assert.equal(detectEngine({}, '你画我猜', '手绘涂鸦'), 'html');
  assert.equal(detectEngine({}, '电子钢琴', '弹奏 C 大调音阶'), 'html');
  assert.equal(detectEngine({}, '贪吃蛇', '经典小游戏'), 'html');
  assert.equal(detectEngine({}, '单摆模拟', '展示物理摆动动画'), 'html');
  assert.equal(detectEngine({}, '番茄钟', '25分钟倒计时'), 'html');
  assert.equal(detectEngine({}, '咖啡配比', '粉量范围10到30克，固定1:15显示总注水量'), 'rn');
  assert.equal(detectEngine({ engine: 'html' }, '咖啡配比', '算账卡'), 'html');
  assert.equal(detectEngine({ engine: 'rn' }, '绘画板', '画板'), 'rn');
  assert.equal(
    detectEngine({ source: 'panel-pin', id: 'pin-draw' }, '工具卡', '', { engine: 'html', html: '<!DOCTYPE html><html><body>hi</body></html>' }),
    'html',
  );
});

test('extractAndValidateHtml strips fences, rejects external CDN, and keeps inline HTML', () => {
  const sample = '```html\n<!DOCTYPE html><html><head></head><body><canvas id="c"></canvas><script>console.log(1)</script></body></html>\n```';
  const cleaned = extractAndValidateHtml(sample);
  assert.ok(cleaned.startsWith('<!DOCTYPE html>'));
  assert.ok(cleaned.endsWith('</html>'));
  assert.throws(() => extractAndValidateHtml(''), /Empty/);
  assert.throws(() => extractAndValidateHtml('<html><script src="https://cdn.example.com/a.js"></script></html>'), /CDN/);
  assert.throws(() => extractAndValidateHtml('<html><link rel="stylesheet" href="https://cdn.example.com/a.css"></html>'), /CDN/);
  const wrapped = extractAndValidateHtml('<canvas id="c"></canvas>');
  assert.match(wrapped, /<!DOCTYPE html>/);
  assert.match(wrapped, /viewport/);
});

test('normalizeWidgetBody reopens pinned HTML cards from Mac pin cache', () => {
  const pins = [{ id: 'pin-1', engine: 'html', request: '自由画板', html: '<!DOCTYPE html><html><body><canvas></canvas></body></html>' }];
  const spec = normalizeWidgetBody({ id: 'pin-1', label: '绘画板', source: 'panel-pin', autoOpen: true }, pins);
  assert.equal(spec.engine, 'html');
  assert.equal(spec.pinned, true);
  assert.ok(spec.initialHtml.includes('<canvas>'));
});

test('compileValidatedRegions no longer requires Scrub or Next', async () => {
  const fakeCompiler = { compile: async (src) => Buffer.from(src) };
  const result = await compileValidatedRegions(
    'work: <View><Text>自由卡片</Text></View>',
    1,
    {},
    null,
    fakeCompiler,
    false,
  );
  assert.deepEqual(Object.keys(result.finalMod), ['work']);
});
