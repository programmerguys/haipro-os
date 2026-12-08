import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {
  dispatchFileEntityOpen,
  fileExtensionOf,
  fileNameOf,
  formatByteSize,
  formatLineRange,
  isAbsoluteOrUriPath,
  isLineHighlighted,
  parseDocumentTarget,
  resolveDocumentPath,
} from './documentTarget.ts';
import {
  extractAbsolutePathsFromText,
  inferActivityNodeId,
  resolveBareFilenameFromActivity,
} from './activityPathResolver.ts';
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
  listArtifactsWithGateway,
  normalizeArtifactListResponse,
  normalizeDocumentResponse,
  readDocumentWithGateway,
} from './documentClientCore.ts';
import {
  buildArtifactScopeKey,
  buildMainArtifactsRequest,
  extractArtifactIdsFromText,
  extractTurnArtifacts,
  mergeTurnArtifacts,
  selectScopedArtifacts,
} from './turnArtifacts.ts';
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
  assert.equal(isGatewayRead('artifacts/list'), true);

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
    'artifactReadAction', 'artifactSectionTitle', 'artifactEmpty',
    'artifactLoading', 'artifactLoadFailed', 'artifactCount', 'artifactUntitled',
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

test('extracts artifacts/publish and artifacts/mark from shell and MCP steps with deduplication', () => {
  const activity = [
    // Shell content call for artifacts/publish
    {
      id: 't1/cmd-1',
      type: 'commandExecution',
      titleKey: 'command',
      name: '',
      status: 'completed',
      text: `content call --uri content://org.agentos.assistant.open-access --method artifacts/publish --arg '{"conversationId":"conv-1","title":"Q4 Architecture Review","summary":"Comparison of broker and bridge throughput."}'
Result: Bundle[{result={"ok":true,"result":{"artifactId":"art_0123456789abcdef01234567","conversationId":"conv-1","projectId":"proj_0123456789abcdef","title":"Q4 Architecture Review","summary":"Comparison of broker and bridge throughput.","path":"/data/local/agentos/artifacts/files/art_0123456789abcdef01234567.md","mimeType":"text/markdown","sizeBytes":8420,"createdAt":1765000001000}}}]`,
    },
    // Duplicate of same artifactId (should deduplicate, not render twice)
    {
      id: 't1/cmd-dup',
      type: 'commandExecution',
      titleKey: 'command',
      name: '',
      status: 'completed',
      text: `content call --uri content://org.agentos.assistant.open-access --method artifacts/publish --arg '{}'
{"ok":true,"result":{"artifactId":"art_0123456789abcdef01234567","title":"Q4 Architecture Review","path":"/data/local/agentos/artifacts/files/art_0123456789abcdef01234567.md"}}`,
    },
    // MCP tool call for artifacts/mark on remote Mac
    {
      id: 't1/mcp-1',
      type: 'mcpToolCall',
      titleKey: 'tool',
      name: 'haipro_artifacts_mark',
      status: 'completed',
      text: `{"artifactId":"art_fedcba9876543210fedcba98","title":"Release Diff","summary":"Full patch for PR #96.","path":"/Users/haipro/haipro-os/release.patch","mimeType":"text/x-diff","sizeBytes":3072,"nodeId":"mac-mini","createdAt":1765000002000}`,
    },
    // Failed step should be ignored
    {
      id: 't1/cmd-fail',
      type: 'commandExecution',
      titleKey: 'command',
      name: '',
      status: 'failed',
      text: `content call --method artifacts/publish --arg '{}'
{"ok":true,"result":{"artifactId":"art_aaaaaaaaaaaaaaaaaaaaaaaa","title":"Should Ignore","path":"/tmp/x.md"}}`,
    },
    // ok: false response should be ignored
    {
      id: 't1/mcp-err',
      type: 'mcpToolCall',
      titleKey: 'tool',
      name: 'haipro_artifacts_publish',
      status: 'completed',
      text: `{"ok":false,"error":"FILE_PATH_FORBIDDEN"}`,
    },
    // Read-only grep mentioning artifacts/publish should be ignored
    {
      id: 't1/grep-1',
      type: 'commandExecution',
      titleKey: 'command',
      name: '',
      status: 'completed',
      text: `rg "artifacts/publish" system/
{"artifactId":"art_bbbbbbbbbbbbbbbbbbbbbbbb","title":"False Positive","path":"/tmp/a.md"}`,
    },
  ];

  const extracted = extractTurnArtifacts(activity);
  assert.equal(extracted.length, 2);
  assert.deepEqual(extracted[0], {
    artifactId: 'art_0123456789abcdef01234567',
    conversationId: 'conv-1',
    projectId: 'proj_0123456789abcdef',
    title: 'Q4 Architecture Review',
    summary: 'Comparison of broker and bridge throughput.',
    path: '/data/local/agentos/artifacts/files/art_0123456789abcdef01234567.md',
    mimeType: 'text/markdown',
    sizeBytes: 8420,
    createdAt: 1765000001000,
  });
  assert.deepEqual(extracted[1], {
    artifactId: 'art_fedcba9876543210fedcba98',
    title: 'Release Diff',
    summary: 'Full patch for PR #96.',
    path: '/Users/haipro/haipro-os/release.patch',
    mimeType: 'text/x-diff',
    sizeBytes: 3072,
    nodeId: 'mac-mini',
    createdAt: 1765000002000,
  });
  assert.deepEqual(extractTurnArtifacts([]), []);
  assert.deepEqual(extractTurnArtifacts(undefined), []);
});

