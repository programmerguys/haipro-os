import test from 'node:test';
import assert from 'node:assert/strict';
import {
  CHIP_CHROME_WIDTH,
  CHIP_LINE_RESERVE,
  CHIP_MAX_WIDTH,
  classifyInlineCode,
  classifyLink,
  compactEntityLabel,
  estimateLabelWidth,
  inlineChipMaxWidth,
  MARKDOWN_LIST_INDENT,
  MARKDOWN_QUOTE_INDENT,
  tokenizeInlineText,
} from './inlineEntity.ts';
import {readFileSync} from 'node:fs';
import {splitMarkdownRenderBlocks} from './markdownBlocks.ts';

const entitiesOf = (text, gitContext = false) =>
  tokenizeInlineText(text, gitContext)
    .filter(part => part.kind === 'entity')
    .map(part => part.entity);

test('classifies file names, paths, line numbers, and semantic file tones', () => {
  const cases = [
    ['agent.patch', 'diff'],
    ['changes.diff', 'diff'],
    ['src/native/Markdown.tsx', 'ts'],
    ['src/native/Markdown.tsx:42', 'ts'],
    ['src/native/Markdown.tsx:42:10', 'ts'],
    ['src/native/Markdown.tsx:42-60', 'ts'],
    ['src/native/Markdown.tsx#L10-L20', 'ts'],
    ['/Users/haipro/workspace/agent.patch', 'diff'],
    ['package.json', 'data'],
    ['config.yaml', 'data'],
    ['README.md', 'doc'],
    ['MainActivity.kt', 'jvm'],
    ['App.java', 'jvm'],
    ['styles.css', 'style'],
    ['index.html', 'style'],
    ['deploy.sh', 'systems'],
    ['schema.sql', 'systems'],
    ['Android.bp', 'generic'],
    ['Dockerfile', 'systems'],
    ['.gitignore', 'data'],
  ];
  for (const [input, expectedTone] of cases) {
    const entity = classifyInlineCode(input);
    assert.ok(entity, `expected file entity for ${input}`);
    assert.equal(entity.kind, 'file', input);
    assert.equal(entity.fileTone, expectedTone, input);
    assert.equal(entity.label, input, input);
    assert.equal(entity.mono, true, input);
  }
});

test('classifies directory paths without file extensions as folders', () => {
  for (const dir of [
    '/Users/haipro/workspace/tomorrowsee-product',
    '~/projects/renma',
    './src/markdown',
    '../shared/config',
    '/etc/nginx/',
    '/tmp/out',
  ]) {
    const entity = classifyInlineCode(dir);
    assert.ok(entity, `expected folder entity for ${dir}`);
    assert.equal(entity.kind, 'folder', dir);
    assert.equal(entity.label, dir, dir);
    assert.equal(entity.mono, true, dir);
  }
});

test('classifies web URLs, bare domains, and GitHub links accurately', () => {
  const web = classifyInlineCode('tomorrowsee.com');
  assert.equal(web?.kind, 'url');
  assert.equal(web?.url, 'https://tomorrowsee.com');

  const sub = classifyInlineCode('product.tomorrowsee.com');
  assert.equal(sub?.kind, 'url');
  assert.equal(sub?.url, 'https://product.tomorrowsee.com');

  const gh = classifyLink('haipro-os', 'https://github.com/programmerguys/haipro-os');
  assert.equal(gh?.kind, 'github');
  assert.equal(gh?.label, 'haipro-os');
  assert.equal(gh?.url, 'https://github.com/programmerguys/haipro-os');

  const prUrl = classifyLink('PR #81', 'https://github.com/programmerguys/haipro-os/pull/81');
  assert.equal(prUrl?.kind, 'git-pr');
  assert.equal(prUrl?.url, 'https://github.com/programmerguys/haipro-os/pull/81');

  const commitUrl = classifyLink('621538bf', 'https://github.com/programmerguys/haipro-os/commit/621538bf');
  assert.equal(commitUrl?.kind, 'git-commit');

  const branchUrl = classifyLink('feat/icons', 'https://github.com/programmerguys/haipro-os/tree/feat/icons');
  assert.equal(branchUrl?.kind, 'git-branch');

  // Non-web schemes never become link entities.
  assert.equal(classifyLink('click', 'javascript:alert(1)'), null);
  assert.equal(classifyLink('local', 'file:///etc/passwd'), null);
});

