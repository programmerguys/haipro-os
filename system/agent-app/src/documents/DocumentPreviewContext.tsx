/**
 * Lightweight React Context for opening the fullscreen `DocumentPreviewModal` from anywhere
 * inside the chat (e.g. clickable Markdown file path chips) without changing intermediate component signatures.
 */
import React, {createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode, type RefObject} from 'react';
import type {Language} from '../i18n';
import type {ArtifactSummary, DocumentOpenRequest} from './documentClient';
import {DocumentPreviewModal} from './DocumentPreviewModal';
import {parseDocumentTarget} from './documentTarget';

export type ArtifactOpenTarget = Pick<ArtifactSummary, 'artifactId'> & Partial<Pick<ArtifactSummary, 'title' | 'path' | 'mimeType' | 'nodeId'>>;

export interface DocumentPreviewContextValue {
  openFile: (path: string, line?: number, endLine?: number) => void;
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
  controllerRef?: RefObject<DocumentPreviewContextValue | null>;
  children: ReactNode;
}

export function DocumentPreviewProvider({
  language,
  defaultNodeId,
  defaultCwd,
  controllerRef,
  children,
}: DocumentPreviewProviderProps) {
  const [activeRequest, setActiveRequest] = useState<DocumentOpenRequest | null>(null);

  const openDocument = useCallback((request: DocumentOpenRequest) => {
    setActiveRequest({
      ...(defaultNodeId ? {nodeId: defaultNodeId} : {}),
      ...(defaultCwd ? {cwd: defaultCwd} : {}),
      ...request,
    });
  }, [defaultNodeId, defaultCwd]);

  const openFile = useCallback((rawPath: string, line?: number, endLine?: number) => {
    const parsed = parseDocumentTarget(rawPath);
    if (!parsed.path) return;
    openDocument({
      path: parsed.path,
      ...(line ?? parsed.line ? {line: line ?? parsed.line} : {}),
      ...(endLine ?? parsed.endLine ? {endLine: endLine ?? parsed.endLine} : {}),
    });
  }, [openDocument]);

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