test('lists artifacts via gateway with strict filter params, normalization, deduplication, and error classification', async () => {
  const calls = [];
  const res = await listArtifactsWithGateway(
    {projectId: 'proj_0123456789abcdef', conversationId: '   ', limit: 25},
    async (action, params) => {
      calls.push({action, params});
      return {
        artifacts: [
          {
            artifactId: 'art_111111111111111111111111',
            title: 'Weekly Report',
            summary: 'Key metrics and blockers.',
            path: '/data/local/agentos/artifacts/files/art_111.md',
            mimeType: 'text/markdown',
            sizeBytes: 4096,
            createdAt: 1765000005000,
          },
          // Duplicate artifactId should be dropped
          {
            artifactId: 'art_111111111111111111111111',
            title: 'Weekly Report Duplicate',
            path: '/data/local/agentos/artifacts/files/art_111.md',
          },
          // Record missing title falls back to basename
          {
            artifactId: 'art_222222222222222222222222',
            path: '/Users/haipro/docs/design.pdf',
            sizeBytes: 102400,
            nodeId: 'mac-mini',
          },
          // Invalid record without artifactId is skipped
          {title: 'No ID'},
        ],
        total: 5,
        truncated: true,
      };
    },
  );

  assert.equal(calls.length, 1);
  assert.equal(calls[0].action, 'artifacts/list');
  assert.deepEqual(calls[0].params, {projectId: 'proj_0123456789abcdef', limit: 25});
  assert.equal(res.total, 5);
  assert.equal(res.truncated, true);
  assert.equal(res.artifacts.length, 2);
  assert.equal(res.artifacts[0].title, 'Weekly Report');
  assert.equal(res.artifacts[1].title, 'design.pdf');
  assert.equal(res.artifacts[1].nodeId, 'mac-mini');

  // Nested envelope normalization
  const nested = normalizeArtifactListResponse({
    result: {
      artifacts: [{artifactId: 'art_333', title: 'Plan', path: '/tmp/plan.md'}],
      total: 1,
      truncated: false,
    },
  });
  assert.equal(nested.artifacts.length, 1);
  assert.equal(nested.artifacts[0].artifactId, 'art_333');

  // Error classification
  await assert.rejects(
    () => listArtifactsWithGateway({}, async () => {
      throw Object.assign(new Error('Unsupported action'), {code: 'UNSUPPORTED_ACTION'});
    }),
    err => err instanceof DocumentReadError && err.code === 'UNSUPPORTED_ACTION',
  );
});

