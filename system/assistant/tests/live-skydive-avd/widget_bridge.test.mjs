import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  detectEngine,
  extractAndValidateHtml,
  normalizeWidgetBody,
  compileValidatedRegions,
  normalizeIconMatrix,
  extractAndStripRnIcon,
  extractHtmlIcon,
  extractRnSlots,
  extractHtmlSlots,
  clampSlotBox,
  sanitizeSlotImagesPayload,
  encodeSlotImagesFrame,
  cropSlotsFromPng,
  prepareVisionJpeg,
} from './widget_bridge.mjs';
import { execFileSync } from 'node:child_process';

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

test('normalizeIconMatrix validates 8x8 dot matrix and silently rejects invalid inputs', () => {
  const valid = '......../..####../.#....#./.#.**#../.#....#./..####../...##.../........';
  assert.equal(normalizeIconMatrix(valid), valid);
  // Tolerates spaces around delimiters, pipes, aliases
  const spaced = '........ | ..XXXX.. | .#....#. | .#.**#.. | .#....#. | ..####.. | ...##... | ........';
  assert.equal(normalizeIconMatrix(spaced), valid);
  // Rejects wrong row count, wrong col count, illegal chars, all empty
  assert.equal(normalizeIconMatrix('......../..####..'), null);
  assert.equal(normalizeIconMatrix('......./..####../.#....#./.#.**#../.#....#./..####../...##.../........'), null);
  assert.equal(normalizeIconMatrix('......../..####../.#..Z.#./.#.**#../.#....#./..####../...##.../........'), null);
  assert.equal(normalizeIconMatrix('......../......../......../......../......../......../......../........'), null);
  assert.equal(normalizeIconMatrix(''), null);
  assert.equal(normalizeIconMatrix(null), null);
});

test('extractAndStripRnIcon and extractHtmlIcon parse icons cleanly without failing compile', async () => {
  const icon = '......../..####../.#....#./.#.*..#./.#..*.#./.#....#./..####../........';
  const rnRaw = `icon: ${icon}\nwork: <View><Text>咖啡</Text></View>`;
  const stripped = extractAndStripRnIcon(rnRaw);
  assert.equal(stripped.iconMatrix, icon);
  assert.equal(stripped.text, 'work: <View><Text>咖啡</Text></View>');

  const fakeCompiler = { compile: async (src) => Buffer.from(src) };
  const compiled = await compileValidatedRegions(rnRaw, 1, {}, null, fakeCompiler, false);
  assert.equal(compiled.iconMatrix, icon);
  assert.deepEqual(Object.keys(compiled.finalMod), ['work']);

  // Invalid RN icon silently downgrades to null and still strips the line cleanly.
  const badCompiled = await compileValidatedRegions(
    'icon: bad-garbage\nwork: <View><Text>自由卡片</Text></View>',
    1,
    {},
    null,
    fakeCompiler,
    false,
  );
  assert.equal(badCompiled.iconMatrix, null);
  assert.deepEqual(Object.keys(badCompiled.finalMod), ['work']);

  // HTML first-line comment extraction + clean stripping from WebView HTML.
  const htmlRaw = `<!-- icon: ${icon} -->\n<!DOCTYPE html><html><head></head><body><canvas></canvas></body></html>`;
  assert.equal(extractHtmlIcon(htmlRaw), icon);
  const cleanHtml = extractAndValidateHtml(htmlRaw);
  assert.ok(cleanHtml.startsWith('<!DOCTYPE html>'));

  // Missing/invalid HTML comment returns null.
  assert.equal(extractHtmlIcon('<!DOCTYPE html><html><body>hi</body></html>'), null);
  assert.equal(extractHtmlIcon('<!-- icon: invalid -->\n<!DOCTYPE html><html><body>hi</body></html>'), null);

  // Saved pin preserves iconMatrix when reopening.
  const pins = [{ id: 'pin-icon', engine: 'html', iconMatrix: icon, html: '<!DOCTYPE html><html><body><canvas></canvas></body></html>' }];
  const spec = normalizeWidgetBody({ id: 'pin-icon', label: '画板', source: 'panel-pin', autoOpen: true }, pins);
  assert.equal(spec.iconMatrix, icon);
});

