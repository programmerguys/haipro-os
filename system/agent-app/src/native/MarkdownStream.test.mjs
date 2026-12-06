import test from 'node:test';
import assert from 'node:assert/strict';
import {advanceMarkdown, completedMarkdownBoundary, markdownSpeechText, repairMarkdownTail} from './MarkdownStream.ts';

test('reply playback reads prose and inline code without markup, URLs, or code blocks', () => {
  const reply = '# Summary\n\nOpen [settings](https://example.test) and select `en-US`.\n\n```sh\necho debug\n```\n\n![Graph](graph.png)';
  assert.equal(markdownSpeechText(reply), 'Summary\nOpen settings and select en-US.');
});

test('freeze complete blocks with source-offset keys and retain their object identities', () => {
  const first = advanceMarkdown(undefined, '# Hello\n\n正文 first\n\nLive', true);
  assert.equal(first.frozen.map(c => c.text).join(''), '# Hello\n\n');
  const second = advanceMarkdown(first, first.raw + ' tail\n\nNext', true);
  assert.strictEqual(second.frozen[0], first.frozen[0]);
  assert.equal(second.frozen.map(c => c.text).join('') + second.raw.slice(second.offset), second.raw);
  assert.equal(second.frozen[1].id, first.tail.id);
  assert.strictEqual(advanceMarkdown(second, second.raw, true), second);
});

test('fences with empty lines stay in the active tail until their closing block is known', () => {
  for (const fence of ['```', '~~~~', '````']) {
    const raw = `${fence}typescript\nconst stars = '**';\n\nconst n = 1;\n`;
    assert.equal(completedMarkdownBoundary(raw), 0);
    assert.equal(repairMarkdownTail(raw), raw);
    const closed = `${raw}${fence}\n\nAfter\n`;
    assert.equal(closed.slice(0, completedMarkdownBoundary(closed)), `${raw}${fence}\n\n`);
  }
});

test('setext headings, loose nested lists and blockquotes are not split at blank lines', () => {
  const fixtures = [
    'Heading\n---\n',
    '1. First\n\n   - Nested\n\n2. Second\n',
    '> First\n>\n> Second\n',
    '    code\n\n    still code\n',
  ];
  for (const raw of fixtures) assert.equal(completedMarkdownBoundary(raw), 0, raw);
  assert.equal(completedMarkdownBoundary('Heading\n'), 0);
});

test('table header, separator and partial row remain one progressive native tail', () => {
  for (const raw of ['| A | B |\n', '| A | B |\n| --', '| A | B |\n| --- | --- |\n| 中 | hal']) {
    assert.equal(completedMarkdownBoundary(raw), 0);
    assert.equal(repairMarkdownTail(raw), raw);
  }
});

test('reference links and definitions retain document context', () => {
  for (const raw of ['See [guide].\n\nOther\n\n[guide]: https://example.com\n', '[guide]: https://example.com\n\nSee [guide]\n', '<div>\n\nText\n']) {
    assert.equal(completedMarkdownBoundary(raw), 0, raw);
  }
});

test('display repair closes inline syntax and keeps unfinished links noninteractive', () => {
  assert.equal(repairMarkdownTail('中英 **bold'), '中英 **bold**');
  assert.equal(repairMarkdownTail('Use `const'), 'Use `const`');
  assert.equal(repairMarkdownTail('[说明](https://exa'), '说明');
  const raw = '~~~js\nconst x = "**";\n~~~\n\n**Tail';
  assert.equal(repairMarkdownTail(raw), raw + '**');
});

test('completion without a final delta flushes exact raw with a new native key', () => {
  for (const raw of ['| A | B |\n| --- | --- |\n| 中 | final', '**unfinished', '```js\nconst x = 1;']) {
    const live = advanceMarkdown(undefined, raw, true);
    const final = advanceMarkdown(live, raw, false);
    assert.equal(final.tail.text, raw);
    assert.notEqual(final.tail.id, live.tail.id);
    assert.deepEqual(final.frozen, []);
  }
});

test('authoritative nonappend correction resets frozen chunks and generation', () => {
  const live = advanceMarkdown(undefined, '# Old\n\nBody\n\nTail', true);
  assert.ok(live.frozen.length);
  const fixed = advanceMarkdown(live, '# Corrected\n', true);
  assert.equal(fixed.generation, live.generation + 1);
  assert.deepEqual(fixed.frozen, []);
  assert.equal(fixed.raw, '# Corrected\n');
  assert.notEqual(fixed.tail.id, live.frozen[0].id);
});

test('Unicode, CRLF and item-local state preserve the authoritative source', () => {
  const raw = 'English 首帧\r\n\r\nEmoji 👩🏽‍💻 and 𠮷\r\n\r\nTail';
  const left = advanceMarkdown(undefined, raw, true);
  const right = advanceMarkdown(undefined, 'other **item', true);
  assert.equal(left.frozen.map(c => c.text).join('') + left.raw.slice(left.offset), raw);
  assert.equal(right.raw, 'other **item');
  assert.equal(right.tail.text, 'other **item**');
});

