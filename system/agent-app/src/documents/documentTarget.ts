/**
 * Pure document target parser and path/line utilities for the fullscreen document viewer.
 * Free of React and React Native imports so it runs directly in Node tests.
 */

export interface DocumentTarget {
  /** Normalized path without `:line` or `#L...` suffix. */
  path: string;
  /** 1-based start line, if present. */
  line?: number;
  /** 1-based inclusive end line, if a range was specified (e.g. `#L10-L20` or `:10-20`). */
  endLine?: number;
  /** 1-based column, if specified (e.g. `:42:10`). */
  column?: number;
  /** Original raw input string. */
  raw: string;
}

const HASH_LINE_RE = /^(.*?)#L(\d+)(?:-L?(\d+))?$/i;
const COLON_RANGE_RE = /^(.*?):(\d+)-(\d+)$/;
const COLON_LINE_COL_RE = /^(.*?):(\d+)(?::(\d+))?$/;

/**
 * Parse a file path reference that may carry `:line`, `:line:col`, `:start-end`, `#L10`, or `#L10-L20`.
 */
export function parseDocumentTarget(raw: string): DocumentTarget {
  const trimmed = raw.trim();
  if (!trimmed) return {path: '', raw: trimmed};

  const hashMatch = HASH_LINE_RE.exec(trimmed);
  if (hashMatch && hashMatch[1]) {
    const start = Number(hashMatch[2]);
    const endRaw = hashMatch[3] ? Number(hashMatch[3]) : undefined;
    if (Number.isFinite(start) && start > 0) {
      if (endRaw !== undefined && Number.isFinite(endRaw) && endRaw > 0) {
        const [line, endLine] = start <= endRaw ? [start, endRaw] : [endRaw, start];
        return {path: hashMatch[1], line, ...(endLine !== line ? {endLine} : {}), raw: trimmed};
      }
      return {path: hashMatch[1], line: start, raw: trimmed};
    }
  }

  const rangeMatch = COLON_RANGE_RE.exec(trimmed);
  if (rangeMatch && rangeMatch[1] && !rangeMatch[1].endsWith(':/')) {
    const start = Number(rangeMatch[2]);
    const endRaw = Number(rangeMatch[3]);
    if (Number.isFinite(start) && start > 0 && Number.isFinite(endRaw) && endRaw > 0) {
      const [line, endLine] = start <= endRaw ? [start, endRaw] : [endRaw, start];
      return {path: rangeMatch[1], line, ...(endLine !== line ? {endLine} : {}), raw: trimmed};
    }
  }

  const colonMatch = COLON_LINE_COL_RE.exec(trimmed);
  if (colonMatch && colonMatch[1] && !colonMatch[1].endsWith(':/')) {
    const line = Number(colonMatch[2]);
    const column = colonMatch[3] ? Number(colonMatch[3]) : undefined;
    if (Number.isFinite(line) && line > 0) {
      return {
        path: colonMatch[1],
        line,
        ...(column !== undefined && Number.isFinite(column) && column > 0 ? {column} : {}),
        raw: trimmed,
      };
    }
  }

  return {path: trimmed, raw: trimmed};
}

/** Extract the display filename (basename) from a file path or URI. */
export function fileNameOf(path: string): string {
  const clean = path.replace(/[?#].*$/, '').replace(/\/+$/, '');
  const slash = Math.max(clean.lastIndexOf('/'), clean.lastIndexOf('\\'));
  return slash >= 0 ? clean.slice(slash + 1) : clean;
}

/** Extract lowercase file extension without leading dot, or `''` if none. */
export function fileExtensionOf(path: string): string {
  const name = fileNameOf(path);
  const dot = name.lastIndexOf('.');
  if (dot <= 0 || dot === name.length - 1) return '';
  return name.slice(dot + 1).toLowerCase();
}

/** Format a 1-based line or range as `L10` or `L10–L20`. */
export function formatLineRange(line?: number, endLine?: number): string {
  if (!line || line <= 0) return '';
  if (endLine && endLine > line) return `L${line}–L${endLine}`;
  return `L${line}`;
}

/** True when 1-based `lineNumber` falls within `[start, end ?? start]`. */
export function isLineHighlighted(lineNumber: number, start?: number, end?: number): boolean {
  if (!start || start <= 0) return false;
  const hi = end && end >= start ? end : start;
  return lineNumber >= start && lineNumber <= hi;
}

/**
 * True when `path` is an absolute filesystem path (`/`), home-relative (`~/`), or URI (`scheme://`).
 */
export function isAbsoluteOrUriPath(path: string): boolean {
  const trimmed = path.trim();
  return (
    trimmed.startsWith('/') ||
    trimmed.startsWith('~/') ||
    /^[a-z][a-z0-9+.-]*:\/\//i.test(trimmed)
  );
}

/**
 * Resolve a relative file path against an optional working directory (`defaultCwd`).
 * Leaves absolute paths (`/`), home-relative (`~/`), and URIs (`file://`, `content://`, `http://`) untouched.
 */
export function resolveDocumentPath(path: string, defaultCwd?: string): string {
  const trimmed = path.trim();
  if (!trimmed) return '';
  if (isAbsoluteOrUriPath(trimmed)) {
    return trimmed;
  }
  const cwd = defaultCwd?.trim().replace(/\/+$/, '');
  if (!cwd) return trimmed;
  const rel = trimmed.replace(/^\.\//, '');
  return `${cwd}/${rel}`;
}

/** Human-readable byte size string. */
export function formatByteSize(bytes: number | undefined): string {
  if (bytes === undefined || !Number.isFinite(bytes) || bytes < 0) return '';
  if (bytes < 1024) return `${Math.round(bytes)} B`;
  const kb = bytes / 1024;
  if (kb < 1024) return `${kb < 10 ? kb.toFixed(1) : Math.round(kb)} KB`;
  const mb = kb / 1024;
  if (mb < 1024) return `${mb < 10 ? mb.toFixed(1) : Math.round(mb)} MB`;
  const gb = mb / 1024;
  return `${gb.toFixed(1)} GB`;
}

export type FileOpenHandler = (path: string, line?: number, endLine?: number) => void;

/**
 * Pure click dispatcher for a Markdown inline entity chip.
 * Returns `true` and invokes `onOpenFile(path, line, endLine)` when the entity is a file path chip.
 */
export function dispatchFileEntityOpen(
  entity: {kind: string; raw: string},
  onOpenFile?: FileOpenHandler | null,
): boolean {
  if (entity.kind !== 'file' || !onOpenFile) return false;
  const parsed = parseDocumentTarget(entity.raw);
  if (!parsed.path) return false;
  onOpenFile(parsed.path, parsed.line, parsed.endLine);
  return true;
}
