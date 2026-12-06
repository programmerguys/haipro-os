import test from 'node:test';
import assert from 'node:assert/strict';
import {
  MAX_INLINE_BUTTONS, PromptLatch, codeMask, hideUnfinishedButton, parseInlineButtonTarget, pressPrompt,
  safeButtonUrl, splitInlineButtons,
} from './inlineButtons.ts';

const rows = segments => segments.filter(s => s.kind === 'buttons').map(s => s.buttons.map(b => [b.style, b.label, b.target]));
const prose = segments => segments.filter(s => s.kind === 'markdown').map(s => s.text);

test('a reply without buttons stays one unchanged Markdown run', () => {
  const text = '# Title\n\nSee [docs](https://example.org) and `code`.';
  assert.deepEqual(splitInlineButtons(text), [{kind: 'markdown', text}]);
  assert.deepEqual(splitInlineButtons(''), []);
});

test('primary and secondary buttons: a trailing run leaves the prose and forms one row', () => {
  const segments = splitInlineButtons('要不要顺手把周报也整理了？ [btn!:要](prompt:顺手整理本周周报并发我) [btn:不要](prompt:暂不整理)');
  assert.deepEqual(prose(segments), ['要不要顺手把周报也整理了？']);
  assert.deepEqual(rows(segments), [[
    ['primary', '要', {kind: 'prompt', prompt: '顺手整理本周周报并发我'}],
    ['secondary', '不要', {kind: 'prompt', prompt: '暂不整理'}],
  ]]);
  assert.equal(segments.at(-1).kind, 'buttons');
});

test('https and http links become buttons; an empty prompt sends the label', () => {
  assert.deepEqual(parseInlineButtonTarget('https://example.org/a?b=1#c', 'Open'), {kind: 'url', url: 'https://example.org/a?b=1#c'});
  assert.deepEqual(parseInlineButtonTarget('http://example.org:8080/x', 'Open'), {kind: 'url', url: 'http://example.org:8080/x'});
  assert.deepEqual(parseInlineButtonTarget('<https://example.org/a>', 'Open'), {kind: 'url', url: 'https://example.org/a'});
  assert.deepEqual(parseInlineButtonTarget('prompt:', '选 A'), {kind: 'prompt', prompt: '选 A'});
  assert.deepEqual(parseInlineButtonTarget('PROMPT: 选方案 B ', 'B'), {kind: 'prompt', prompt: '选方案 B'});
  // Parentheses inside a target are balanced, as in Markdown links.
  assert.deepEqual(rows(splitInlineButtons('[btn:Wiki](https://example.org/wiki/A_(b))')), [[['secondary', 'Wiki', {kind: 'url', url: 'https://example.org/wiki/A_(b)'}]]]);
});

test('dangerous schemes and malformed addresses never become buttons, only words', () => {
  for (const target of ['javascript:alert(1)', 'JavaScript:alert(1)', 'data:text/html,x', 'intent://x#Intent;end', 'file:///sdcard/a',
    'content://x', 'taku://open', 'mailto:a@example.org', '//example.org', 'https://user:pw@example.org/', 'https://', 'https://exa mple.org',
    `https://example.org/${'a'.repeat(2100)}`, ' javascript:https://example.org']) {
    assert.equal(parseInlineButtonTarget(target, 'x'), null, target);
  }
  assert.equal(safeButtonUrl('https://example.org/\u0000'), null);
  const segments = splitInlineButtons('点这里 [btn!:运行](javascript:alert(1))');
  assert.deepEqual(rows(segments), []);
  assert.deepEqual(prose(segments), ['点这里 运行']);
});

test('buttons inside inline code or fenced code stay literal text', () => {
  const text = 'Write `[btn:A](prompt:a)` like this:\n\n```md\n[btn!:B](https://example.org)\n```\n\n~~~\n[btn:C](prompt:c)\n~~~';
  assert.deepEqual(splitInlineButtons(text), [{kind: 'markdown', text}]);
  const mixed = splitInlineButtons('Syntax `[btn:x](prompt:x)` then [btn:Real](prompt:real)');
  assert.deepEqual(rows(mixed), [[['secondary', 'Real', {kind: 'prompt', prompt: 'real'}]]]);
  assert.deepEqual(prose(mixed), ['Syntax `[btn:x](prompt:x)` then']);
  // An escaped bracket is literal too.
  assert.deepEqual(rows(splitInlineButtons('\\[btn:x](prompt:x)')), []);
});

test('each paragraph keeps its own row, placed right after it', () => {
  const segments = splitInlineButtons('选哪个？\n[btn!:A](prompt:选A) [btn:B](prompt:选B)\n\n详情见文档。 [btn:打开](https://example.org/doc)\n\n结束。');
  assert.deepEqual(segments.map(s => s.kind), ['markdown', 'buttons', 'markdown', 'buttons', 'markdown']);
  assert.deepEqual(prose(segments).map(t => t.trim()), ['选哪个？', '详情见文档。', '结束。']);
  assert.deepEqual(rows(segments).map(r => r.length), [2, 1]);
});

