/**
 * Pure document gateway client logic: request building, defensive response normalization,
 * and structured error classification for `files/read` and `artifacts/read`.
 * Free of React and React Native imports so it runs directly in Node tests.
 */
import {classifyDocumentFormat, inferMimeType, type DocumentFormat} from './documentFormat.ts';
import {fileNameOf, isAbsoluteOrUriPath, parseDocumentTarget, resolveDocumentPath} from './documentTarget.ts';

export type DocumentErrorCode =
  | 'INVALID_PATH'
  | 'NOT_FOUND'
  | 'TOO_LARGE'
  | 'SENSITIVE_BLOCKED'
  | 'UNSUPPORTED_ACTION'
  | 'UNAVAILABLE';

export class DocumentReadError extends Error {
  readonly code: DocumentErrorCode;
  readonly rawCode?: string;

  constructor(code: DocumentErrorCode, message: string, rawCode?: string) {
    super(message);
    this.name = 'DocumentReadError';
    this.code = code;
    this.rawCode = rawCode;
  }
}

export interface DocumentOpenRequest {
  /** File path (may contain `:line` or `#L10-L20`). */
  path?: string;
  /** Optional artifact ID when opening an artifact via `artifacts/read`. */
  artifactId?: string;
  /** Optional display title override. */
  title?: string;
  /** Optional target node ID (e.g. Mac mini or local Android device). */
  nodeId?: string;
  /** Optional default working directory used to resolve relative paths. */
  cwd?: string;
  /** Optional 1-based start line to highlight and scroll to. */
  line?: number;
  /** Optional 1-based inclusive end line. */
  endLine?: number;
  /** Optional MIME type hint. */
  mimeType?: string;
  /** Optional pre-loaded UTF-8 text content (skips gateway call when supplied). */
  content?: string;
  /** Optional pre-loaded base64 payload (skips gateway call when supplied). */
  base64?: string;
  /** Optional local URI (`file://` or `content://`) for direct preview / system handoff. */
  localUri?: string;
  /** True when a bare filename could not be resolved to any absolute path; skips `files/read`. */
  unresolved?: boolean;
}

export interface DocumentPayload {
  path: string;
  title: string;
  format: DocumentFormat;
  mimeType: string;
  content?: string;
  base64?: string;
  localUri?: string;
  sizeBytes?: number;
  truncated?: boolean;
  nodeId?: string;
  nodeName?: string;
  artifactId?: string;
  line?: number;
  endLine?: number;
}

export type DocumentGatewayCaller = (
  action: 'files/read' | 'artifacts/read',
  params: Record<string, unknown>,
) => Promise<Record<string, unknown>>;

export interface ArtifactSummary {
  artifactId: string;
  title: string;
  summary?: string;
  path: string;
  mimeType?: string;
  sizeBytes?: number;
  nodeId?: string;
  conversationId?: string;
  projectId?: string;
  createdAt?: number;
}

export interface ArtifactListRequest {
  conversationId?: string;
  projectId?: string;
  limit?: number;
}

export interface ArtifactListResult {
  artifacts: ArtifactSummary[];
  total: number;
  truncated: boolean;
}

export type ArtifactListGatewayCaller = (
  action: 'artifacts/list',
  params: Record<string, unknown>,
) => Promise<Record<string, unknown>>;

function asRecord(value: unknown): Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : {};
}

function pickString(...values: unknown[]): string | undefined {
  for (const value of values) {
    if (typeof value === 'string' && value.length > 0) return value;
  }
  return undefined;
}

function pickNumber(...values: unknown[]): number | undefined {
  for (const value of values) {
    if (typeof value === 'number' && Number.isFinite(value) && value >= 0) return value;
  }
  return undefined;
}

