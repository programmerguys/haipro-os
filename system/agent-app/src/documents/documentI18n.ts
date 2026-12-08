/**
 * Complete Chinese / English i18n strings for the fullscreen document viewer.
 * Free of React and React Native imports so it runs directly in Node tests.
 */
import type {Language} from '../i18n/index.ts';

const english = {
  close: 'Close',
  back: 'Back',
  copy: 'Copy',
  copied: 'Copied',
  openWithSystem: 'Open with system',
  openWithSystemApp: 'Open with system app',
  retry: 'Try again',
  loadingDocument: 'Loading document…',
  emptyDocument: 'This file is empty.',
  truncatedNotice: 'Large file — showing a preview excerpt.',
  errorNotFoundTitle: 'File not found',
  errorNotFoundDetail: 'The file could not be found at this path. It may have been moved or deleted.',
  errorTooLargeTitle: 'File is too large',
  errorTooLargeDetail: 'This file exceeds the inline preview limit. Try opening it with a system app.',
  errorSensitiveTitle: 'Access blocked',
  errorSensitiveDetail: 'This file is protected as sensitive or outside readable permissions.',
  errorUnsupportedTitle: 'Preview service unavailable',
  errorUnsupportedDetail: 'The connected backend does not support file reading yet.',
  errorUnavailableTitle: 'Could not read document',
  errorUnavailableDetail: 'Check the device connection and try again.',
  openSystemFailed: 'No system app available to open this file.',
  openSystemRemoteOnly: 'This remote file has no local copy to hand off to a system app.',
  pdfCardSubtitle: 'PDF documents can be opened directly in your system reader.',
  officeCardSubtitle: 'Office documents can be opened directly in a compatible system app.',
  binaryCardSubtitle: 'This file format cannot be rendered inline. Open it with a system app.',
  pathLabel: 'Path',
  typeLabel: 'Type',
  sizeLabel: 'Size',
  nodeLabel: 'Device',
  unknownSize: 'Unknown',
  zoomIn: 'Zoom in',
  zoomOut: 'Zoom out',
  zoomReset: 'Reset zoom',
  imageLoadError: 'Could not display this image.',
  openFileHint: 'Tap to preview document',
} as const;

export type DocumentTextKey = keyof typeof english;

const chinese: Record<DocumentTextKey, string> = {
  close: '关闭',
  back: '返回',
  copy: '复制',
  copied: '已复制',
  openWithSystem: '系统打开',
  openWithSystemApp: '用系统应用打开',
  retry: '重试',
  loadingDocument: '正在加载文档…',
  emptyDocument: '该文件内容为空。',
  truncatedNotice: '文件较大，当前仅展示前段预览。',
  errorNotFoundTitle: '文件不存在',
  errorNotFoundDetail: '未在该路径找到此文件，可能已被移动或删除。',
  errorTooLargeTitle: '文件过大',
  errorTooLargeDetail: '该文件超出内嵌预览大小限制，请尝试用系统应用打开。',
  errorSensitiveTitle: '已拦截敏感文件',
  errorSensitiveDetail: '该文件属于受保护的敏感路径或当前无读取权限。',
  errorUnsupportedTitle: '暂不支持文件读取',
  errorUnsupportedDetail: '当前连接的后端版本尚未启用文档读取接口。',
  errorUnavailableTitle: '无法读取文档',
  errorUnavailableDetail: '请检查设备连接后重试。',
  openSystemFailed: '未找到可打开此文件的系统应用。',
  openSystemRemoteOnly: '该远端文件暂无本地副本，无法移交系统应用打开。',
  pdfCardSubtitle: 'PDF 文档支持直接调用系统阅读器查看。',
  officeCardSubtitle: 'Office 文档支持直接调用系统兼容应用查看。',
  binaryCardSubtitle: '该文件格式暂不支持直接渲染，可调用系统应用打开。',
  pathLabel: '路径',
  typeLabel: '类型',
  sizeLabel: '大小',
  nodeLabel: '设备',
  unknownSize: '未知',
  zoomIn: '放大',
  zoomOut: '缩小',
  zoomReset: '还原缩放',
  imageLoadError: '无法加载该图片。',
  openFileHint: '点击全屏预览文档',
};

export const documentTranslate = (language: Language, key: DocumentTextKey): string =>
  (language === 'zh' ? chinese : english)[key];

export const documentTextFor = (language: Language) => (key: DocumentTextKey): string =>
  documentTranslate(language, key);
