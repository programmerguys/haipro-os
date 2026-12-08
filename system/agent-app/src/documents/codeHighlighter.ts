/**
 * Lightweight, zero-dependency syntax tokenizer for the fullscreen code & diff viewer.
 * Supports keywords, comments, strings, numbers, JSON/YAML keys, and unified diff (+/-/@) lines.
 * Free of React and React Native imports so it runs directly in Node tests.
 */
import type {CodeLanguage} from './documentFormat.ts';

export type TokenKind =
  | 'plain'
  | 'keyword'
  | 'string'
  | 'number'
  | 'comment'
  | 'property'
  | 'type'
  | 'diffAdd'
  | 'diffDel'
  | 'diffHunk'
  | 'diffMeta';

export type LineKind = 'normal' | 'diffAdd' | 'diffDel' | 'diffHunk' | 'diffMeta';

export interface CodeToken {
  kind: TokenKind;
  text: string;
}

export interface HighlightedLine {
  lineNumber: number;
  lineKind: LineKind;
  tokens: CodeToken[];
}

/** Cap full syntax tokenization for very large files so rendering stays responsive on mobile. */
export const MAX_HIGHLIGHTED_LINES = 4000;

const KEYWORDS_BY_LANG: Partial<Record<CodeLanguage, ReadonlySet<string>>> = {
  typescript: new Set([
    'import', 'export', 'from', 'default', 'as', 'type', 'interface', 'enum', 'namespace', 'declare',
    'const', 'let', 'var', 'function', 'class', 'extends', 'implements', 'new', 'this', 'super',
    'return', 'if', 'else', 'for', 'of', 'in', 'while', 'do', 'switch', 'case', 'break', 'continue',
    'try', 'catch', 'finally', 'throw', 'async', 'await', 'yield', 'void', 'typeof', 'keyof', 'readonly',
    'public', 'private', 'protected', 'static', 'abstract', 'true', 'false', 'null', 'undefined',
  ]),
  javascript: new Set([
    'import', 'export', 'from', 'default', 'as', 'const', 'let', 'var', 'function', 'class', 'extends',
    'new', 'this', 'super', 'return', 'if', 'else', 'for', 'of', 'in', 'while', 'do', 'switch', 'case',
    'break', 'continue', 'try', 'catch', 'finally', 'throw', 'async', 'await', 'yield', 'void', 'typeof',
    'true', 'false', 'null', 'undefined',
  ]),
  kotlin: new Set([
    'package', 'import', 'class', 'interface', 'object', 'data', 'sealed', 'enum', 'fun', 'val', 'var',
    'override', 'open', 'private', 'public', 'protected', 'internal', 'companion', 'suspend', 'inline',
    'return', 'if', 'else', 'when', 'for', 'while', 'do', 'try', 'catch', 'finally', 'throw', 'is', 'as',
    'in', 'by', 'lateinit', 'const', 'true', 'false', 'null', 'this', 'super', 'it',
  ]),
  java: new Set([
    'package', 'import', 'class', 'interface', 'enum', 'record', 'extends', 'implements', 'public', 'private',
    'protected', 'static', 'final', 'abstract', 'synchronized', 'volatile', 'void', 'return', 'if', 'else',
    'switch', 'case', 'default', 'for', 'while', 'do', 'try', 'catch', 'finally', 'throw', 'throws', 'new',
    'this', 'super', 'true', 'false', 'null', 'boolean', 'int', 'long', 'double', 'float', 'char', 'byte',
  ]),
  python: new Set([
    'import', 'from', 'as', 'def', 'class', 'return', 'yield', 'if', 'elif', 'else', 'for', 'in', 'while',
    'break', 'continue', 'pass', 'try', 'except', 'finally', 'raise', 'with', 'lambda', 'async', 'await',
    'and', 'or', 'not', 'is', 'None', 'True', 'False', 'global', 'nonlocal', 'assert', 'del',
  ]),
  go: new Set([
    'package', 'import', 'func', 'type', 'struct', 'interface', 'map', 'chan', 'var', 'const', 'return',
    'if', 'else', 'for', 'range', 'switch', 'case', 'default', 'select', 'go', 'defer', 'break', 'continue',
    'fallthrough', 'true', 'false', 'nil', 'iota',
  ]),
  rust: new Set([
    'use', 'mod', 'pub', 'fn', 'let', 'mut', 'const', 'static', 'struct', 'enum', 'trait', 'impl', 'type',
    'where', 'for', 'in', 'loop', 'while', 'if', 'else', 'match', 'return', 'break', 'continue', 'async',
    'await', 'move', 'ref', 'as', 'unsafe', 'extern', 'crate', 'self', 'Self', 'super', 'true', 'false',
  ]),
  swift: new Set([
    'import', 'struct', 'class', 'enum', 'protocol', 'extension', 'actor', 'func', 'let', 'var', 'public',
    'private', 'fileprivate', 'internal', 'open', 'static', 'final', 'override', 'mutating', 'async', 'await',
    'throws', 'try', 'catch', 'throw', 'return', 'if', 'else', 'guard', 'switch', 'case', 'default', 'for',
    'in', 'while', 'repeat', 'break', 'continue', 'self', 'Self', 'super', 'true', 'false', 'nil',
  ]),
  c: new Set([
    'include', 'define', 'ifdef', 'ifndef', 'endif', 'struct', 'union', 'enum', 'typedef', 'const', 'static',
    'extern', 'inline', 'volatile', 'void', 'int', 'long', 'short', 'char', 'float', 'double', 'bool',
    'unsigned', 'signed', 'auto', 'class', 'namespace', 'template', 'typename', 'return', 'if', 'else',
    'for', 'while', 'do', 'switch', 'case', 'default', 'break', 'continue', 'sizeof', 'true', 'false', 'nullptr', 'NULL',
  ]),
  shell: new Set([
    'if', 'then', 'else', 'elif', 'fi', 'for', 'in', 'do', 'done', 'while', 'until', 'case', 'esac',
    'function', 'return', 'exit', 'local', 'export', 'readonly', 'set', 'unset', 'shift', 'true', 'false',
  ]),
  sql: new Set([
    'SELECT', 'FROM', 'WHERE', 'JOIN', 'LEFT', 'RIGHT', 'INNER', 'OUTER', 'ON', 'AS', 'INSERT', 'INTO',
    'VALUES', 'UPDATE', 'SET', 'DELETE', 'CREATE', 'TABLE', 'INDEX', 'DROP', 'ALTER', 'ADD', 'PRIMARY',
    'KEY', 'NOT', 'NULL', 'AND', 'OR', 'ORDER', 'BY', 'GROUP', 'HAVING', 'LIMIT', 'OFFSET', 'DISTINCT',
    'select', 'from', 'where', 'join', 'left', 'right', 'inner', 'on', 'as', 'insert', 'into', 'values',
    'update', 'set', 'delete', 'create', 'table', 'index', 'drop', 'alter', 'not', 'null', 'and', 'or', 'order', 'by', 'limit',
  ]),
  json: new Set(['true', 'false', 'null']),
  yaml: new Set(['true', 'false', 'null', 'yes', 'no']),
};

