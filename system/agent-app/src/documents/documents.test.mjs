import test from 'node:test';
import assert from 'node:assert/strict';
import {
  dispatchFileEntityOpen,
  fileExtensionOf,
  fileNameOf,
  formatByteSize,
  formatLineRange,
  isLineHighlighted,
  parseDocumentTarget,
  resolveDocumentPath,
} from './documentTarget.ts';
import {
  binaryCategoryOf,
  classifyDocumentFormat,
  detectCodeLanguage,
  documentBadgeLabel,
  inferMimeType,
} from './documentFormat.ts';
import {tokenizeCodeLines} from './codeHighlighter.ts';
import {
  buildImageUri,
  classifyDocumentError,
  DocumentReadError,
  normalizeDocumentResponse,
  readDocumentWithGateway,
} from './documentClientCore.ts';
import {documentTextFor, documentTranslate} from './documentI18n.ts';
import {classifyInlineCode, tokenizeInlineText} from '../markdown/inlineEntity.ts';
import {isGatewayRead} from '../native/gatewayLoad.ts';

test('parses :line, :line:col, :start-end, #L10, and #L10-L20 targets', () => {
  assert.deepEqual(parseDocumentTarget('src/App.tsx'), {
    path: 'src/App.tsx',
    raw: 'src/App.tsx',
  });
  assert.deepEqual(parseDocumentTarget('src/App.tsx:42'), {
    path: 'src/App.tsx',
    line: 42,
    raw: 'src/App.tsx:42',
  });
  assert.deepEqual(parseDocumentTarget('src/App.tsx:42:10'), {
    path: 'src/App.tsx',
    line: 42,
    column: 10,
    raw: 'src/App.tsx:42:10',
  });
  assert.deepEqual(parseDocumentTarget('src/App.tsx:10-20'), {
    path: 'src/App.tsx',
    line: 10,
    endLine: 20,
    raw: 'src/App.tsx:10-20',
  });
  assert.deepEqual(parseDocumentTarget('/Users/haipro/doc.md#L10'), {
    path: '/Users/haipro/doc.md',
    line: 10,
    raw: '/Users/haipro/doc.md#L10',
  });
  assert.deepEqual(parseDocumentTarget('/Users/haipro/doc.md#L10-L20'), {
    path: '/Users/haipro/doc.md',
    line: 10,
    endLine: 20,
    raw: '/Users/haipro/doc.md#L10-L20',
  });
  // Reversed range is normalized
  assert.deepEqual(parseDocumentTarget('src/App.tsx#L25-L12'), {
    path: 'src/App.tsx',
    line: 12,
    endLine: 25,
    raw: 'src/App.tsx#L25-L12',
  });

  assert.equal(formatLineRange(10), 'L10');
  assert.equal(formatLineRange(10, 20), 'L10–L20');
  assert.equal(formatLineRange(undefined), '');
  assert.equal(isLineHighlighted(15, 10, 20), true);
  assert.equal(isLineHighlighted(9, 10, 20), false);
  assert.equal(isLineHighlighted(21, 10, 20), false);
  assert.equal(isLineHighlighted(42, 42), true);
});

test('resolves relative paths against defaultCwd while preserving absolute and URI paths', () => {
  assert.equal(resolveDocumentPath('src/chat/Bot.tsx', '/Users/haipro/haipro-os'), '/Users/haipro/haipro-os/src/chat/Bot.tsx');
  assert.equal(resolveDocumentPath('./README.md', '/Users/haipro/haipro-os/'), '/Users/haipro/haipro-os/README.md');
  assert.equal(resolveDocumentPath('/etc/hosts', '/Users/haipro/haipro-os'), '/etc/hosts');
  assert.equal(resolveDocumentPath('~/notes.md', '/Users/haipro/haipro-os'), '~/notes.md');
  assert.equal(resolveDocumentPath('file:///sdcard/a.pdf', '/Users/haipro/haipro-os'), 'file:///sdcard/a.pdf');
  assert.equal(fileNameOf('/Users/haipro/docs/spec.md'), 'spec.md');
  assert.equal(fileExtensionOf('/Users/haipro/docs/spec.MD'), 'md');
  assert.equal(formatByteSize(512), '512 B');
  assert.equal(formatByteSize(1536), '1.5 KB');
  assert.equal(formatByteSize(2 * 1024 * 1024), '2.0 MB');
});

