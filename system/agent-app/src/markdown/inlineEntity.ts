/**
 * Pure semantic classifier and inline tokenizer for Markdown entities (files, directories, web URLs,
 * GitHub links, and Git PRs / branches / commits). Designed for zero false positives on ordinary
 * prose, short identifiers, error codes, version numbers, dates, and color hex values.
 */
import {isWebUrl, shortUrlLabel, trimBare} from '../native/MarkdownLinks.ts';

export type InlineEntityKind =
  | 'file'
  | 'folder'
  | 'url'
  | 'github'
  | 'git-pr'
  | 'git-branch'
  | 'git-commit';

export type FileIconTone =
  | 'ts'
  | 'data'
  | 'doc'
  | 'jvm'
  | 'diff'
  | 'style'
  | 'systems'
  | 'generic';

export interface InlineEntity {
  kind: InlineEntityKind;
  label: string;
  raw: string;
  url?: string;
  fileTone?: FileIconTone;
  mono: boolean;
}

export type InlineTextPart =
  | {kind: 'text'; text: string}
  | {kind: 'entity'; entity: InlineEntity};

const FILE_EXT_TONES: Record<string, FileIconTone> = {
  // TypeScript / JavaScript
  ts: 'ts', tsx: 'ts', mts: 'ts', cts: 'ts',
  js: 'ts', jsx: 'ts', mjs: 'ts', cjs: 'ts',
  // Data / Config
  json: 'data', jsonc: 'data', json5: 'data', jsonl: 'data',
  yaml: 'data', yml: 'data', toml: 'data', ini: 'data', env: 'data',
  properties: 'data', plist: 'data', lock: 'data', csv: 'data', tsv: 'data',
  // Documentation
  md: 'doc', mdx: 'doc', markdown: 'doc', txt: 'doc', rst: 'doc', adoc: 'doc', pdf: 'doc',
  // JVM / Android
  java: 'jvm', kt: 'jvm', kts: 'jvm', groovy: 'jvm', scala: 'jvm', gradle: 'jvm',
  // Patch / Diff
  patch: 'diff', diff: 'diff',
  // Web / Markup / Style
  css: 'style', scss: 'style', sass: 'style', less: 'style',
  html: 'style', htm: 'style', xml: 'style', svg: 'style', xaml: 'style',
  // Systems / Backend / Shell
  py: 'systems', pyi: 'systems', go: 'systems', rs: 'systems',
  c: 'systems', h: 'systems', cpp: 'systems', cc: 'systems', cxx: 'systems', hpp: 'systems', hh: 'systems',
  swift: 'systems', m: 'systems', mm: 'systems',
  rb: 'systems', php: 'systems', sh: 'systems', bash: 'systems', zsh: 'systems', fish: 'systems',
  ps1: 'systems', bat: 'systems', sql: 'systems', lua: 'systems', zig: 'systems', dart: 'systems',
  ex: 'systems', exs: 'systems', erl: 'systems', pl: 'systems', cs: 'systems',
  // Build / Infra / Assets / Generic
  bp: 'generic', bazel: 'generic', bzl: 'generic', mk: 'generic', cmake: 'generic',
  proto: 'generic', graphql: 'generic', gql: 'generic',
  vue: 'generic', svelte: 'generic', astro: 'generic',
  tf: 'generic', hcl: 'generic', conf: 'generic', cfg: 'generic', log: 'generic',
  png: 'generic', jpg: 'generic', jpeg: 'generic', webp: 'generic', gif: 'generic', ico: 'generic',
  apk: 'generic', aab: 'generic', ipa: 'generic', zip: 'generic', tar: 'generic', gz: 'generic', wasm: 'generic',
};

const SPECIAL_FILENAMES: Record<string, FileIconTone> = {
  dockerfile: 'systems',
  makefile: 'systems',
  podfile: 'systems',
  gemfile: 'systems',
  rakefile: 'systems',
  jenkinsfile: 'systems',
  '.gitignore': 'data',
  '.gitattributes': 'data',
  '.gitmodules': 'data',
  '.npmrc': 'data',
  '.nvmrc': 'data',
  '.editorconfig': 'data',
  '.env': 'data',
  '.env.local': 'data',
  '.env.production': 'data',
  '.env.development': 'data',
  '.eslintrc': 'data',
  '.prettierrc': 'data',
  license: 'doc',
  readme: 'doc',
};