test('classifies Git PRs, branches, and commit SHAs', () => {
  assert.equal(classifyInlineCode('PR #81')?.kind, 'git-pr');
  assert.equal(classifyInlineCode('PR#82')?.kind, 'git-pr');

  for (const branch of [
    'origin/main',
    'upstream/main',
    'feat/markdown-t3-inline-icons',
    'fix/scroll-jump',
    'chore/bump-deps',
  ]) {
    const entity = classifyInlineCode(branch);
    assert.equal(entity?.kind, 'git-branch', branch);
  }

  for (const sha of ['621538bf', 'a1b2c3d', 'b8a1368c92f0123456789abcdef0123456789abc']) {
    const entity = classifyInlineCode(sha);
    assert.equal(entity?.kind, 'git-commit', sha);
  }
});

test('tokenizes real-world Chinese + English prose from Pixel 9 feedback cleanly', () => {
  const prose =
    '我检查了 /Users/haipro/workspace/tomorrowsee-product 目录下的 agent.patch，' +
    '以及 tomorrowsee.com 和 https://github.com/programmerguys/haipro-os/pull/81（分支 feat/markdown-t3-inline-icons，参考 PR #81 与 #82，提交 621538bf）。';
  const found = entitiesOf(prose);
  assert.deepEqual(
    found.map(e => [e.kind, e.label]),
    [
      ['folder', '/Users/haipro/workspace/tomorrowsee-product'],
      ['file', 'agent.patch'],
      ['url', 'tomorrowsee.com'],
      ['git-pr', 'github.com/programmerguys/…'],
      ['git-branch', 'feat/markdown-t3-inline-icons'],
      ['git-pr', 'PR #81'],
      ['git-pr', '#82'],
      ['git-commit', '621538bf'],
    ],
  );
  assert.equal(found[2].url, 'https://tomorrowsee.com');
  assert.equal(found[3].url, 'https://github.com/programmerguys/haipro-os/pull/81');
});

test('guards against false positives on ordinary prose, identifiers, error codes, versions, colors, and emails', () => {
  for (const nonEntity of [
    'HTTP 200',
    'REMOTE_CALL_REJECTED',
    'npm test',
    'git status',
    'const x = 1',
    'v0.4.0',
    '1.1.1',
    '2026/12/08',
    '12:30',
    '#fff',
    '#1B1B1B',
    '#123456',
    '1234567',
    '20261208',
    'defaced',
    'facade',
    '普通中文',
    'foo.bar',
    'console.log',
    'Math.max',
    'React.memo',
    'user@tomorrowsee.com',
    'TakuHeaderFace',
    'en-US',
    '/',
    '//comment',
  ]) {
    assert.equal(classifyInlineCode(nonEntity), null, `inlineCode false positive: ${nonEntity}`);
  }

  for (const plainProse of [
    '今天天气不错，排第 #1 名，色值 #123456，时间 12:30，比例 3:1。',
    '请参考桌面端/网页端、iOS/Android 和亮/暗色主题的表现。',
    '错误码 HTTP 200 和 REMOTE_CALL_REJECTED，版本号 v0.4.0，日期 2026/12/08。',
    '联系 user@tomorrowsee.com 或检查 console.log 和 foo.bar 的输出。',
    '普通数字 1234567 和英文单词 defaced 不应该被识别为 commit。',
  ]) {
    assert.deepEqual(entitiesOf(plainProse), [], `prose false positive: ${plainProse}`);
  }
});