test('classifies Markdown, Code, Diff, Image, PDF/Office, and Binary formats accurately', () => {
  assert.equal(classifyDocumentFormat('README.md'), 'markdown');
  assert.equal(classifyDocumentFormat('notes.mdx'), 'markdown');
  assert.equal(classifyDocumentFormat('untitled', 'text/markdown; charset=utf-8'), 'markdown');

  assert.equal(classifyDocumentFormat('changes.patch'), 'diff');
  assert.equal(classifyDocumentFormat('fix.diff'), 'diff');
  assert.equal(classifyDocumentFormat('blob', 'text/x-diff'), 'diff');

  assert.equal(classifyDocumentFormat('src/App.tsx'), 'code');
  assert.equal(classifyDocumentFormat('package.json'), 'code');
  assert.equal(classifyDocumentFormat('config.yaml'), 'code');
  assert.equal(classifyDocumentFormat('server.log'), 'code');
  assert.equal(classifyDocumentFormat('Dockerfile'), 'code');
  assert.equal(classifyDocumentFormat('raw', 'application/json'), 'code');

  assert.equal(classifyDocumentFormat('screenshot.png'), 'image');
  assert.equal(classifyDocumentFormat('photo.JPG'), 'image');
  assert.equal(classifyDocumentFormat('banner.webp'), 'image');
  assert.equal(classifyDocumentFormat('anim.gif'), 'image');
  assert.equal(classifyDocumentFormat('blob', 'image/png'), 'image');

  assert.equal(classifyDocumentFormat('report.pdf'), 'binary');
  assert.equal(classifyDocumentFormat('deck.pptx'), 'binary');
  assert.equal(classifyDocumentFormat('sheet.xlsx'), 'binary');
  assert.equal(classifyDocumentFormat('archive.zip'), 'binary');
  assert.equal(classifyDocumentFormat('unknown.xyz', 'application/octet-stream'), 'binary');

  assert.equal(binaryCategoryOf('report.pdf'), 'pdf');
  assert.equal(binaryCategoryOf('proposal.docx'), 'office');
  assert.equal(binaryCategoryOf('archive.zip'), 'binary');

  assert.equal(detectCodeLanguage('Main.kt'), 'kotlin');
  assert.equal(detectCodeLanguage('data.json'), 'json');
  assert.equal(detectCodeLanguage('deploy.yml'), 'yaml');
  assert.equal(detectCodeLanguage('agent.patch'), 'diff');

  assert.equal(inferMimeType('report.pdf'), 'application/pdf');
  assert.equal(inferMimeType('README.md'), 'text/markdown');
  assert.equal(inferMimeType('photo.webp'), 'image/webp');
  assert.equal(documentBadgeLabel('report.pdf'), 'PDF');
  assert.equal(documentBadgeLabel('MainActivity.kt'), 'KT');
});

test('highlights TypeScript, JSON, YAML, and unified Diff lines', () => {
  const tsLines = tokenizeCodeLines('const count = 42; // total\nconst msg = "hi";', 'typescript');
  assert.equal(tsLines.length, 2);
  assert.ok(tsLines[0].tokens.some(t => t.kind === 'keyword' && t.text === 'const'));
  assert.ok(tsLines[0].tokens.some(t => t.kind === 'number' && t.text === '42'));
  assert.ok(tsLines[0].tokens.some(t => t.kind === 'comment' && t.text === '// total'));
  assert.ok(tsLines[1].tokens.some(t => t.kind === 'string' && t.text === '"hi"'));

  const jsonLines = tokenizeCodeLines('{"enabled": true, "limit": 10}', 'json');
  assert.ok(jsonLines[0].tokens.some(t => t.kind === 'property' && t.text === '"enabled"'));
  assert.ok(jsonLines[0].tokens.some(t => t.kind === 'keyword' && t.text === 'true'));
  assert.ok(jsonLines[0].tokens.some(t => t.kind === 'number' && t.text === '10'));

  const yamlLines = tokenizeCodeLines('name: haipro # app', 'yaml');
  assert.ok(yamlLines[0].tokens.some(t => t.kind === 'property' && t.text === 'name'));
  assert.ok(yamlLines[0].tokens.some(t => t.kind === 'comment' && t.text === '# app'));

  const diffLines = tokenizeCodeLines(
    'diff --git a/a.ts b/a.ts\n@@ -1,2 +1,2 @@\n-old\n+new\n context',
    'diff',
  );
  assert.equal(diffLines[0].lineKind, 'diffMeta');
  assert.equal(diffLines[1].lineKind, 'diffHunk');
  assert.equal(diffLines[2].lineKind, 'diffDel');
  assert.equal(diffLines[3].lineKind, 'diffAdd');
  assert.equal(diffLines[4].lineKind, 'normal');
});

