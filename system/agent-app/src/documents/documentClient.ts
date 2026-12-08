/**
 * Runtime document client connecting the fullscreen viewer to `files/read`, `artifacts/read`,
 * and Android's `FileProvider` + `ACTION_VIEW` native handoff.
 */
import {File, Paths} from 'expo-file-system';
import {callAgent, openDocumentWithSystem} from '../native/agent';
import {
  buildImageUri,
  classifyDocumentError,
  DocumentReadError,
  listArtifactsWithGateway,
  normalizeArtifactListResponse,
  normalizeArtifactSummary,
  normalizeDocumentResponse,
  readDocumentWithGateway,
  type ArtifactListGatewayCaller,
  type ArtifactListRequest,
  type ArtifactListResult,
  type ArtifactSummary,
  type DocumentErrorCode,
  type DocumentGatewayCaller,
  type DocumentOpenRequest,
  type DocumentPayload,
} from './documentClientCore';
import {fileNameOf} from './documentTarget';

export {
  buildImageUri,
  classifyDocumentError,
  DocumentReadError,
  listArtifactsWithGateway,
  normalizeArtifactListResponse,
  normalizeArtifactSummary,
  normalizeDocumentResponse,
  readDocumentWithGateway,
};
export type {
  ArtifactListGatewayCaller,
  ArtifactListRequest,
  ArtifactListResult,
  ArtifactSummary,
  DocumentErrorCode,
  DocumentGatewayCaller,
  DocumentOpenRequest,
  DocumentPayload,
};

/** Read a file or artifact via the Taku Agent gateway. */
export function readDocument(request: DocumentOpenRequest): Promise<DocumentPayload> {
  return readDocumentWithGateway(request, (action, params) => callAgent<Record<string, unknown>>(action, params));
}

/** List durable artifacts via `artifacts/list` (optionally filtered by `conversationId` or `projectId`). */
export function listArtifacts(request: ArtifactListRequest = {}): Promise<ArtifactListResult> {
  return listArtifactsWithGateway(request, (action, params) => callAgent<Record<string, unknown>>(action, params));
}

function sanitizeCacheName(name: string): string {
  const clean = name.replace(/[^A-Za-z0-9._-]/g, '_').replace(/^\.+/, '');
  return clean || 'document.bin';
}

export interface SystemOpenResult {
  ok: boolean;
  reason?: 'remote-only' | 'unavailable';
}

/**
 * Hand a loaded document off to an Android system app via `FileProvider` + `ACTION_VIEW`.
 * Stages remote/in-memory payloads into the app's cache directory first so `FileProvider` can grant read access.
 */
export async function openDocumentInSystemApp(doc: DocumentPayload): Promise<SystemOpenResult> {
  // 1. Direct local URI or Android path already on device.
  if (doc.localUri) {
    const opened = await openDocumentWithSystem(doc.localUri, doc.mimeType);
    if (opened) return {ok: true};
  }
  if (!doc.nodeId && doc.path && (doc.path.startsWith('/') || doc.path.startsWith('file://') || doc.path.startsWith('content://'))) {
    const opened = await openDocumentWithSystem(doc.path, doc.mimeType);
    if (opened) return {ok: true};
  }

  // 2. Stage fetched content or base64 payload into app cache and hand off via FileProvider.
  if (doc.base64 || doc.content !== undefined) {
    try {
      const fileName = sanitizeCacheName(fileNameOf(doc.path || doc.title));
      const staged = new File(Paths.cache, `preview-${Date.now()}-${fileName}`);
      if (doc.base64) {
        const rawB64 = doc.base64.includes(',') && doc.base64.startsWith('data:')
          ? doc.base64.slice(doc.base64.indexOf(',') + 1)
          : doc.base64;
        staged.write(rawB64, {encoding: 'base64'});
      } else if (doc.content !== undefined) {
        staged.write(doc.content);
      }
      const opened = await openDocumentWithSystem(staged.uri, doc.mimeType);
      return opened ? {ok: true} : {ok: false, reason: 'unavailable'};
    } catch {
      return {ok: false, reason: 'unavailable'};
    }
  }

  return {ok: false, reason: doc.nodeId ? 'remote-only' : 'unavailable'};
}