test('splitMarkdownRenderBlocks keeps plain prose, fenced code, and tables native while upgrading entity blocks', () => {
  const plain = '这是一段普通中文回复，没有路径或链接。\n\n- 第一条\n- 第二条';
  const plainBlocks = splitMarkdownRenderBlocks(plain);
  assert.deepEqual(plainBlocks, [{kind: 'native', text: plain}]);

  const mixed = [
    '# 检查结果',
    '',
    '目录 `/Users/haipro/workspace/tomorrowsee-product` 下的 `agent.patch` 已应用。',
    '',
    '```ts',
    'const path = "/Users/haipro/workspace/tomorrowsee-product";',
    '```',
    '',
    '| 名称 | 状态 |',
    '| --- | --- |',
    '| 测试 | 通过 |',
    '',
    '其他部分没有特殊实体。',
  ].join('\n');

  const blocks = splitMarkdownRenderBlocks(mixed);
  assert.equal(blocks.length, 3);
  assert.equal(blocks[0].kind, 'native');
  assert.equal(blocks[0].text, '# 检查结果');
  assert.equal(blocks[1].kind, 'rich');
  assert.equal(blocks[1].node.type, 'paragraph');
  assert.equal(blocks[2].kind, 'native');
  assert.match(blocks[2].text, /^```ts[\s\S]*其他部分没有特殊实体。$/);
});

// --- Inline chip width bounds (Pixel 9 regression: a folder chip ran through the reply bubble's right edge) ---

// Mirrors chatTheme's assistantBubbleContentWidth: 16 dp gutters × 2, the 48 dp opposite inset, 8 dp padding × 2.
const bubbleContent = windowWidth => windowWidth - 16 * 2 - 48 - 8 * 2;

test('a chip is never wider than the block it sits in, at any nesting or screen width', () => {
  for (const windowWidth of [320, 360, 393, 411, 448, 600, 800, 1280]) {
    const content = bubbleContent(windowWidth);
    for (const indent of [0, MARKDOWN_LIST_INDENT, MARKDOWN_LIST_INDENT * 2, MARKDOWN_QUOTE_INDENT + MARKDOWN_LIST_INDENT, MARKDOWN_LIST_INDENT * 5]) {
      const available = content - indent;
      const max = inlineChipMaxWidth(available);
      assert.ok(max <= Math.max(available, 96), `${windowWidth}/${indent}: ${max} > ${available}`);
      assert.ok(max <= CHIP_MAX_WIDTH);
      // With room, the reserve for glued punctuation ("（" + chip + "）") is kept beside the chip.
      if (available - CHIP_LINE_RESERVE >= 96 && available - CHIP_LINE_RESERVE <= CHIP_MAX_WIDTH) {
        assert.equal(max, Math.floor(available - CHIP_LINE_RESERVE));
      }
    }
  }
  // Pixel 9 (411 dp): the old bound (width - 104 = 307 dp, + 4 dp margins) overflowed a list item's 283 dp line.
  const listLine = bubbleContent(411) - MARKDOWN_LIST_INDENT;
  assert.ok(inlineChipMaxWidth(listLine) + CHIP_LINE_RESERVE <= listLine);
  assert.equal(inlineChipMaxWidth(0), 96);
  assert.equal(inlineChipMaxWidth(Number.NaN), 96);
  assert.equal(inlineChipMaxWidth(50), 50, 'a tiny line takes the chip at its own width, not a clamp past it');
});

test('a long path label keeps its last directory or file name instead of losing it to a middle cut', () => {
  const folder = {kind: 'folder', label: '/Users/haipro/works/2026/projects/notes-for-tomorrows', mono: true};
  const width = 180;
  const short = compactEntityLabel(folder, width, 12.5);
  assert.ok(estimateLabelWidth(short, 12.5, true) <= width, short);
  assert.ok(short.startsWith('…/'), short);
  assert.ok(short.endsWith('notes-for-tomorrows'), short);

  const roomy = compactEntityLabel(folder, 260, 12.5);
  assert.ok(roomy.endsWith('/projects/notes-for-tomorrows'), `keeps parents that fit: ${roomy}`);
  assert.ok(estimateLabelWidth(roomy, 12.5, true) <= 260);

  const file = {kind: 'file', label: '/Users/haipro/works/src/components/AVeryLongComponentNameThatNeverEnds.tsx:42', mono: true};
  const tight = compactEntityLabel(file, 120, 12.5);
  assert.ok(estimateLabelWidth(tight, 12.5, true) <= 120, tight);
  assert.ok(tight.startsWith('…/'), tight);
  assert.ok(tight.endsWith('.tsx:42'), `keeps the extension and line: ${tight}`);
  assert.ok(tight.includes('…', 2), tight);

  const trailing = compactEntityLabel({kind: 'folder', label: '/Users/haipro/works/2026/longer-directory-name/', mono: true}, 190, 12.5);
  assert.ok(trailing.endsWith('/longer-directory-name/'), trailing);

  // Short labels and labels that fit come back untouched.
  assert.equal(compactEntityLabel({kind: 'file', label: 'package.json', mono: true}, 200, 12.5), 'package.json');
  // Non-path entities are middle-truncated within the budget.
  const url = compactEntityLabel({kind: 'url', label: 'example.com/a/very/long/path/that/keeps/going/on', mono: false}, 100, 13.5);
  assert.ok(estimateLabelWidth(url, 13.5, false) <= 100, url);
});

test('every compacted label fits its budget, including CJK names and absurdly narrow chips', () => {
  const labels = [
    '/Users/haipro/works/2026/projects/notes-for-tomorrows',
    '/Users/haipro/文档/项目资料/二〇二六年度工作计划与复盘总结',
    'src/a.ts',
    '/a',
    '/' + 'x'.repeat(300),
  ];
  for (const label of labels) {
    for (const budget of [40, 80, 160, 250]) {
      const out = compactEntityLabel({kind: 'folder', label, mono: true}, budget, 12.5);
      assert.ok(out.length > 0);
      if (estimateLabelWidth(label, 12.5, true) > budget && budget >= 40) {
        assert.ok(estimateLabelWidth(out, 12.5, true) <= Math.max(budget, estimateLabelWidth('…/…x', 12.5, true)), `${label} @${budget}: ${out}`);
      }
    }
  }
  assert.ok(estimateLabelWidth('目录', 16, false) === 32, 'wide glyphs take a full em');
});

test('chips are bounded by the real block width: renderer threads indents, the chip compacts and clips', () => {
  const blocks = readFileSync(new URL('./RichMarkdownBlocks.tsx', import.meta.url), 'utf8');
  assert.match(blocks, /available - MARKDOWN_LIST_INDENT/);
  assert.match(blocks, /available - MARKDOWN_QUOTE_INDENT/);
  assert.match(blocks, /inlineChipMaxWidth\(available\)/);
  assert.match(blocks, /contentWidth \?\? assistantBubbleContentWidth\(width\)/);
  for (const use of blocks.match(/<InlineEntityChip [^>]*\/>/g) ?? []) assert.match(use, /maxWidth=\{chipMaxWidth\}/);

  const chip = readFileSync(new URL('./InlineEntityIcons.tsx', import.meta.url), 'utf8');
  // The old guess ignored the bubble chrome and every indent.
  assert.doesNotMatch(chip, /width - 104/);
  assert.match(chip, /compactEntityLabel\(entity, maxWidth - CHIP_CHROME_WIDTH, labelSize\)/);
  assert.match(chip, /\{label\}\s*<\/Text>/);
  const chipStyle = chip.slice(chip.indexOf('    chip: {'), chip.indexOf('    defaultChip:'));
  assert.match(chipStyle, /overflow: 'hidden'/);
  assert.match(chipStyle, /minWidth: 0/);
  assert.ok(CHIP_CHROME_WIDTH >= 5 * 2 + 12.5 + 4 + 2 * 2, 'chrome budget covers padding, icon, gap and margins');

  // The bubble's width comes from one helper, and the bubble clips as the last guard.
  const surfaces = readFileSync(new URL('../chat/ChatSurfaces.tsx', import.meta.url), 'utf8');
  assert.match(surfaces, /maxWidth: assistantBubbleMaxWidth\(width\)/);
  const bubble = surfaces.slice(surfaces.indexOf('  bubble: {'), surfaces.indexOf('  quickStarts:'));
  assert.match(bubble, /overflow: 'hidden'/);
  const theme = readFileSync(new URL('../chat/chatTheme.ts', import.meta.url), 'utf8');
  assert.match(theme, /assistantBubbleMaxWidth\(windowWidth\) - chatMetrics\.bubblePadding \* 2/);

  const doc = readFileSync(new URL('../documents/DocumentMarkdownView.tsx', import.meta.url), 'utf8');
  assert.match(doc, /contentWidth=\{contentWidth\}/);
});