test('extractRnSlots and extractHtmlSlots parse semantic slots cleanly with dedupe and cap=4', () => {
  const rnRegions = {
    work: '<View><SlotImage id="egg" query="煮鸡蛋" width={64} height={64} radius={12} /><SlotImage query={"鲜虾"} id={\'shrimp\'} /><SlotImage id="egg" query="重复" /><SlotImage id="fish" query="清蒸鱼" /><SlotImage id="veg" query="西兰花" /><SlotImage id="extra" query="多余" /><SlotImage id="bad id!" query="非法" /></View>',
  };
  assert.deepEqual(extractRnSlots(rnRegions), [
    { id: 'egg', query: '煮鸡蛋' },
    { id: 'shrimp', query: '鲜虾' },
    { id: 'fish', query: '清蒸鱼' },
    { id: 'veg', query: '西兰花' },
  ]);
  assert.deepEqual(extractRnSlots({ work: '<View><Text>纯文本工具</Text></View>' }), []);

  const html = `<!DOCTYPE html><html><body>
    <img data-slot="coffee" data-query="拿铁咖啡" style="width:64px;height:64px" />
    <img data-query="牛角包" data-slot="croissant" alt="牛角包" />
    <div data-slot="salad" data-query="凯撒沙拉"></div>
    <img data-slot="coffee" data-query="重复" />
    <img data-slot="soup" alt="奶油浓汤" />
    <img data-slot="fifth" data-query="第五张应被截断" />
  </body></html>`;
  assert.deepEqual(extractHtmlSlots(html), [
    { id: 'coffee', query: '拿铁咖啡' },
    { id: 'croissant', query: '牛角包' },
    { id: 'salad', query: '凯撒沙拉' },
    { id: 'soup', query: '奶油浓汤' },
  ]);
  // Dynamic JS-rendered HTML templates declaring {id, query} objects are extracted too.
  const dynamicHtml = `<!DOCTYPE html><html><body><div id="list"></div><script>
    const items = [
      { id: 'egg', name: '溏心煮鸡蛋', query: '溏心煮鸡蛋', kcal: 143 },
      { id: 'salmon', query: '香煎三文鱼', kcal: 208 },
      { id: 'shrimp', query: '蒜香大虾', kcal: 99 },
    ];
    list.innerHTML = items.map(d => '<img data-slot="' + d.id + '" data-query="' + d.query + '" />').join('');
  </script></body></html>`;
  assert.deepEqual(extractHtmlSlots(dynamicHtml), [
    { id: 'egg', query: '溏心煮鸡蛋' },
    { id: 'salmon', query: '香煎三文鱼' },
    { id: 'shrimp', query: '蒜香大虾' },
  ]);
  // Optional comment metadata also works.
  assert.deepEqual(
    extractHtmlSlots('<!-- slots: [{"id":"a","query":"苹果"},{"id":"b","query":"香蕉"}] --><html><body></body></html>'),
    [{ id: 'a', query: '苹果' }, { id: 'b', query: '香蕉' }],
  );
  assert.deepEqual(extractHtmlSlots('<!DOCTYPE html><html><body><canvas></canvas></body></html>'), []);
});

test('clampSlotBox enforces bounds, 3% margin, and rejects invalid/degenerate boxes', () => {
  // Normal box gets 3% margin on each side relative to width/height
  assert.deepEqual(clampSlotBox([200, 100, 500, 400], 0.03), [191, 91, 509, 409]);
  // Clamps cleanly at image borders
  assert.deepEqual(clampSlotBox([-10, -5, 100, 100], 0.03), [0, 0, 103, 103]);
  assert.deepEqual(clampSlotBox([900, 900, 1050, 1020], 0.03), [897, 897, 1000, 1000]);
  // Invalid / degenerate / inverted boxes return null
  assert.equal(clampSlotBox(null), null);
  assert.equal(clampSlotBox([0, 0, 0, 0]), null);
  assert.equal(clampSlotBox([500, 100, 200, 400]), null);
  assert.equal(clampSlotBox([100, 100, 105, 300]), null);
  assert.equal(clampSlotBox([100, NaN, 400, 300]), null);
});