function commentPrefixFor(language: CodeLanguage): string | null {
  switch (language) {
    case 'python':
    case 'shell':
    case 'yaml':
      return '#';
    case 'sql':
      return '--';
    case 'plain':
    case 'json':
    case 'diff':
    case 'markup':
      return null;
    default:
      return '//';
  }
}

function tokenizeDiffLine(line: string): {lineKind: LineKind; tokens: CodeToken[]} {
  if (
    line.startsWith('diff --git ') ||
    line.startsWith('index ') ||
    line.startsWith('--- ') ||
    line.startsWith('+++ ') ||
    line.startsWith('new file mode ') ||
    line.startsWith('deleted file mode ')
  ) {
    return {lineKind: 'diffMeta', tokens: [{kind: 'diffMeta', text: line}]};
  }
  if (line.startsWith('@@')) {
    return {lineKind: 'diffHunk', tokens: [{kind: 'diffHunk', text: line}]};
  }
  if (line.startsWith('+')) {
    return {lineKind: 'diffAdd', tokens: [{kind: 'diffAdd', text: line}]};
  }
  if (line.startsWith('-')) {
    return {lineKind: 'diffDel', tokens: [{kind: 'diffDel', text: line}]};
  }
  return {lineKind: 'normal', tokens: [{kind: 'plain', text: line}]};
}