/** Map gateway/native/filesystem error codes and messages into UI-friendly error categories. */
export function classifyDocumentError(error: unknown): DocumentReadError {
  if (error instanceof DocumentReadError) return error;
  const obj = asRecord(error);
  const rawCode = typeof obj.code === 'string' ? obj.code.trim().toUpperCase() : '';
  const message = error instanceof Error ? error.message : typeof obj.message === 'string' ? obj.message : String(error ?? '');
  const haystack = `${rawCode} ${message}`.toLowerCase();

  if (
    rawCode === 'INVALID_PATH' ||
    rawCode === 'FILE_PATH_INVALID' ||
    rawCode === 'PATH_REQUIRED' ||
    rawCode === 'UNSUPPORTED_PARAMETER' ||
    rawCode === 'FILE_NOT_REGULAR' ||
    haystack.includes('invalid_path') ||
    haystack.includes('file_path_invalid') ||
    haystack.includes('path_required') ||
    haystack.includes('invalid path') ||
    haystack.includes('absolute') ||
    haystack.includes('not a regular file')
  ) {
    return new DocumentReadError('INVALID_PATH', message || 'Invalid file path', rawCode || undefined);
  }
  if (
    rawCode === 'NOT_FOUND' ||
    rawCode === 'ENOENT' ||
    rawCode === 'FILE_NOT_FOUND' ||
    rawCode === 'ARTIFACT_NOT_FOUND' ||
    haystack.includes('not found') ||
    haystack.includes('no such file') ||
    haystack.includes('enoent')
  ) {
    return new DocumentReadError('NOT_FOUND', message || 'File not found', rawCode || undefined);
  }
  if (
    rawCode === 'TOO_LARGE' ||
    rawCode === 'FILE_TOO_LARGE' ||
    rawCode === 'PAYLOAD_TOO_LARGE' ||
    haystack.includes('too large') ||
    haystack.includes('exceeds') ||
    haystack.includes('size limit')
  ) {
    return new DocumentReadError('TOO_LARGE', message || 'File is too large', rawCode || undefined);
  }
  if (
    rawCode === 'SENSITIVE_BLOCKED' ||
    rawCode === 'SENSITIVE_FILE' ||
    rawCode === 'FILE_PATH_FORBIDDEN' ||
    rawCode === 'FORBIDDEN' ||
    rawCode === 'PERMISSION_DENIED' ||
    rawCode === 'ACCESS_DENIED' ||
    rawCode === 'EACCES' ||
    haystack.includes('sensitive') ||
    haystack.includes('blocked') ||
    haystack.includes('forbidden') ||
    haystack.includes('permission denied')
  ) {
    return new DocumentReadError('SENSITIVE_BLOCKED', message || 'Access blocked', rawCode || undefined);
  }
  if (
    rawCode === 'UNSUPPORTED_ACTION' ||
    rawCode === 'UNKNOWN_ACTION' ||
    rawCode === 'METHOD_NOT_FOUND' ||
    haystack.includes('unsupported action') ||
    haystack.includes('unknown method')
  ) {
    return new DocumentReadError('UNSUPPORTED_ACTION', message || 'Unsupported action', rawCode || undefined);
  }
  return new DocumentReadError('UNAVAILABLE', message || 'Document unavailable', rawCode || undefined);
}