test('reads files and artifacts via gateway, handles fallback and structured errors', async () => {
  assert.equal(isGatewayRead('files/read'), true);
  assert.equal(isGatewayRead('artifacts/read'), true);

  const calls = [];
  const doc = await readDocumentWithGateway(
    {path: 'src/App.tsx#L10-L20', nodeId: 'mac-mini', cwd: '/Users/haipro/haipro-os'},
    async (action, params) => {
      calls.push({action, params});
      return {
        path: '/Users/haipro/haipro-os/src/App.tsx',
        content: 'export const x = 1;',
        sizeBytes: 19,
        nodeName: 'Mac mini',
      };
    },
  );
  assert.equal(calls.length, 1);
  assert.equal(calls[0].action, 'files/read');
  // Relative paths are resolved against `cwd` client-side; `files/read` only accepts {path, nodeId?, maxBytes?}.
  assert.deepEqual(calls[0].params, {
    path: '/Users/haipro/haipro-os/src/App.tsx',
    nodeId: 'mac-mini',
  });
  assert.equal(doc.format, 'code');
  assert.equal(doc.line, 10);
  assert.equal(doc.endLine, 20);
  assert.equal(doc.nodeName, 'Mac mini');

  // artifacts/read falls back to files/read when UNSUPPORTED_ACTION and path is present
  const fallbackCalls = [];
  const fallbackDoc = await readDocumentWithGateway(
    {artifactId: 'art-1', path: '/tmp/notes.md'},
    async (action, params) => {
      fallbackCalls.push({action, params});
      if (action === 'artifacts/read') {
        throw Object.assign(new Error('Unsupported action'), {code: 'UNSUPPORTED_ACTION'});
      }
      return {path: '/tmp/notes.md', content: '# Hello'};
    },
  );
  assert.equal(fallbackCalls.length, 2);
  assert.equal(fallbackCalls[0].action, 'artifacts/read');
  assert.equal(fallbackCalls[1].action, 'files/read');
  assert.equal(fallbackDoc.format, 'markdown');
  assert.equal(fallbackDoc.content, '# Hello');

  // Direct inline content skips gateway
  let invoked = false;
  const inlineDoc = await readDocumentWithGateway(
    {path: 'preview.png', base64: 'iVBORw0KGgo='},
    async () => {
      invoked = true;
      return {};
    },
  );
  assert.equal(invoked, false);
  assert.equal(inlineDoc.format, 'image');
  assert.equal(buildImageUri(inlineDoc), 'data:image/png;base64,iVBORw0KGgo=');

  // Error classification
  assert.equal(classifyDocumentError({code: 'ENOENT', message: 'no such file'}).code, 'NOT_FOUND');
  assert.equal(classifyDocumentError({code: 'FILE_TOO_LARGE', message: 'limit'}).code, 'TOO_LARGE');
  assert.equal(classifyDocumentError({code: 'FILE_PATH_FORBIDDEN', message: 'blocked'}).code, 'SENSITIVE_BLOCKED');
  assert.equal(classifyDocumentError({code: 'SENSITIVE_FILE', message: 'blocked'}).code, 'SENSITIVE_BLOCKED');
  assert.equal(classifyDocumentError({code: 'UNSUPPORTED_ACTION', message: 'nope'}).code, 'UNSUPPORTED_ACTION');
  assert.equal(classifyDocumentError(new Error('timeout')).code, 'UNAVAILABLE');
  assert.ok(classifyDocumentError(new Error('x')) instanceof DocumentReadError);

  // Base64 encoded payload normalization
  const encodedDoc = normalizeDocumentResponse(
    {path: '/tmp/spec.pdf', encoding: 'base64', content: 'JVBERi0xLjQ=', size: 4096},
    {},
  );
  assert.equal(encodedDoc.format, 'binary');
  assert.equal(encodedDoc.base64, 'JVBERi0xLjQ=');
  assert.equal(encodedDoc.content, undefined);
  assert.equal(encodedDoc.sizeBytes, 4096);
});