test('frozen, live and final chunks show web links as short labels and drop unsafe ones (BUG-0032)', () => {
  const url = 'https://example.com/docs/a/very/long/reference/path?utm_source=agent&x=1';
  const live = advanceMarkdown(undefined, `参考 ${url}\n\n[坏链接](javascript:alert(1)) 与 [标题](https://a.com/x y)\n`, true);
  assert.equal(live.frozen.map(c => c.text).join(''), `参考 [example.com/docs/…](<${url}>)\n\n`);
  assert.equal(live.tail.text, '坏链接 与 [标题](<https://a.com/x%20y>)\n');
  const next = advanceMarkdown(live, `${live.raw}\nMore`, true);
  assert.strictEqual(next.frozen[0], live.frozen[0]);
  const final = advanceMarkdown(next, next.raw, false);
  assert.equal(final.raw, next.raw);
  assert.equal(final.tail.text, `参考 [example.com/docs/…](<${url}>)\n\n坏链接 与 [标题](<https://a.com/x%20y>)\n\nMore`);
});

/** The visual-acceptance reply ("视觉验收 · Markdown 与长文本"): every block kind, CJK and Latin, long lines. */
const acceptance = [
  '# 排版验收 Typography', '## 中英文混排', '这是一段中文，English words，标点：“你好！” 🙂🚀。',
  '**粗体 Bold**，*斜体 Italic*，~~删除线~~，`inline_code()`。', '', '> 引用文字：中文和 English quote。', '',
  '- 无序列表一', '- 无序列表二', '  - 嵌套子项 Nested', '', '1. First ordered item', '2. 第二项', '',
  '- [x] 已完成', '- [ ] 待完成', '', '---', '',
  '| 名称 | Status | 说明 |', '| --- | --- | --- |', '| 京都 | Ready | 中文内容 |', '| Tokyo | Pending | English text |', '',
  '```javascript', 'const message = "Hello 世界";',
  'function exceptionallyLongFunctionNameForHorizontalOverflowVerification() { return "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"; }',
  'console.log(message);', '```', '',
  '[打开示例页面](https://example.org/)', 'https://example.org/visual-acceptance/abcdefghijklmnopqrstuvwxyz0123456789abcdefghijklmnopqrstuvwxyz0123456789', '',
  `换行与长段落：${'中英文混排需要自然换行、保持间距和正确显示标点。'.repeat(12)}`, '',
  `Long English paragraph: ${'A readable reply should wrap naturally within the chat bubble without hiding words beyond the right edge. '.repeat(10).trim()}`,
].join('\n');

test('a long reply of every Markdown kind streams without splitting a code block or a table, and rebuilds exactly', () => {
  const lines = acceptance.split('\n');
  const [open, close] = lines.flatMap((line, index) => line.startsWith('```') ? [index] : []);
  const tableRows = lines.flatMap((line, index) => line.startsWith('|') ? [index] : []);
  const lineAt = offset => acceptance.slice(0, offset).split('\n').length - 1;
  let stream;
  for (let end = 1; end <= acceptance.length; end += 7) {
    stream = advanceMarkdown(stream, acceptance.slice(0, end), true);
    // Every frozen boundary is a line start outside the fence and outside the table.
    const starts = [...stream.frozen.map(chunk => Number(chunk.id.split('/')[1])), stream.offset].filter(at => at > 0);
    for (const at of starts) {
      assert.equal(acceptance[at - 1], '\n', `boundary ${at} starts a line`);
      const line = lineAt(at);
      assert.ok(!(line > open && line <= close), `boundary inside the code block at line ${line}`);
      assert.ok(!(line > tableRows[0] && line <= tableRows.at(-1)), `boundary inside the table at line ${line}`);
    }
    assert.ok(stream.offset <= stream.raw.length && stream.frozen.every(chunk => chunk.text.length > 0));
  }
  // Complete: one final view of the whole reply, text untouched apart from link presentation.
  const done = advanceMarkdown(stream, acceptance, false);
  assert.deepEqual(done.frozen, []);
  assert.ok(done.tail.text.includes('```javascript') && done.tail.text.includes('| Tokyo | Pending | English text |'));
  assert.ok(done.tail.text.includes('exceptionallyLongFunctionNameForHorizontalOverflowVerification'));
  assert.equal(done.tail.text.split('\n').length, lines.length);
});

test('short replies render whole: one word, one line, and a lone list item', () => {
  for (const text of ['OK', '能。你可以直接看这几行：', '- 这是列表第一项']) {
    const done = advanceMarkdown(undefined, text, false);
    assert.deepEqual(done.frozen, []);
    assert.equal(done.tail.text, text);
    const live = advanceMarkdown(undefined, text, true);
    assert.equal(live.frozen.map(chunk => chunk.text).join('') + live.tail.text, text);
  }
});

test('reply playback skips inline micro-buttons but keeps the sentence they end', () => {
  assert.equal(markdownSpeechText('要不要顺手整理周报？ [btn!:要](prompt:整理周报) [btn:不要](prompt:先不)\n\n下一段。'), '要不要顺手整理周报？\n下一段。');
  assert.equal(markdownSpeechText('示例 `[btn:A](prompt:a)`'), '示例 [btn:A](prompt:a)');
});