test('resolves bare filenames and relative paths from turn activity, remote nodeId, and fallback paths', () => {
  const activity = [
    {
      id: 't1/1',
      type: 'commandExecution',
      titleKey: 'command',
      name: '',
      text: 'cat /tmp/old/bus.json\n{"old": true}',
      status: 'completed',
    },
    {
      id: 't1/2',
      type: 'commandExecution',
      titleKey: 'command',
      name: '',
      text: 'jq . /data/local/agentos/events/bus.json\n{"events": []}',
      status: 'completed',
    },
    {
      id: 't1/3',
      type: 'mcpToolCall',
      titleKey: 'remote_delegate',
      name: 'remote_delegate',
      text: '{"nodeId":"mac-mini","path":"/Users/haipro/haipro-os/system/agent-app/src/App.tsx","status":"completed"}',
      status: 'completed',
    },
    {
      id: 't1/4',
      type: 'mcpToolCall',
      titleKey: 'tool',
      name: 'read_file',
      node: 'mac-mini',
      text: 'Reading /Users/haipro/docs/report.md:18: heading',
      status: 'completed',
    },
  ];

  // Picks the latest matching absolute path from turn activity
  assert.deepEqual(resolveBareFilenameFromActivity('bus.json', activity), {
    path: '/data/local/agentos/events/bus.json',
    source: 'activity',
    query: 'bus.json',
  });

  // Preserves :line and #L... suffixes when resolving bare filenames
  assert.deepEqual(resolveBareFilenameFromActivity('bus.json:12', activity), {
    path: '/data/local/agentos/events/bus.json',
    line: 12,
    source: 'activity',
    query: 'bus.json',
  });
  assert.deepEqual(resolveBareFilenameFromActivity('bus.json#L10-L20', activity), {
    path: '/data/local/agentos/events/bus.json',
    line: 10,
    endLine: 20,
    source: 'activity',
    query: 'bus.json',
  });

  // Matches relative path suffix and infers remote nodeId from remote_delegate JSON payload
  assert.deepEqual(resolveBareFilenameFromActivity('src/App.tsx:42', activity), {
    path: '/Users/haipro/haipro-os/system/agent-app/src/App.tsx',
    line: 42,
    nodeId: 'mac-mini',
    source: 'activity',
    query: 'src/App.tsx',
  });

  // Infers remote nodeId from Activity.node field and strips trailing :line in tool output
  assert.deepEqual(resolveBareFilenameFromActivity('report.md', activity), {
    path: '/Users/haipro/docs/report.md',
    nodeId: 'mac-mini',
    source: 'activity',
    query: 'report.md',
  });

  // Falls back to Bot paths / defaultCwd when not found in activity
  assert.deepEqual(
    resolveBareFilenameFromActivity('README.md', activity, ['/Users/haipro/haipro-os']),
    {
      path: '/Users/haipro/haipro-os/README.md',
      source: 'fallback',
      query: 'README.md',
    },
  );

  // Explicit absolute path stays explicit
  assert.deepEqual(
    resolveBareFilenameFromActivity('/etc/hosts:3', activity),
    {
      path: '/etc/hosts',
      line: 3,
      source: 'explicit',
      query: '/etc/hosts',
    },
  );

  // Unresolvable bare filename returns source: 'unresolved' (no guessed path)
  assert.deepEqual(
    resolveBareFilenameFromActivity('unknown-notes.txt', activity),
    {
      path: '',
      source: 'unresolved',
      query: 'unknown-notes.txt',
    },
  );

  // Helper sanity checks
  assert.equal(isAbsoluteOrUriPath('/data/local/bus.json'), true);
  assert.equal(isAbsoluteOrUriPath('bus.json'), false);
  assert.equal(inferActivityNodeId({text: 'haipro --node mac-mini files read /Users/haipro/a.md'}), 'mac-mini');
  assert.equal(inferActivityNodeId({node: 'local', text: 'cat /data/local/a.json'}), undefined);
  assert.deepEqual(
    extractAbsolutePathsFromText('see https://example.com/a/bus.json and "/Users/haipro/My Docs/bus.json"'),
    ['/Users/haipro/My Docs/bus.json'],
  );
});