function tokenizeYamlLine(line: string): CodeToken[] {
  const tokens: CodeToken[] = [];
  const commentIdx = findUnquotedPrefix(line, '#');
  const codePart = commentIdx >= 0 ? line.slice(0, commentIdx) : line;
  const commentPart = commentIdx >= 0 ? line.slice(commentIdx) : '';

  const keyMatch = /^(\s*(?:-\s+)?)([A-Za-z0-9_.-]+)(\s*:)(.*)$/.exec(codePart);
  if (keyMatch) {
    if (keyMatch[1]) tokens.push({kind: 'plain', text: keyMatch[1]});
    tokens.push({kind: 'property', text: keyMatch[2]});
    tokens.push({kind: 'plain', text: keyMatch[3]});
    if (keyMatch[4]) tokens.push(...tokenizeCodeSegment(keyMatch[4], 'yaml'));
  } else if (codePart) {
    tokens.push(...tokenizeCodeSegment(codePart, 'yaml'));
  }

  if (commentPart) tokens.push({kind: 'comment', text: commentPart});
  return tokens.length ? tokens : [{kind: 'plain', text: line}];
}

function findUnquotedPrefix(line: string, prefix: string): number {
  let quote: string | null = null;
  for (let i = 0; i <= line.length - prefix.length; i++) {
    const ch = line[i];
    if (quote) {
      if (ch === '\\') { i++; continue; }
      if (ch === quote) quote = null;
      continue;
    }
    if (ch === '"' || ch === "'" || ch === '`') {
      quote = ch;
      continue;
    }
    if (line.startsWith(prefix, i)) {
      if (prefix === '#' && i > 0 && !/\s/.test(line[i - 1])) continue;
      return i;
    }
  }
  return -1;
}

const CODE_TOKEN_RE = /"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|`(?:\\.|[^`\\])*`|\b0x[0-9a-fA-F]+\b|\b\d+(?:\.\d+)?\b|\b[A-Za-z_$][A-Za-z0-9_$]*\b/g;

function tokenizeCodeSegment(segment: string, language: CodeLanguage): CodeToken[] {
  const keywords = KEYWORDS_BY_LANG[language];
  const tokens: CodeToken[] = [];
  let cursor = 0;
  CODE_TOKEN_RE.lastIndex = 0;

  for (const match of segment.matchAll(CODE_TOKEN_RE)) {
    const start = match.index;
    const text = match[0];
    if (start > cursor) {
      tokens.push({kind: 'plain', text: segment.slice(cursor, start)});
    }
    const first = text[0];
    if (first === '"' || first === "'" || first === '`') {
      if (language === 'json' && /^\s*:/.test(segment.slice(start + text.length))) {
        tokens.push({kind: 'property', text});
      } else {
        tokens.push({kind: 'string', text});
      }
    } else if (first >= '0' && first <= '9') {
      tokens.push({kind: 'number', text});
    } else if (keywords?.has(text)) {
      tokens.push({kind: 'keyword', text});
    } else if (language !== 'json' && language !== 'yaml' && /^[A-Z][A-Za-z0-9_]*$/.test(text) && text.length > 1) {
      tokens.push({kind: 'type', text});
    } else {
      tokens.push({kind: 'plain', text});
    }
    cursor = start + text.length;
  }

  if (cursor < segment.length) {
    tokens.push({kind: 'plain', text: segment.slice(cursor)});
  }
  return tokens;
}

/** Tokenize a full document string into line-numbered syntax tokens. */
export function tokenizeCodeLines(content: string, language: CodeLanguage): HighlightedLine[] {
  const rawLines = content.replace(/\r\n/g, '\n').split('\n');
  const shouldHighlight = language !== 'plain' && rawLines.length <= MAX_HIGHLIGHTED_LINES;
  const commentPrefix = commentPrefixFor(language);

  return rawLines.map((line, index) => {
    const lineNumber = index + 1;
    if (!shouldHighlight) {
      return {lineNumber, lineKind: 'normal', tokens: [{kind: 'plain', text: line}]};
    }
    if (language === 'diff') {
      const {lineKind, tokens} = tokenizeDiffLine(line);
      return {lineNumber, lineKind, tokens};
    }
    if (language === 'yaml') {
      return {lineNumber, lineKind: 'normal', tokens: tokenizeYamlLine(line)};
    }
    if (commentPrefix) {
      const commentIdx = findUnquotedPrefix(line, commentPrefix);
      if (commentIdx === 0) {
        return {lineNumber, lineKind: 'normal', tokens: [{kind: 'comment', text: line}]};
      }
      if (commentIdx > 0) {
        const before = tokenizeCodeSegment(line.slice(0, commentIdx), language);
        return {
          lineNumber,
          lineKind: 'normal',
          tokens: [...before, {kind: 'comment', text: line.slice(commentIdx)}],
        };
      }
    }
    return {
      lineNumber,
      lineKind: 'normal',
      tokens: line ? tokenizeCodeSegment(line, language) : [{kind: 'plain', text: ''}],
    };
  });
}