test('a button mid-sentence keeps its words in the prose and still joins the row', () => {
  const segments = splitInlineButtons('先 [btn:看日程](prompt:看今天日程) 再决定。');
  assert.deepEqual(prose(segments), ['先 看日程 再决定。']);
  assert.deepEqual(rows(segments), [[['secondary', '看日程', {kind: 'prompt', prompt: '看今天日程'}]]]);
});

test('three buttons in a row render side by side as one segment; extra buttons beyond the cap keep words', () => {
  const three = splitInlineButtons('[btn!:一](prompt:1) [btn:二](prompt:2) [btn:三](https://example.org)');
  assert.deepEqual(three.map(s => s.kind), ['buttons']);
  assert.equal(three[0].buttons.length, 3);
  assert.equal(new Set(three[0].buttons.map(b => b.key)).size, 3);
  const many = splitInlineButtons(Array.from({length: MAX_INLINE_BUTTONS + 2}, (_, i) => `[btn:b${i}](prompt:${i})`).join(' '));
  assert.equal(rows(many)[0].length, MAX_INLINE_BUTTONS);
  assert.deepEqual(prose(many), [`b${MAX_INLINE_BUTTONS} b${MAX_INLINE_BUTTONS + 1}`]);
});

test('streaming holds back an unfinished button at the end instead of showing half its syntax', () => {
  for (const tail of ['[', '[b', '[bt', '[btn', '[btn!', '[btn:', '[btn!:确', '[btn!:确认]', '[btn!:确认](', '[btn!:确认](prompt:帮我', '[btn:看](https://example.org/a(b']) {
    assert.equal(hideUnfinishedButton(`好的。 ${tail}`), '好的。', tail);
    assert.deepEqual(splitInlineButtons(`好的。 ${tail}`, true), [{kind: 'markdown', text: '好的。'}], tail);
  }
  // Finished replies are never trimmed, and ordinary links are untouched once they diverge.
  assert.deepEqual(splitInlineButtons('好的 [btn', false), [{kind: 'markdown', text: '好的 [btn'}]);
  assert.equal(hideUnfinishedButton('see [docs](https://ex'), 'see [docs](https://ex');
  // A complete button followed by an unfinished one keeps the first.
  const streaming = splitInlineButtons('要吗？ [btn!:要](prompt:要) [btn:不', true);
  assert.deepEqual(prose(streaming), ['要吗？']);
  assert.deepEqual(rows(streaming).map(r => r.map(b => b[1])), [['要']]);
  // An unclosed code span or fence while streaming is code, not a pending button.
  assert.equal(hideUnfinishedButton('use `[btn:'), 'use `[btn:');
  assert.equal(hideUnfinishedButton('```\n[btn:'), '```\n[btn:');
});

test('button keys stay stable as a reply streams on', () => {
  const first = splitInlineButtons('要吗？ [btn!:要](prompt:要)', true);
  const later = splitInlineButtons('要吗？ [btn!:要](prompt:要)\n\n还有一件事', true);
  assert.equal(first.find(s => s.kind === 'buttons').buttons[0].key, later.find(s => s.kind === 'buttons').buttons[0].key);
});

test('code mask covers fences (an unclosed one to the end) and matched spans', () => {
  const text = 'a `b` c\n```\nx\n';
  const mask = codeMask(text);
  assert.equal(mask[text.indexOf('b')], 1);
  assert.equal(mask[text.indexOf('c')], 0);
  assert.equal(mask[text.indexOf('x')], 1);
});

test('a prompt tap sends once: double taps are ignored, a failure allows a retry', async () => {
  const latch = new PromptLatch();
  const sent = [];
  let release;
  const send = prompt => new Promise(resolve => { sent.push(prompt); release = resolve; });
  const first = pressPrompt(latch, 'm1#0', '顺手整理周报', send);
  assert.equal(latch.state('m1#0'), 'sending');
  assert.equal(await pressPrompt(latch, 'm1#0', '顺手整理周报', send), 'sending');
  release(true);
  assert.equal(await first, 'sent');
  assert.equal(await pressPrompt(latch, 'm1#0', '顺手整理周报', send), 'sent');
  assert.deepEqual(sent, ['顺手整理周报']);

  assert.equal(await pressPrompt(latch, 'm1#1', 'x', () => false), 'idle');
  assert.equal(await pressPrompt(latch, 'm1#1', 'x', () => { throw new Error('offline'); }), 'idle');
  assert.equal(await pressPrompt(latch, 'm1#1', 'x', async () => true), 'sent');
});