test('blocks unresolved bare filenames before files/read and classifies INVALID_PATH instead of UNAVAILABLE', async () => {
  let gatewayCalled = false;
  await assert.rejects(
    () => readDocumentWithGateway(
      {path: 'bus.json'},
      async () => {
        gatewayCalled = true;
        return {};
      },
    ),
    err => err instanceof DocumentReadError && err.code === 'INVALID_PATH',
  );
  assert.equal(gatewayCalled, false, 'bare filename must never trigger files/read');

  await assert.rejects(
    () => readDocumentWithGateway(
      {path: 'bus.json', unresolved: true},
      async () => {
        gatewayCalled = true;
        return {};
      },
    ),
    err => err instanceof DocumentReadError && err.code === 'INVALID_PATH',
  );
  assert.equal(gatewayCalled, false);

  // Backend path/parameter errors classify as INVALID_PATH, never UNAVAILABLE
  assert.equal(classifyDocumentError({code: 'INVALID_PATH', message: 'path must be absolute'}).code, 'INVALID_PATH');
  assert.equal(classifyDocumentError({code: 'FILE_PATH_INVALID', message: 'FILE_PATH_INVALID'}).code, 'INVALID_PATH');
  assert.equal(classifyDocumentError({code: 'PATH_REQUIRED', message: 'missing path'}).code, 'INVALID_PATH');
  assert.equal(classifyDocumentError({code: 'UNSUPPORTED_PARAMETER', message: 'bad param'}).code, 'INVALID_PATH');
  assert.equal(classifyDocumentError(new Error('Path must be an absolute filesystem path')).code, 'INVALID_PATH');

  // Clear bilingual copy for INVALID_PATH (never misreports connection issue)
  assert.equal(documentTranslate('en', 'errorInvalidPathDetail'), 'Filename only — no full path found to open.');
  assert.equal(documentTranslate('zh', 'errorInvalidPathDetail'), '仅提到文件名，缺少完整路径，无法定位文件。');

  // AgentChatScreen wires DocumentTurnScope around MessageBody in ReplyMessage and passes defaultPaths
  const source = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  assert.match(source, /<DocumentTurnScope activity=\{block\.activity\}><MessageBody\b/);
  assert.match(source, /<DocumentPreviewProvider\b[^>]*defaultPaths=\{activeProject\?\.paths\}/);
});

