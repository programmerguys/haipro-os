/**
 * Pure document format classifier, MIME type inference, and code language detector.
 * Free of React and React Native imports so it runs directly in Node tests.
 */
import {fileExtensionOf, fileNameOf} from './documentTarget.ts';

export type DocumentFormat = 'markdown' | 'code' | 'diff' | 'image' | 'binary';

export type CodeLanguage =
  | 'typescript'
  | 'javascript'
  | 'json'
  | 'yaml'
  | 'diff'
  | 'kotlin'
  | 'java'
  | 'python'
  | 'go'
  | 'rust'
  | 'swift'
  | 'c'
  | 'shell'
  | 'sql'
  | 'markup'
  | 'css'
  | 'plain';

const MARKDOWN_EXTS = new Set(['md', 'mdx', 'markdown', 'mkd']);
const DIFF_EXTS = new Set(['patch', 'diff']);
const IMAGE_EXTS = new Set(['png', 'jpg', 'jpeg', 'webp', 'gif', 'bmp', 'heic', 'heif', 'ico']);
const OFFICE_EXTS = new Set(['doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx', 'odt', 'ods', 'odp', 'pages', 'numbers', 'key']);
const BINARY_EXTS = new Set([
  'pdf', ...OFFICE_EXTS,
  'zip', 'tar', 'gz', 'tgz', 'bz2', 'xz', '7z', 'rar',
  'apk', 'aab', 'ipa', 'dmg', 'exe', 'bin', 'so', 'dylib', 'dll', 'wasm',
  'mp3', 'wav', 'm4a', 'ogg', 'flac', 'mp4', 'mov', 'mkv', 'webm', 'avi',
  'ttf', 'otf', 'woff', 'woff2', 'sqlite', 'db',
]);

const CODE_EXT_LANG: Record<string, CodeLanguage> = {
  ts: 'typescript', tsx: 'typescript', mts: 'typescript', cts: 'typescript',
  js: 'javascript', jsx: 'javascript', mjs: 'javascript', cjs: 'javascript',
  json: 'json', jsonc: 'json', json5: 'json', jsonl: 'json',
  yaml: 'yaml', yml: 'yaml', toml: 'yaml',
  patch: 'diff', diff: 'diff',
  kt: 'kotlin', kts: 'kotlin',
  java: 'java', groovy: 'java', scala: 'java', gradle: 'java',
  py: 'python', pyi: 'python',
  go: 'go',
  rs: 'rust',
  swift: 'swift',
  c: 'c', h: 'c', cpp: 'c', cc: 'c', cxx: 'c', hpp: 'c', hh: 'c', m: 'c', mm: 'c',
  sh: 'shell', bash: 'shell', zsh: 'shell', fish: 'shell', ps1: 'shell',
  sql: 'sql',
  html: 'markup', htm: 'markup', xml: 'markup', svg: 'markup', xaml: 'markup', plist: 'markup',
  css: 'css', scss: 'css', sass: 'css', less: 'css',
  txt: 'plain', log: 'plain', env: 'plain', ini: 'plain', conf: 'plain', cfg: 'plain',
  properties: 'plain', csv: 'plain', tsv: 'plain', lock: 'plain', bp: 'plain',
  rst: 'plain', adoc: 'plain', proto: 'c', graphql: 'plain', gql: 'plain',
  tf: 'plain', hcl: 'plain', bazel: 'python', bzl: 'python', mk: 'shell', cmake: 'plain',
  rb: 'python', php: 'javascript', lua: 'plain', dart: 'java', zig: 'c', cs: 'java',
};

const SPECIAL_TEXT_FILES: Record<string, CodeLanguage> = {
  dockerfile: 'shell',
  makefile: 'shell',
  podfile: 'python',
  gemfile: 'python',
  rakefile: 'python',
  jenkinsfile: 'java',
  '.gitignore': 'plain',
  '.gitattributes': 'plain',
  '.gitmodules': 'plain',
  '.npmrc': 'plain',
  '.nvmrc': 'plain',
  '.editorconfig': 'plain',
  '.env': 'plain',
  '.env.local': 'plain',
  '.env.production': 'plain',
  '.env.development': 'plain',
  '.eslintrc': 'json',
  '.prettierrc': 'json',
  license: 'plain',
  readme: 'plain',
};

const MIME_BY_EXT: Record<string, string> = {
  md: 'text/markdown', mdx: 'text/markdown', markdown: 'text/markdown',
  json: 'application/json', jsonl: 'application/x-ndjson',
  yaml: 'application/yaml', yml: 'application/yaml',
  patch: 'text/x-diff', diff: 'text/x-diff',
  txt: 'text/plain', log: 'text/plain', csv: 'text/csv',
  html: 'text/html', htm: 'text/html', xml: 'application/xml', svg: 'image/svg+xml',
  css: 'text/css',
  ts: 'text/typescript', tsx: 'text/typescript', js: 'text/javascript', jsx: 'text/javascript',
  py: 'text/x-python', kt: 'text/x-kotlin', java: 'text/x-java-source', go: 'text/x-go',
  rs: 'text/x-rust', sh: 'text/x-shellscript', sql: 'application/sql',
  png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg', webp: 'image/webp',
  gif: 'image/gif', bmp: 'image/bmp', heic: 'image/heic', ico: 'image/x-icon',
  pdf: 'application/pdf',
  doc: 'application/msword',
  docx: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
  xls: 'application/vnd.ms-excel',
  xlsx: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
  ppt: 'application/vnd.ms-powerpoint',
  pptx: 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
  zip: 'application/zip', apk: 'application/vnd.android.package-archive',
};