test('file path chips trigger onOpenFile callback with parsed path and line numbers, ignoring non-file chips', () => {
  const opened = [];
  const handler = (path, line, endLine) => opened.push({path, line, endLine});

  const codeChip = classifyInlineCode('src/native/Markdown.tsx:42');
  assert.ok(codeChip);
  assert.equal(dispatchFileEntityOpen(codeChip, handler), true);

  const rangeChip = classifyInlineCode('/Users/haipro/docs/plan.md#L10-L20');
  assert.ok(rangeChip);
  assert.equal(dispatchFileEntityOpen(rangeChip, handler), true);

  // Prose tokenizer file chip
  const proseParts = tokenizeInlineText('请看 system/agent-app/src/documents/DocumentPreviewModal.tsx:15 并确认。');
  const proseFile = proseParts.find(p => p.kind === 'entity' && p.entity.kind === 'file');
  assert.ok(proseFile && proseFile.kind === 'entity');
  assert.equal(dispatchFileEntityOpen(proseFile.entity, handler), true);

  // Non-file entities do not trigger file preview
  const urlChip = classifyInlineCode('https://github.com/programmerguys/haipro-os/pull/87');
  const folderChip = classifyInlineCode('/Users/haipro/haipro-os');
  const branchChip = classifyInlineCode('feat/fullscreen-document-viewer');
  assert.equal(dispatchFileEntityOpen(urlChip, handler), false);
  assert.equal(dispatchFileEntityOpen(folderChip, handler), false);
  assert.equal(dispatchFileEntityOpen(branchChip, handler), false);
  assert.equal(dispatchFileEntityOpen(codeChip, null), false);

  assert.deepEqual(opened, [
    {path: 'src/native/Markdown.tsx', line: 42, endLine: undefined},
    {path: '/Users/haipro/docs/plan.md', line: 10, endLine: 20},
    {path: 'system/agent-app/src/documents/DocumentPreviewModal.tsx', line: 15, endLine: undefined},
  ]);
});

test('provides complete zh and en document viewer copy', () => {
  const zh = documentTextFor('zh');
  const en = documentTextFor('en');
  const keys = [
    'close', 'back', 'copy', 'copied', 'openWithSystem', 'openWithSystemApp', 'retry',
    'loadingDocument', 'emptyDocument', 'truncatedNotice',
    'errorNotFoundTitle', 'errorNotFoundDetail', 'errorTooLargeTitle', 'errorTooLargeDetail',
    'errorSensitiveTitle', 'errorSensitiveDetail', 'errorUnsupportedTitle', 'errorUnsupportedDetail',
    'errorUnavailableTitle', 'errorUnavailableDetail',
    'openSystemFailed', 'openSystemRemoteOnly',
    'pdfCardSubtitle', 'officeCardSubtitle', 'binaryCardSubtitle',
    'pathLabel', 'typeLabel', 'sizeLabel', 'nodeLabel', 'unknownSize',
    'zoomIn', 'zoomOut', 'zoomReset', 'imageLoadError', 'openFileHint',
  ];
  for (const key of keys) {
    const zhText = zh(key);
    const enText = en(key);
    assert.ok(zhText.length > 0, `zh missing ${key}`);
    assert.ok(enText.length > 0, `en missing ${key}`);
    assert.notEqual(zhText, enText, `expected localized zh/en for ${key}`);
    assert.equal(documentTranslate('zh', key), zhText);
    assert.equal(documentTranslate('en', key), enText);
  }
});