test('extracts artifacts from Bundle/script outputs and falls back to reply art_ IDs and conversation catalog', () => {
  // 1. Multi-line python/shell command returning Android Bundle[{result=...}]
  const bundleActivity = [
    {
      id: 't2/1',
      type: 'commandExecution',
      titleKey: 'command',
      name: '',
      text: [
        'python3 - <<\'EOF\'',
        'import subprocess',
        'subprocess.run(["content", "call", "--uri", "content://org.agentos.assistant.open-access", "--method", "artifacts/publish", "--arg", payload])',
        'EOF',
        'Result: Bundle[{result={"ok":true,"result":{"artifact":{"artifactId":"art_66e951ccd466e741c8bba23d","title":"HaiPro OS 事件监听与当前生效全景","path":"/data/local/agentos/artifacts/files/art_66e951ccd466e741c8bba23d.md","mimeType":"text/markdown","sizeBytes":6279}}}}]',
      ].join('\n'),
      status: 'completed',
    },
  ];
  const fromBundle = extractTurnArtifacts(bundleActivity);
  assert.equal(fromBundle.length, 1);
  assert.equal(fromBundle[0].artifactId, 'art_66e951ccd466e741c8bba23d');
  assert.equal(fromBundle[0].title, 'HaiPro OS 事件监听与当前生效全景');
  assert.equal(fromBundle[0].sizeBytes, 6279);

  // 2. Real Pixel 9 Agy ACP repro: truncated mcpToolCall with empty activity text, ID mentioned in reply prose
  const replyText = '写好发布成文档了：**《HaiPro OS 事件监听与当前生效全景》**（`art_66e951ccd466e741c8bba23d`），直接点开全屏看就行。';
  assert.deepEqual(extractArtifactIdsFromText(replyText), ['art_66e951ccd466e741c8bba23d']);

  // Before artifacts/list returns: immediately produces a clickable card with inferred title
  const immediate = mergeTurnArtifacts([], {replyText});
  assert.equal(immediate.length, 1);
  assert.equal(immediate[0].artifactId, 'art_66e951ccd466e741c8bba23d');
  assert.equal(immediate[0].title, 'HaiPro OS 事件监听与当前生效全景');

  // After artifacts/list returns: enriched with full summary, path, mimeType, and sizeBytes
  const catalogArtifact = {
    artifactId: 'art_66e951ccd466e741c8bba23d',
    conversationId: 'aea713fe-4366-4ee7-b445-d4ea2eec80ed',
    title: 'HaiPro OS 事件监听与当前生效全景',
    summary: '盘点 Pixel 9 全部可监听事件源与 43 条 ambient 规则。',
    path: '/data/local/agentos/artifacts/files/art_66e951ccd466e741c8bba23d.md',
    mimeType: 'text/markdown',
    sizeBytes: 6279,
    createdAt: 1796710938150,
  };
  const enriched = mergeTurnArtifacts([], {
    replyText,
    conversationArtifacts: [catalogArtifact],
  });
  assert.equal(enriched.length, 1);
  assert.deepEqual(enriched[0], catalogArtifact);

  // 3. Time-window match attaches an artifact published during the turn even if reply prose omits its ID
  const byTime = mergeTurnArtifacts([], {
    replyText: '文档已经发布好了，点下方卡片查看。',
    conversationArtifacts: [catalogArtifact],
    startedAtMs: 1796710895000,
    completedAtMs: 1796710940000,
  });
  assert.equal(byTime.length, 1);
  assert.equal(byTime[0].artifactId, 'art_66e951ccd466e741c8bba23d');

  // 4. Deduplicates across activity + replyText + conversationArtifacts
  const deduped = mergeTurnArtifacts(fromBundle, {
    replyText,
    conversationArtifacts: [catalogArtifact],
    startedAtMs: 1796710895000,
    completedAtMs: 1796710940000,
  });
  assert.equal(deduped.length, 1);
  assert.equal(deduped[0].summary, catalogArtifact.summary);

  // 5. AgentChatScreen wires mergeTurnArtifacts and conversationArtifacts
  const screenSource = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  assert.match(screenSource, /mergeTurnArtifacts\(extractTurnArtifacts\(block\.activity\)/);
  assert.match(screenSource, /conversationArtifacts=\{conversationArtifacts\}/);
});

test('CE-11: binds conversationArtifacts to scope key, prevents Bot A->B crosstalk, and rejects unfiltered queries', () => {
  const botAArtifact = {
    artifactId: 'art_aaaaaaaaaaaaaaaaaaaaaaaa',
    projectId: 'proj-bot-a',
    conversationId: 'conv-bot-a',
    title: 'Bot A Report',
    path: '/tmp/bot-a.md',
    createdAt: 1796710910000,
  };
  const botBArtifact = {
    artifactId: 'art_bbbbbbbbbbbbbbbbbbbbbbbb',
    projectId: 'proj-bot-b',
    conversationId: 'conv-bot-b',
    title: 'Bot B Report',
    path: '/tmp/bot-b.md',
    createdAt: 1796710912000,
  };
  const mainArtifact = {
    artifactId: 'art_cccccccccccccccccccccccc',
    conversationId: 'conv-main',
    title: 'Main Report',
    path: '/tmp/main.md',
    createdAt: 1796710915000,
  };
  const unscopedLegacyArtifact = {
    artifactId: 'art_dddddddddddddddddddddddd',
    title: 'Legacy Unscoped Report',
    path: '/tmp/legacy.md',
    createdAt: 1796710916000,
  };

  // 1. Fast-switching Bot A -> Bot B (or offline where Bot B's fetch fails) never leaks Bot A's cached rows
  const scopeA = buildArtifactScopeKey({projectId: 'proj-bot-a', conversationId: 'conv-bot-a'});
  const scopeB = buildArtifactScopeKey({projectId: 'proj-bot-b', conversationId: 'conv-bot-b'});
  assert.notEqual(scopeA, scopeB);
  const cachedState = {key: scopeA, rows: [botAArtifact]};
  assert.deepEqual(selectScopedArtifacts(cachedState, scopeA), [botAArtifact]);
  assert.deepEqual(selectScopedArtifacts(cachedState, scopeB), []);
  assert.deepEqual(selectScopedArtifacts(cachedState, ''), []);

  // 2. Empty scope (both sessionId and resolvedPrimaryId empty) refuses unfiltered listArtifacts({})
  assert.equal(buildArtifactScopeKey({projectId: undefined, conversationId: undefined}), '');
  assert.equal(buildArtifactScopeKey({projectId: '  ', conversationId: ''}), '');
  assert.equal(buildMainArtifactsRequest('', ''), null);
  assert.equal(buildMainArtifactsRequest(undefined, undefined), null);
  assert.deepEqual(buildMainArtifactsRequest('conv-main', 'conv-primary'), {conversationId: 'conv-main'});
  assert.deepEqual(buildMainArtifactsRequest('', 'conv-primary'), {conversationId: 'conv-primary'});

  // 3. mergeTurnArtifacts enforces conversationId / projectId consistency on time-window matches
  const botBTurn = mergeTurnArtifacts([], {
    replyText: 'Done.',
    conversationArtifacts: [botAArtifact, botBArtifact, mainArtifact, unscopedLegacyArtifact],
    conversationId: 'conv-bot-b',
    projectId: 'proj-bot-b',
    startedAtMs: 1796710900000,
    completedAtMs: 1796710920000,
  });
  assert.deepEqual(
    botBTurn.map(a => a.artifactId),
    [botBArtifact.artifactId, unscopedLegacyArtifact.artifactId],
  );

  // Main chat turn rejects other conversations and project-scoped artifacts without matching conversationId
  const projectOnlyArtifact = {
    artifactId: 'art_eeeeeeeeeeeeeeeeeeeeeeee',
    projectId: 'proj-bot-a',
    title: 'Project Only',
    path: '/tmp/proj-only.md',
    createdAt: 1796710913000,
  };
  const mainTurn = mergeTurnArtifacts([], {
    replyText: 'Done.',
    conversationArtifacts: [botAArtifact, projectOnlyArtifact, mainArtifact],
    conversationId: 'conv-main',
    startedAtMs: 1796710900000,
    completedAtMs: 1796710920000,
  });
  assert.deepEqual(
    mainTurn.map(a => a.artifactId),
    [mainArtifact.artifactId],
  );

  // 4. AgentChatScreen uses scoped state + buildMainArtifactsRequest and never fires unfiltered listArtifacts({})
  const screenSource = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  assert.match(screenSource, /const artifactScopeKey = buildArtifactScopeKey\(/);
  assert.match(screenSource, /const conversationArtifacts = selectScopedArtifacts\(scopedArtifacts, artifactScopeKey\);/);
  assert.match(screenSource, /const request = buildMainArtifactsRequest\(sessionId, resolvedPrimaryId\);/);
  assert.doesNotMatch(screenSource, /listArtifacts\(\s*\{\s*\}\s*\)/);
  assert.doesNotMatch(screenSource, /listArtifacts\([^)]*\?\s*\{conversationId\}\s*:\s*\{\s*\}\)/);
  assert.match(screenSource, /conversationId=\{artifactConversationId\}/);
  assert.match(screenSource, /projectId=\{activeProjectId\}/);
});
