/**
 * Lightweight React Context for opening the fullscreen `DocumentPreviewModal` from anywhere
 * inside the chat (e.g. clickable Markdown file path chips) without changing intermediate component signatures.
 */
import React, {createContext, useCallback, useContext, useMemo, useState, type ReactNode} from 'react';
import type {Language} from '../i18n';
import type {DocumentOpenRequest} from './documentClient';
import {DocumentPreviewModal} from './DocumentPreviewModal';
import {parseDocumentTarget} from './documentTarget';

export interface DocumentPreviewContextValue {
  openFile: (path: string, line?: number, endLine?: number) => void;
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
  children: ReactNode;
}

export function DocumentPreviewProvider({
  language,
  defaultNodeId,
  defaultCwd,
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

  const closeDocument = useCallback(() => {
    setActiveRequest(null);
  }, []);

  const value = useMemo<DocumentPreviewContextValue>(
    () => ({openFile, openDocument, closeDocument}),
    [openFile, openDocument, closeDocument],
  );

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