test('encodeSlotImagesFrame encodes -4 frame and sanitizes invalid URIs/IDs', () => {
  const validUri = 'data:image/jpeg;base64,/9j/4AAQSkZJRg==';
  const encoded = encodeSlotImagesFrame(0, 1, {
    images: {
      egg: validUri,
      bad: 'https://evil.example/a.jpg',
      'bad id': validUri,
    },
    missing: ['shrimp', 'egg', 'shrimp', 'bad id'],
  });
  assert.ok(encoded);
  assert.equal(encoded.buf.readInt32BE(0), -4);
  assert.equal(encoded.buf.readInt32BE(4), 0);
  assert.equal(encoded.buf.readInt32BE(8), 1);
  const jsonLen = encoded.buf.readInt32BE(12);
  const decoded = JSON.parse(encoded.buf.subarray(16, 16 + jsonLen).toString('utf8'));
  assert.equal(jsonLen, encoded.buf.length - 16);
  assert.deepEqual(decoded, {
    images: { egg: validUri },
    missing: ['shrimp'],
  });
  assert.equal(encoded.imageCount, 1);
  assert.equal(encoded.missingCount, 1);

  assert.equal(encodeSlotImagesFrame(0, 1, { images: {}, missing: [] }), null);
  assert.throws(() => encodeSlotImagesFrame(4, 1, { images: { a: validUri } }), /slot/i);
  assert.throws(() => encodeSlotImagesFrame(0, 0, { images: { a: validUri } }), /turn/i);

  // Pinned reopen carries cached slotImages safely.
  const pins = [{
    id: 'pin-slots',
    engine: 'rn',
    request: '早餐营养卡',
    regions: { work: '<View><SlotImage id="egg" query="煮鸡蛋" /></View>' },
    slotImages: { images: { egg: validUri }, missing: [] },
  }];
  const spec = normalizeWidgetBody({ id: 'pin-slots', label: '营养卡', source: 'panel-pin', autoOpen: true }, pins);
  assert.deepEqual(spec.initialSlotImages, { images: { egg: validUri }, missing: [] });
});

test('prepareVisionJpeg and cropSlotsFromPng produce valid compact JPEGs from PNG', async () => {
  const b64Png = execFileSync('python3', ['-c', `
import base64, io
from PIL import Image, ImageDraw
img = Image.new("RGB", (1080, 2424), (255, 255, 255))
d = ImageDraw.Draw(img)
d.ellipse([108, 485, 432, 970], fill=(255, 90, 31))
d.rectangle([600, 1400, 950, 1900], fill=(60, 180, 100))
buf = io.BytesIO()
img.save(buf, format="PNG")
print(base64.b64encode(buf.getvalue()).decode("ascii"))
`]).toString().trim();
  const pngBuf = Buffer.from(b64Png, 'base64');

  const visionJpeg = await prepareVisionJpeg(pngBuf);
  assert.equal(visionJpeg[0], 0xff);
  assert.equal(visionJpeg[1], 0xd8);
  assert.ok(visionJpeg.length > 500 && visionJpeg.length < 150 * 1024);

  const cropped = await cropSlotsFromPng(pngBuf, [
    { id: 'egg', box: clampSlotBox([200, 100, 400, 400]) },
    { id: 'leaf', box: clampSlotBox([578, 555, 784, 880]) },
  ]);
  assert.equal(Object.keys(cropped.images).length, 2);
  assert.ok(cropped.images.egg.startsWith('data:image/jpeg;base64,'));
  assert.ok(cropped.images.leaf.startsWith('data:image/jpeg;base64,'));
  assert.ok(cropped.sizes.egg > 200 && cropped.sizes.egg < 25 * 1024);
  assert.ok(cropped.sizes.leaf > 200 && cropped.sizes.leaf < 25 * 1024);
  assert.deepEqual(cropped.missing, []);
});