function normalizeMime(mimeType?: string): string {
  return (mimeType ?? '').split(';')[0].trim().toLowerCase();
}

/** Classify a document into its primary fullscreen viewer engine. */
export function classifyDocumentFormat(path?: string, mimeType?: string): DocumentFormat {
  const mime = normalizeMime(mimeType);
  const ext = path ? fileExtensionOf(path) : '';
  const base = path ? fileNameOf(path).toLowerCase() : '';

  if (MARKDOWN_EXTS.has(ext) || mime === 'text/markdown' || mime === 'text/x-markdown') {
    return 'markdown';
  }
  if (DIFF_EXTS.has(ext) || mime === 'text/x-diff' || mime === 'text/x-patch') {
    return 'diff';
  }
  if (IMAGE_EXTS.has(ext) || (mime.startsWith('image/') && mime !== 'image/svg+xml')) {
    return 'image';
  }
  if (BINARY_EXTS.has(ext)) {
    return 'binary';
  }
  if (ext && ext in CODE_EXT_LANG) {
    return 'code';
  }
  if (base && base in SPECIAL_TEXT_FILES) {
    return 'code';
  }
  if (
    mime.startsWith('text/') ||
    mime === 'application/json' ||
    mime === 'application/xml' ||
    mime === 'application/javascript' ||
    mime === 'application/typescript' ||
    mime === 'application/yaml' ||
    mime === 'application/x-yaml' ||
    mime === 'application/toml' ||
    mime === 'application/sql' ||
    mime === 'application/x-sh' ||
    mime.endsWith('+json') ||
    mime.endsWith('+xml')
  ) {
    return 'code';
  }
  return 'binary';
}

/** Detect the syntax highlighter language for a code/diff/text document. */
export function detectCodeLanguage(path?: string, mimeType?: string): CodeLanguage {
  const ext = path ? fileExtensionOf(path) : '';
  if (ext && ext in CODE_EXT_LANG) return CODE_EXT_LANG[ext];
  const base = path ? fileNameOf(path).toLowerCase() : '';
  if (base && base in SPECIAL_TEXT_FILES) return SPECIAL_TEXT_FILES[base];
  const mime = normalizeMime(mimeType);
  if (mime === 'text/x-diff' || mime === 'text/x-patch') return 'diff';
  if (mime === 'application/json' || mime.endsWith('+json')) return 'json';
  if (mime === 'application/yaml' || mime === 'application/x-yaml') return 'yaml';
  if (mime === 'text/html' || mime === 'application/xml' || mime.endsWith('+xml')) return 'markup';
  if (mime === 'text/css') return 'css';
  if (mime === 'text/javascript' || mime === 'application/javascript') return 'javascript';
  if (mime === 'text/typescript' || mime === 'application/typescript') return 'typescript';
  return 'plain';
}

/** Infer a MIME type for system `ACTION_VIEW` intents. */
export function inferMimeType(path?: string, mimeType?: string): string {
  const normalized = normalizeMime(mimeType);
  if (normalized && normalized !== 'application/octet-stream') return normalized;
  const ext = path ? fileExtensionOf(path) : '';
  if (ext && ext in MIME_BY_EXT) return MIME_BY_EXT[ext];
  const format = classifyDocumentFormat(path, mimeType);
  if (format === 'markdown') return 'text/markdown';
  if (format === 'diff') return 'text/x-diff';
  if (format === 'code') return 'text/plain';
  return normalized || 'application/octet-stream';
}

/** Distinguish PDF vs Office vs generic binary for friendly fallback card copy. */
export function binaryCategoryOf(path?: string, mimeType?: string): 'pdf' | 'office' | 'binary' {
  const ext = path ? fileExtensionOf(path) : '';
  const mime = normalizeMime(mimeType);
  if (ext === 'pdf' || mime === 'application/pdf') return 'pdf';
  if (
    OFFICE_EXTS.has(ext) ||
    mime.includes('officedocument') ||
    mime.includes('msword') ||
    mime.includes('ms-excel') ||
    mime.includes('ms-powerpoint') ||
    mime.includes('opendocument')
  ) {
    return 'office';
  }
  return 'binary';
}

/** Short uppercase badge label for the file info card / toolbar. */
export function documentBadgeLabel(path?: string, mimeType?: string): string {
  const ext = path ? fileExtensionOf(path) : '';
  if (ext && ext.length <= 6) return ext.toUpperCase();
  const format = classifyDocumentFormat(path, mimeType);
  switch (format) {
    case 'markdown': return 'MD';
    case 'diff': return 'DIFF';
    case 'image': return 'IMG';
    case 'code': return 'TEXT';
    case 'binary': return binaryCategoryOf(path, mimeType).toUpperCase();
  }
}
