import test from 'node:test';
import assert from 'node:assert/strict';
import {
  classifyInlineCode,
  classifyLink,
  tokenizeInlineText,
} from './inlineEntity.ts';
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