const WEB_TLDS = new Set([
  'com', 'org', 'net', 'io', 'dev', 'ai', 'app', 'cn', 'co', 'me', 'gg', 'xyz',
  'edu', 'gov', 'tech', 'cloud', 'site', 'info', 'tv', 'uk', 'de', 'jp', 'kr',
  'fr', 'ca', 'au', 'hk', 'tw', 'sg', 'so', 'to', 'cc', 'fm', 'im',
]);

const KNOWN_ROOT_DIRS = new Set([
  'Users', 'home', 'var', 'etc', 'opt', 'tmp', 'usr', 'bin', 'sbin', 'lib',
  'System', 'Applications', 'Library', 'Volumes', 'private',
  'sdcard', 'storage', 'data', 'system', 'vendor', 'product', 'mnt', 'proc', 'dev',
  'workspace', 'workspaces', 'root', 'srv', 'app', 'src',
]);

const BRANCH_PREFIXES = new Set([
  'origin', 'upstream',
  'feat', 'feature', 'fix', 'bugfix', 'hotfix', 'chore', 'docs', 'refactor',
  'test', 'ci', 'build', 'perf', 'style', 'release', 'revert', 'wip', 'codex', 'claude', 'agent',
]);

/** Bare `obj.prop` code expressions whose property name collides with a file extension. */
const CODE_MEMBER_EXCLUSIONS = new Set([
  'console.log', 'math.log', 'process.env', 'import.meta',
  'res.json', 'req.json', 'response.json', 'body.json',
  'res.text', 'response.text', 'document.css',
]);

const GIT_CONTEXT_RE = /\b(?:pr|pull\s+request|git|github|commit|branch|merge|merged|rebase|cherry-pick|diff|issue|head)\b|合入|合并|分支|提交|拉取请求/i;

/** Fast pre-check so plain prose without any entity-like characters skips AST parsing completely. */
export const hasPotentialInlineEntity = (text: string): boolean =>
  /[/.`]|https?:|PR\s*#|#\d/i.test(text);

/** Classify a web URL (already validated or with http(s)://) into url / github / git-pr / git-branch / git-commit. */
export function classifyWebUrl(url: string, label?: string, mono = false): InlineEntity | null {
  const trimmed = url.trim();
  if (!isWebUrl(trimmed)) return null;
  const match = /^https?:\/\/(?:[^@/?#]*@)?([^/?#]+)([^?#]*)/i.exec(trimmed);
  if (!match) return null;
  const host = match[1].toLowerCase().replace(/^www\./, '');
  const pathname = match[2] || '';
  const display = label?.trim() ? label.trim() : shortUrlLabel(trimmed);

  if (host === 'github.com' || host.endsWith('.github.com')) {
    if (/^\/[^/]+\/[^/]+\/pull\/\d+(?:\/|$)/i.test(pathname)) {
      return {kind: 'git-pr', label: display, raw: trimmed, url: trimmed, mono};
    }
    if (/^\/[^/]+\/[^/]+\/commit\/[0-9a-f]{7,40}(?:\/|$)/i.test(pathname)) {
      return {kind: 'git-commit', label: display, raw: trimmed, url: trimmed, mono};
    }
    if (/^\/[^/]+\/[^/]+\/tree\/[^/]+/i.test(pathname)) {
      return {kind: 'git-branch', label: display, raw: trimmed, url: trimmed, mono};
    }
    return {kind: 'github', label: display, raw: trimmed, url: trimmed, mono};
  }
  return {kind: 'url', label: display, raw: trimmed, url: trimmed, mono};
}

/** Classify a bare domain (like `tomorrowsee.com` or `github.com/org/repo/pull/81`). */
export function classifyBareDomain(raw: string, mono = false): InlineEntity | null {
  const text = raw.trim();
  if (!text || /\s/.test(text) || text.includes('://') || text.includes('@')) return null;
  const match = /^([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+)(\/[^\s<>'"`（）()[\]{}]*)?$/i.exec(text);
  if (!match) return null;
  const host = match[1].toLowerCase();
  const labels = host.split('.');
  const tld = labels[labels.length - 1];
  if (!WEB_TLDS.has(tld)) return null;
  // Require the domain name before the TLD to be at least 2 characters and contain at least one letter.
  const second = labels[labels.length - 2];
  if (!second || second.length < 2 || !/[a-z]/.test(second)) return null;
  // Reject file extensions that overlap with TLDs when there is a leading path or dot-prefix.
  if (host.startsWith('.') || host.includes('..')) return null;
  const url = `https://${text}`;
  const entity = classifyWebUrl(url, text, mono);
  if (!entity) return null;
  return {...entity, raw: text};
}