/** Normalize a raw `files/read` or `artifacts/read` response into a consistent `DocumentPayload`. */
export function normalizeDocumentResponse(
  raw: unknown,
  fallback: {
    path?: string;
    artifactId?: string;
    title?: string;
    nodeId?: string;
    mimeType?: string;
    line?: number;
    endLine?: number;
  },
): DocumentPayload {
  const root = asRecord(raw);
  const nested = asRecord(root.file ?? root.artifact ?? root.document);
  const src = Object.keys(nested).length > 0 ? {...root, ...nested} : root;

  const resolvedPath = pickString(src.resolvedPath, src.path, fallback.path) ?? '';
  const title = pickString(fallback.title, src.title, src.name) ?? (fileNameOf(resolvedPath) || fallback.artifactId || 'Document');
  const rawMime = pickString(src.mimeType, src.mime, src.contentType, fallback.mimeType);
  const mimeType = inferMimeType(resolvedPath || title, rawMime);
  const format = classifyDocumentFormat(resolvedPath || title, mimeType);

  const encoding = typeof src.encoding === 'string' ? src.encoding.toLowerCase() : '';
  const rawBase64 = pickString(
    src.base64,
    src.contentBase64,
    encoding === 'base64' ? src.content : undefined,
    encoding === 'base64' ? src.data : undefined,
  );
  const rawContent =
    encoding === 'base64'
      ? undefined
      : typeof src.content === 'string'
        ? src.content
        : typeof src.text === 'string'
          ? src.text
          : typeof src.data === 'string'
            ? src.data
            : undefined;

  const localUri = pickString(src.localUri, src.fileUri, src.uri, src.localPath);
  const sizeBytes = pickNumber(src.sizeBytes, src.size, src.bytes);
  const truncated = src.truncated === true ? true : undefined;
  const nodeId = pickString(src.nodeId, fallback.nodeId);
  const nodeName = pickString(src.nodeName, src.computerName);
  const artifactId = pickString(src.artifactId, src.id, fallback.artifactId);

  return {
    path: resolvedPath,
    title,
    format,
    mimeType,
    ...(rawContent !== undefined ? {content: rawContent} : {}),
    ...(rawBase64 !== undefined ? {base64: rawBase64} : {}),
    ...(localUri !== undefined ? {localUri} : {}),
    ...(sizeBytes !== undefined ? {sizeBytes} : {}),
    ...(truncated ? {truncated} : {}),
    ...(nodeId ? {nodeId} : {}),
    ...(nodeName ? {nodeName} : {}),
    ...(artifactId ? {artifactId} : {}),
    ...(fallback.line ? {line: fallback.line} : {}),
    ...(fallback.endLine ? {endLine: fallback.endLine} : {}),
  };
}

/** Build a React Native `<Image>` URI from a normalized document payload. */
export function buildImageUri(doc: DocumentPayload): string | null {
  if (doc.localUri && /^(file:\/\/|content:\/\/|https?:\/\/|data:image\/)/i.test(doc.localUri)) {
    return doc.localUri;
  }
  if (doc.base64) {
    if (doc.base64.startsWith('data:')) return doc.base64;
    const mime = doc.mimeType.startsWith('image/') ? doc.mimeType : 'image/png';
    return `data:${mime};base64,${doc.base64}`;
  }
  if (doc.localUri && doc.localUri.startsWith('/')) {
    return `file://${doc.localUri}`;
  }
  return null;
}

/** Read a document via `artifacts/read` or `files/read`, normalizing path/line suffixes and errors. */
export async function readDocumentWithGateway(
  request: DocumentOpenRequest,
  callGateway: DocumentGatewayCaller,
): Promise<DocumentPayload> {
  const parsed = request.path ? parseDocumentTarget(request.path) : {path: '', raw: ''};
  const line = request.line ?? parsed.line;
  const endLine = request.endLine ?? parsed.endLine;
  const resolvedPath = parsed.path ? resolveDocumentPath(parsed.path, request.cwd) : '';

  if (request.content !== undefined || request.base64 !== undefined || request.localUri !== undefined) {
    return normalizeDocumentResponse(
      {
        path: resolvedPath,
        title: request.title,
        mimeType: request.mimeType,
        content: request.content,
        base64: request.base64,
        localUri: request.localUri,
      },
      {
        path: resolvedPath,
        artifactId: request.artifactId,
        title: request.title,
        nodeId: request.nodeId,
        mimeType: request.mimeType,
        line,
        endLine,
      },
    );
  }

  const fallback = {
    path: resolvedPath,
    artifactId: request.artifactId,
    title: request.title,
    nodeId: request.nodeId,
    mimeType: request.mimeType,
    line,
    endLine,
  };

  if (request.artifactId) {
    try {
      const response = await callGateway('artifacts/read', {
        artifactId: request.artifactId,
        ...(request.nodeId ? {nodeId: request.nodeId} : {}),
      });
      return normalizeDocumentResponse(response, fallback);
    } catch (error) {
      const classified = classifyDocumentError(error);
      if (classified.code !== 'UNSUPPORTED_ACTION' || !resolvedPath) {
        throw classified;
      }
      // Fall through to `files/read` if the backend only exposes `files/read`.
    }
  }

  if (request.unresolved) {
    throw new DocumentReadError('INVALID_PATH', 'Filename only — no full path found to open.', 'INVALID_PATH');
  }

  if (!resolvedPath) {
    throw new DocumentReadError('INVALID_PATH', 'Missing file path', 'PATH_REQUIRED');
  }

  if (!isAbsoluteOrUriPath(resolvedPath)) {
    throw new DocumentReadError('INVALID_PATH', 'Filename only — no full path found to open.', 'INVALID_PATH');
  }

  try {
    const response = await callGateway('files/read', {
      path: resolvedPath,
      ...(request.nodeId ? {nodeId: request.nodeId} : {}),
    });
    return normalizeDocumentResponse(response, fallback);
  } catch (error) {
    throw classifyDocumentError(error);
  }
}

