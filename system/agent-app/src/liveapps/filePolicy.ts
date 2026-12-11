/**
 * What the live Files page may ask for. The page never names a filesystem path: it names one of a
 * few logical roots (`workspace`, `documents`, …) plus a relative path inside it, and native maps the
 * root to a directory it owns. This module refuses, before anything reaches native, every relative
 * path that could climb out of the root or point at secrets; native re-checks with canonical paths
 * (defence in depth — this side alone is never the boundary).
 *
 * Pure: no React Native import, so node tests pin it.
 */

export const FILE_ROOTS = ['workspace', 'documents', 'downloads', 'pictures'] as const;
export type FileRoot = typeof FILE_ROOTS[number];

export const PATH_MAX_LENGTH = 512;
export const PATH_MAX_DEPTH = 16;

export type PathCheck = {ok: true; segments: string[]; path: string} | {ok: false; error: PathError};
export type PathError = 'ROOT_UNKNOWN' | 'PATH_INVALID' | 'PATH_TRAVERSAL' | 'PATH_SENSITIVE' | 'PATH_TOO_LONG';

/** Names that are never listed or entered, whatever their case. */
const SENSITIVE_NAMES = new Set([
  '.ssh', '.gnupg', '.gpg', '.aws', '.azure', '.kube', '.docker', '.config', '.android', '.git', '.npmrc', '.netrc', '.pgpass',
  '.env', 'auth.json', 'credentials', 'credentials.json', 'secrets', 'secrets.json', 'id_rsa', 'id_ed25519', 'id_ecdsa',
  'shared_prefs', 'databases', 'keystore', 'keychain', 'wallet', 'cookies', 'login data',
]);
const SENSITIVE_SUFFIXES = ['.pem', '.key', '.p12', '.pfx', '.jks', '.keystore', '.pk8', '.kdbx', '.ovpn', '.env'];

export function isFileRoot(value: unknown): value is FileRoot {
  return typeof value === 'string' && (FILE_ROOTS as readonly string[]).includes(value);
}

/** True for a single entry name the page must neither show nor open. */
export function isSensitiveName(name: string): boolean {
  const lower = name.toLowerCase();
  if (SENSITIVE_NAMES.has(lower)) return true;
  if (lower.startsWith('.env.')) return true;
  return SENSITIVE_SUFFIXES.some(suffix => lower.endsWith(suffix));
}

/**
 * Validates a relative path inside a root. Rejects (never "cleans up"):
 * absolute paths, `~`, drive letters, backslashes, NUL/control chars, `.`/`..` segments, percent-encoded
 * separators or dots (a native side that decodes once more must not see a traversal), and sensitive names.
 */
export function checkRelativePath(raw: unknown): PathCheck {
  if (typeof raw !== 'string') return {ok: false, error: 'PATH_INVALID'};
  if (raw.length > PATH_MAX_LENGTH) return {ok: false, error: 'PATH_TOO_LONG'};
  if (raw === '' || raw === '/') return {ok: true, segments: [], path: ''};
  if (/[\u0000-\u001f\u007f\\]/.test(raw)) return {ok: false, error: 'PATH_INVALID'};
  if (/%/.test(raw)) return {ok: false, error: 'PATH_INVALID'};
  if (raw.startsWith('/') || raw.startsWith('~') || /^[a-zA-Z]:/.test(raw) || /^[a-z][a-z0-9+.-]*:/i.test(raw)) return {ok: false, error: 'PATH_TRAVERSAL'};
  const segments = raw.split('/').filter((segment, i, all) => !(segment === '' && i === all.length - 1));
  if (segments.length > PATH_MAX_DEPTH) return {ok: false, error: 'PATH_TOO_LONG'};
  for (const segment of segments) {
    if (segment === '' ) return {ok: false, error: 'PATH_INVALID'};
    // Fullwidth / one-dot-leader lookalikes some filesystems fold to '.'.
    const folded = segment.replace(/[．․]/g, '.');
    if (folded === '.' || folded === '..' || /^\.+$/.test(folded.trim())) return {ok: false, error: 'PATH_TRAVERSAL'};
    if (isSensitiveName(folded)) return {ok: false, error: 'PATH_SENSITIVE'};
  }
  return {ok: true, segments, path: segments.join('/')};
}

/** `parent` of a checked path ('' for the root itself). */
export function parentPath(path: string): string {
  const segments = path.split('/').filter(Boolean);
  segments.pop();
  return segments.join('/');
}

export function joinPath(path: string, name: string): PathCheck {
  return checkRelativePath(path ? `${path}/${name}` : name);
}
