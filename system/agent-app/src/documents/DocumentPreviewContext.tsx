/**
 * Lightweight React Context for opening the fullscreen `DocumentPreviewModal` from anywhere
 * inside the chat (e.g. clickable Markdown file path chips) without changing intermediate component signatures.
 */
import React, {createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode, type RefObject} from 'react';
import type {Language} from '../i18n';
import type {Activity} from '../model/session';
import {isLocalAndroidPath, resolveBareFilenameFromActivity, type ActivityStepLike} from './activityPathResolver';
import type {ArtifactSummary, DocumentOpenRequest} from './documentClient';
import {DocumentPreviewModal} from './DocumentPreviewModal';

export type ArtifactOpenTarget = Pick<ArtifactSummary, 'artifactId'> & Partial<Pick<ArtifactSummary, 'title' | 'path' | 'mimeType' | 'nodeId'>>;

export interface DocumentPreviewContextValue {
  openFile: (path: string, line?: number, endLine?: number, activity?: readonly Partial<ActivityStepLike>[]) => void;
  openArtifact: (artifact: ArtifactOpenTarget | string) => void;
  openDocument: (request: DocumentOpenRequest) => void;
  closeDocument: () => void;
}

export const DocumentPreviewContext = createContext<DocumentPreviewContextValue | null>(null);

export const useDocumentPreview = (): DocumentPreviewContextValue | null =>
  useContext(DocumentPreviewContext);

export interface DocumentPreviewProviderProps {
  language: Language;
  defaultNodeId?: string;
  defaultCwd?: string;
  defaultPaths?: readonly string[];
  controllerRef?: RefObject<DocumentPreviewContextValue | null>;
  children: ReactNode;
}

export function DocumentPreviewProvider({
  language,
  defaultNodeId,
  defaultCwd,
  defaultPaths,
  controllerRef,
  children,
}: DocumentPreviewProviderProps) {
  const [activeRequest, setActiveRequest] = useState<DocumentOpenRequest | null>(null);

  const fallbackPaths = useMemo(() => {
    const out: string[] = [];
    if (defaultPaths?.length) {
      for (const p of defaultPaths) {
        if (p && !out.includes(p)) out.push(p);
      }
    }
    if (defaultCwd && !out.includes(defaultCwd)) {
      out.push(defaultCwd);
    }
    return out;
  }, [defaultPaths, defaultCwd]);

  const openDocument = useCallback((request: DocumentOpenRequest) => {
    setActiveRequest({
      ...(defaultNodeId ? {nodeId: defaultNodeId} : {}),
      ...(defaultCwd ? {cwd: defaultCwd} : {}),
      ...request,
    });
  }, [defaultNodeId, defaultCwd]);

  const openFile = useCallback((
    rawPath: string,
    line?: number,
    endLine?: number,
    activity?: readonly Partial<ActivityStepLike>[],
  ) => {
    const resolved = resolveBareFilenameFromActivity(rawPath, activity, fallbackPaths);
    const resolvedLine = line ?? resolved.line;
    const resolvedEndLine = endLine ?? resolved.endLine;
    if (resolved.source === 'unresolved') {
      if (!resolved.query) return;
      openDocument({
        path: resolved.query,
        title: resolved.query,
        unresolved: true,
        ...(resolvedLine ? {line: resolvedLine} : {}),
        ...(resolvedEndLine ? {endLine: resolvedEndLine} : {}),
      });
      return;
    }
    if (!resolved.path) return;
    const nodeOverride =
      resolved.nodeId !== undefined
        ? {nodeId: resolved.nodeId}
        : resolved.source === 'activity' && isLocalAndroidPath(resolved.path)
          ? {nodeId: undefined}
          : {};
    openDocument({
      path: resolved.path,
      ...nodeOverride,
      ...(resolvedLine ? {line: resolvedLine} : {}),
      ...(resolvedEndLine ? {endLine: resolvedEndLine} : {}),
    });
  }, [fallbackPaths, openDocument]);

  const openArtifact = useCallback((artifact: ArtifactOpenTarget | string) => {
    const target = typeof artifact === 'string' ? {artifactId: artifact} : artifact;
    const id = target.artifactId?.trim();
    if (!id) return;
    setActiveRequest({
      artifactId: id,
      ...(target.title ? {title: target.title} : {}),
      ...(target.path ? {path: target.path} : {}),
      ...(target.mimeType ? {mimeType: target.mimeType} : {}),
      ...(target.nodeId ? {nodeId: target.nodeId} : {}),
    });
  }, []);

  const closeDocument = useCallback(() => {
    setActiveRequest(null);
  }, []);

  const value = useMemo<DocumentPreviewContextValue>(
    () => ({openFile, openArtifact, openDocument, closeDocument}),
    [openFile, openArtifact, openDocument, closeDocument],
  );

  useEffect(() => {
    if (!controllerRef) return;
    controllerRef.current = value;
    return () => {
      if (controllerRef.current === value) controllerRef.current = null;
    };
  }, [controllerRef, value]);

  return (
    <DocumentPreviewContext.Provider value={value}>
      {children}
      <DocumentPreviewModal
        visible={activeRequest !== null}
        request={activeRequest}
        language={language}
        onClose={closeDocument}
        onOpenFile={openFile}
      />
    </DocumentPreviewContext.Provider>
  );
}

export interface DocumentTurnScopeProps {
  activity?: readonly Activity[];
  children: ReactNode;
}

/**
 * Scopes `DocumentPreviewContext.openFile` to a single assistant turn's `activity`
 * so bare filenames clicked inside that reply resolve against tool paths from the same turn.
 */
export function DocumentTurnScope({activity, children}: DocumentTurnScopeProps) {
  const parent = useContext(DocumentPreviewContext);
  const value = useMemo<DocumentPreviewContextValue | null>(() => {
    if (!parent) return null;
    if (!activity?.length) return parent;
    return {
      ...parent,
      openFile: (path: string, line?: number, endLine?: number, explicitActivity?: readonly Partial<ActivityStepLike>[]) =>
        parent.openFile(path, line, endLine, explicitActivity ?? activity),
    };
  }, [parent, activity]);

  if (!value || value === parent) return <>{children}</>;
  return <DocumentPreviewContext.Provider value={value}>{children}</DocumentPreviewContext.Provider>;
}