/** Normalize one raw artifact record from `artifacts/list`, `artifacts/publish`, or `artifacts/mark`. */
export function normalizeArtifactSummary(raw: unknown): ArtifactSummary | null {
  const src = asRecord(raw);
  const artifactId = pickString(src.artifactId, src.id)?.trim();
  if (!artifactId) return null;

  const path = pickString(src.path, src.resolvedPath)?.trim() ?? '';
  const rawTitle = pickString(src.title, src.name)?.trim();
  const title = rawTitle || (path ? fileNameOf(path) : '') || artifactId;
  const summary = pickString(src.summary, src.description)?.trim();
  const mimeType = pickString(src.mimeType, src.mime, src.contentType)?.trim();
  const sizeBytes = pickNumber(src.sizeBytes, src.size, src.bytes);
  const nodeId = pickString(src.nodeId)?.trim();
  const conversationId = pickString(src.conversationId)?.trim();
  const projectId = pickString(src.projectId)?.trim();
  const createdAt = pickNumber(src.createdAt, src.createdAtMs);

  return {
    artifactId,
    title,
    ...(summary ? {summary} : {}),
    path,
    ...(mimeType ? {mimeType} : {}),
    ...(sizeBytes !== undefined ? {sizeBytes} : {}),
    ...(nodeId ? {nodeId} : {}),
    ...(conversationId ? {conversationId} : {}),
    ...(projectId ? {projectId} : {}),
    ...(createdAt !== undefined ? {createdAt} : {}),
  };
}

/** Normalize a raw `artifacts/list` response into a deduplicated `ArtifactListResult`. */
export function normalizeArtifactListResponse(raw: unknown): ArtifactListResult {
  const root = asRecord(raw);
  const nested = asRecord(root.result ?? root.data);
  const src = Object.keys(nested).length > 0 && ('artifacts' in nested || 'items' in nested) ? nested : root;
  const rawList = Array.isArray(src.artifacts)
    ? src.artifacts
    : Array.isArray(src.items)
      ? src.items
      : [];

  const artifacts: ArtifactSummary[] = [];
  const seen = new Set<string>();
  for (const item of rawList) {
    const normalized = normalizeArtifactSummary(item);
    if (!normalized || seen.has(normalized.artifactId)) continue;
    seen.add(normalized.artifactId);
    artifacts.push(normalized);
  }

  const total = pickNumber(src.total) ?? artifacts.length;
  const truncated = src.truncated === true;
  return {artifacts, total, truncated};
}

/** List durable artifacts via `artifacts/list`, sending only schema-approved filter fields. */
export async function listArtifactsWithGateway(
  request: ArtifactListRequest,
  callGateway: ArtifactListGatewayCaller,
): Promise<ArtifactListResult> {
  const params: Record<string, unknown> = {};
  const conversationId = request.conversationId?.trim();
  const projectId = request.projectId?.trim();
  if (conversationId) params.conversationId = conversationId;
  if (projectId) params.projectId = projectId;
  if (typeof request.limit === 'number' && Number.isInteger(request.limit) && request.limit >= 1) {
    params.limit = Math.min(request.limit, 200);
  }

  try {
    const response = await callGateway('artifacts/list', params);
    return normalizeArtifactListResponse(response);
  } catch (error) {
    throw classifyDocumentError(error);
  }
}