const LINE_SUFFIX_RE = /^(.*?)(?::(\d+)(?:[:-](\d+))?|#L(\d+)(?:-L?(\d+))?)?$/;
const INVALID_PATH_CHARS_RE = /[\s*?<>|"'=;(){}[\]\\]/;

/** Classify a filename or file path (with optional `:line` or `#L10-L20` suffix). */
export function classifyFilePath(raw: string, mono = true): InlineEntity | null {
  const text = raw.trim();
  if (!text || text.includes('://') || text.includes('@') || INVALID_PATH_CHARS_RE.test(text)) return null;
  const split = LINE_SUFFIX_RE.exec(text);
  if (!split) return null;
  const basePath = split[1];
  if (!basePath || basePath.endsWith('/')) return null;
  const slash = basePath.lastIndexOf('/');
  const filename = slash >= 0 ? basePath.slice(slash + 1) : basePath;
  if (!filename || filename === '.' || filename === '..') return null;
  if (slash < 0 && CODE_MEMBER_EXCLUSIONS.has(basePath.toLowerCase())) return null;

  const specialTone = SPECIAL_FILENAMES[filename.toLowerCase()];
  if (specialTone) {
    return {kind: 'file', label: text, raw: text, fileTone: specialTone, mono};
  }

  const dot = filename.lastIndexOf('.');
  if (dot <= 0 || dot === filename.length - 1) return null;
  const stem = filename.slice(0, dot);
  const ext = filename.slice(dot + 1).toLowerCase();
  if (!/[A-Za-z0-9]/.test(stem)) return null;
  const tone = FILE_EXT_TONES[ext];
  if (!tone) return null;
  return {kind: 'file', label: text, raw: text, fileTone: tone, mono};
}

/** Classify a directory path (starts with `/`, `~/`, `./`, or `../`, with no recognized file extension). */
export function classifyFolderPath(raw: string, mono = true): InlineEntity | null {
  const text = raw.trim();
  if (!text || text.includes('://') || text.includes('@') || INVALID_PATH_CHARS_RE.test(text)) return null;
  if (text.startsWith('//')) return null;
  if (classifyFilePath(text, mono)) return null;

  let body: string;
  let isAbsolute = false;
  if (text.startsWith('~/')) {
    body = text.slice(2);
  } else if (text.startsWith('./')) {
    body = text.slice(2);
  } else if (text.startsWith('../')) {
    body = text.slice(3);
  } else if (text.startsWith('/')) {
    isAbsolute = true;
    body = text.slice(1);
  } else {
    return null;
  }

  const trimmedBody = body.replace(/\/+$/, '');
  if (!trimmedBody) return null;
  const segments = trimmedBody.split('/');
  if (segments.some(seg => !seg || !/^[A-Za-z0-9._~+-]+$/.test(seg))) return null;
  // Reject all-numeric paths like `/2026/12/08`.
  if (segments.every(seg => /^\d+$/.test(seg))) return null;

  if (isAbsolute) {
    const trailingSlash = text.endsWith('/');
    if (segments.length < 2 && !trailingSlash && !KNOWN_ROOT_DIRS.has(segments[0])) return null;
  }
  return {kind: 'folder', label: text, raw: text, mono};
}

/** Classify a Git branch name (`origin/main`, `feat/foo-bar`, etc.). */
export function classifyGitBranch(raw: string, mono = true): InlineEntity | null {
  const text = raw.trim();
  if (!text || /\s/.test(text) || text.includes('..') || text.endsWith('/') || text.includes('://')) return null;
  if (classifyFilePath(text, mono)) return null;
  const slash = text.indexOf('/');
  if (slash <= 0 || slash === text.length - 1) return null;
  const prefix = text.slice(0, slash).toLowerCase();
  if (!BRANCH_PREFIXES.has(prefix)) return null;
  const rest = text.slice(slash + 1);
  if (!/^[A-Za-z0-9][A-Za-z0-9._/-]*[A-Za-z0-9]$/.test(rest) && !/^[A-Za-z0-9]$/.test(rest)) return null;
  return {kind: 'git-branch', label: text, raw: text, mono};
}

/** Classify a Git commit SHA (7-40 lowercase hex chars containing both a digit and a hex letter a-f). */
export function classifyGitCommit(raw: string, mono = true): InlineEntity | null {
  const text = raw.trim();
  if (!/^[0-9a-f]{7,40}$/.test(text)) return null;
  if (!/[0-9]/.test(text) || !/[a-f]/.test(text)) return null;
  return {kind: 'git-commit', label: text, raw: text, mono};
}

/** Classify a Markdown link (`[label](url)`). */
export function classifyLink(label: string, url: string | undefined): InlineEntity | null {
  if (!url) return null;
  return classifyWebUrl(url, label, false);
}

/**
 * Classify a Markdown inline code span (`` `value` ``).
 * Returns `null` for ordinary identifiers, commands, error codes, numbers, and prose.
 */
export function classifyInlineCode(value: string): InlineEntity | null {
  const text = value.trim();
  if (!text || text.includes('\n')) return null;

  // 1. PR reference: `PR #81`, `PR#81`
  if (/^PR\s*#\d{1,7}$/i.test(text)) {
    return {kind: 'git-pr', label: text, raw: text, mono: true};
  }

  // No other inline-code entities contain spaces.
  if (/\s/.test(text)) return null;

  // 2. Full web URL
  if (/^https?:\/\//i.test(text)) {
    return classifyWebUrl(text, undefined, true);
  }

  // 3. Bare domain / GitHub path (checked before file path so `.io`/`.co`/`.com` are URLs)
  const domain = classifyBareDomain(text, true);
  if (domain) return domain;

  // 4. File path or filename with known extension
  const file = classifyFilePath(text, true);
  if (file) return file;

  // 5. Directory path
  const folder = classifyFolderPath(text, true);
  if (folder) return folder;

  // 6. Git branch
  const branch = classifyGitBranch(text, true);
  if (branch) return branch;

  // 7. Git commit SHA
  const commit = classifyGitCommit(text, true);
  if (commit) return commit;

  return null;
}

// Boundary lookbehind: start of string, whitespace, CJK, or opening/separator punctuation.
// Excludes `@`, `.`, `/`, `_`, `-`, and ASCII alphanumerics so emails, object properties, and mid-word
// substrings never trigger a match.
const PRE = String.raw`(?<![A-Za-z0-9_@./-])`;
const BARE_URL_SRC = String.raw`https?:\/\/[^\s<>"'\x60\u3000-\u303F\uFF01-\uFF0F\uFF1A-\uFF20\uFF3B-\uFF40\uFF5B-\uFF65]+`;
const PR_REF_SRC = String.raw`PR\s*#\d{1,7}`;
const HASH_PR_SRC = String.raw`#\d{1,6}(?![0-9A-Za-z_-])`;
const PATH_SRC = String.raw`(?:~\/|\.\.\/|\.\/|\/)[A-Za-z0-9._~+-]+(?:\/[A-Za-z0-9._~+-]+)*\/?(?::\d+(?:[:-]\d+)?|#L\d+(?:-L?\d+)?)?`;
const REL_OR_DOMAIN_OR_BRANCH_SRC = String.raw`[A-Za-z0-9][A-Za-z0-9._/-]*[A-Za-z0-9](?::\d+(?:[:-]\d+)?|#L\d+(?:-L?\d+)?)?`;
const COMMIT_SRC = String.raw`[0-9a-f]{7,40}(?![0-9A-Za-z_-])`;

const PROSE_TOKEN_RE = new RegExp(
  `${PRE}(?:(${BARE_URL_SRC})|(${PR_REF_SRC})|(${HASH_PR_SRC})|(${PATH_SRC})|(${REL_OR_DOMAIN_OR_BRANCH_SRC})|(${COMMIT_SRC}))`,
  'gi',
);

const TRAILING_PUNCT_RE = /[.,:;!?*_~'"\u3000-\u303F\uFF01-\uFF0F\uFF1A-\uFF20\uFF3B-\uFF40\uFF5B-\uFF65]+$/;

function trimTrailingPunctuation(token: string): string {
  return token.replace(TRAILING_PUNCT_RE, '');
}

/**
 * Tokenize a plain prose text node into alternating plain text and recognized inline entities.
 * `gitContext` enables standalone `#82` PR references and bare commit SHAs when the enclosing
 * paragraph discusses Git / PRs.
 */
export function tokenizeInlineText(text: string, gitContext = false): InlineTextPart[] {
  if (!text || !hasPotentialInlineEntity(text)) {
    return text ? [{kind: 'text', text}] : [];
  }
  const hasGit = gitContext || GIT_CONTEXT_RE.test(text);
  const parts: InlineTextPart[] = [];
  const pushText = (chunk: string) => {
    if (!chunk) return;
    const last = parts[parts.length - 1];
    if (last?.kind === 'text') last.text += chunk;
    else parts.push({kind: 'text', text: chunk});
  };

  let copied = 0;
  PROSE_TOKEN_RE.lastIndex = 0;
  for (const match of text.matchAll(PROSE_TOKEN_RE)) {
    const start = match.index;
    if (start < copied) continue;
    const [full, bareUrl, prRef, hashPr, absPath, relToken, commitToken] = match;
    let entity: InlineEntity | null = null;
    let consumed = full.length;

    if (bareUrl) {
      const cleaned = trimBare(bareUrl);
      entity = classifyWebUrl(cleaned, undefined, false);
      consumed = cleaned.length;
    } else if (prRef) {
      entity = {kind: 'git-pr', label: prRef, raw: prRef, mono: true};
    } else if (hashPr) {
      if (hasGit) {
        entity = {kind: 'git-pr', label: hashPr, raw: hashPr, mono: true};
      }
    } else if (absPath) {
      const cleaned = trimTrailingPunctuation(absPath);
      entity = classifyFilePath(cleaned, true) ?? classifyFolderPath(cleaned, true);
      consumed = cleaned.length;
    } else if (relToken) {
      const cleaned = trimTrailingPunctuation(relToken);
      consumed = cleaned.length;
      if (cleaned.includes('.') || cleaned.includes('/')) {
        // Check order: bare domain -> file path -> git branch -> commit (if 7-40 hex matched relToken)
        entity = classifyBareDomain(cleaned, false)
          ?? classifyFilePath(cleaned, true)
          ?? classifyGitBranch(cleaned, true);
      } else if (hasGit) {
        entity = classifyGitCommit(cleaned, true);
      }
    } else if (commitToken && hasGit) {
      entity = classifyGitCommit(commitToken, true);
    }

    if (!entity) continue;
    pushText(text.slice(copied, start));
    parts.push({kind: 'entity', entity});
    copied = start + consumed;
  }

  pushText(text.slice(copied));
  return parts;
}

/** True when a plain paragraph/block has Git/PR context for `#123` and bare commit SHA recognition. */
export const hasGitContext = (text: string): boolean => GIT_CONTEXT_RE.test(text);

// ---------------------------------------------------------------------------------------------------------------------
// Inline chip geometry.
//
// A chip is an inline attachment inside a React Native <Text>. On Android the paragraph is laid out by StaticLayout,
// which treats the attachment as one unbreakable glyph: it can move it to the next line, but it can never shrink or
// wrap it. A chip wider than the space it is given therefore runs straight through the bubble's right edge. The chip's
// width must be bounded by the real content width of the block it sits in (bubble or document page, minus every list /
// quote indent above it), with room left for the punctuation that Unicode line breaking glues to it ("（", "）", "：").
// ---------------------------------------------------------------------------------------------------------------------

/** Room kept beside a chip for the characters line breaking will not separate from it: two CJK glyphs at 16 dp. */
export const CHIP_LINE_RESERVE = 32;
/** The narrowest a chip is made before it simply takes the whole (tiny) line. */
export const CHIP_MIN_WIDTH = 96;
/** The widest a chip ever gets, even on tablets: a path label longer than this reads worse, not better. */
export const CHIP_MAX_WIDTH = 340;
/** Chip chrome outside the label: 5 dp padding × 2, 12.5 dp icon, 4 dp gap, hairline borders, 2 dp margin × 2. */
export const CHIP_CHROME_WIDTH = 32;
/** Indent a Markdown list item takes from its content: 8 dp padding, 20 dp marker, 4 dp marker margin. */
export const MARKDOWN_LIST_INDENT = 32;
/** Indent a Markdown blockquote takes from its content: 3 dp rule and 10 dp padding on both sides. */
export const MARKDOWN_QUOTE_INDENT = 23;

/**
 * The widest an inline chip may be inside a block whose content is [available] dp wide. Never wider than the block
 * itself, whatever the clamps say.
 */
export function inlineChipMaxWidth(available: number): number {
  if (!Number.isFinite(available) || available <= 0) return CHIP_MIN_WIDTH;
  const width = Math.min(CHIP_MAX_WIDTH, Math.max(CHIP_MIN_WIDTH, available - CHIP_LINE_RESERVE));
  return Math.floor(Math.min(width, available));
}

const WIDE_CHAR_RE = /[ᄀ-ᅟ⺀-꓏가-힣豈-﫿︰-﹏＀-｠￠-￦]/u;

/** A conservative estimate of a label's drawn width: wide (CJK / full-width) glyphs take a full em. */
export function estimateLabelWidth(label: string, fontSize: number, mono: boolean): number {
  const narrow = fontSize * (mono ? 0.62 : 0.58);
  let width = 0;
  for (const char of label) width += WIDE_CHAR_RE.test(char) ? fontSize : narrow;
  return width;
}

const ELLIPSIS = '…';

function truncateMiddle(text: string, fits: (candidate: string) => boolean): string {
  const chars = Array.from(text);
  // Keep the end (an extension, a final word) a little longer than the start.
  for (let keep = chars.length - 1; keep >= 2; keep--) {
    const tail = Math.ceil(keep * 0.6);
    const head = keep - tail;
    const candidate = chars.slice(0, head).join('') + ELLIPSIS + chars.slice(chars.length - tail).join('');
    if (fits(candidate)) return candidate;
  }
  return chars.length > 0 ? ELLIPSIS + chars[chars.length - 1] : text;
}

/**
 * The label a chip shows in [labelWidth] dp. A path keeps what identifies it — the file or last directory name and as
 * many parents as fit, behind "…/" — instead of a mid-string cut that hides the name; a name that is still too long
 * is cut in the middle, keeping its extension. Short labels and non-path entities come back unchanged.
 */
export function compactEntityLabel(entity: Pick<InlineEntity, 'kind' | 'label' | 'mono'>, labelWidth: number, fontSize: number): string {
  const {label} = entity;
  const fits = (candidate: string) => estimateLabelWidth(candidate, fontSize, entity.mono) <= labelWidth;
  if (fits(label)) return label;
  if (entity.kind === 'file' || entity.kind === 'folder') {
    // Splitting on "/" keeps a ":line" / ":line:col" suffix with the file name it belongs to.
    const trailingSlash = label.length > 1 && label.endsWith('/');
    const body = trailingSlash ? label.slice(0, -1) : label;
    const segments = body.split('/').filter(Boolean);
    if (segments.length > 1) {
      for (let count = segments.length - 1; count >= 1; count--) {
        const candidate = `${ELLIPSIS}/${segments.slice(segments.length - count).join('/')}${trailingSlash ? '/' : ''}`;
        if (fits(candidate)) return candidate;
      }
    }
    const name = segments[segments.length - 1] ?? body;
    const prefix = segments.length > 1 ? `${ELLIPSIS}/` : '';
    return prefix + truncateMiddle(name, candidate => fits(prefix + candidate));
  }
  return truncateMiddle(label, fits);
}
