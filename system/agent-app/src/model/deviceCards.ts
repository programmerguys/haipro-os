/**
 * View-model helpers for HaiPro Connect device cards: builds capability chips,
 * status/transport metadata, health diagnostics, and the one-tap Remote Screen route.
 * Pure TypeScript so every formatting rule is unit-tested in Node.
 */
import type {Language} from '../i18n/index.ts';
import {connectTextFor} from '../i18n/connect.ts';
import {capabilityLabel, statusLabel, transportLabel, type HaiproNode} from './connect.ts';

export interface DeviceCardModel {
  id: string;
  title: string;
  statusLine: string;
  transportBadge: string;
  capabilityChips: string[];
  detailLine: string;
  warning: string;
  remoteScreenRoute: string;
  canOpenRemoteScreen: boolean;
}

/** Builds the display model for a single connected computer card. */
export function buildDeviceCardModel(node: HaiproNode, language: Language): DeviceCardModel {
  const t = connectTextFor(language);
  const transportBadge = transportLabel(node.transport, language);
  const statusParts = [statusLabel(node.status, language), transportBadge];
  if (node.runningTasks > 0) statusParts.push(t('runningTasks', {count: node.runningTasks}));

  const detailParts: string[] = [node.id];
  if (node.screenWidth > 0 && node.screenHeight > 0) {
    detailParts.push(t('screenResolution', {w: node.screenWidth, h: node.screenHeight}));
  }
  if (node.transport === 'connect') {
    if (node.sessionActive) detailParts.push(t('relayActive'));
    else if (node.accountTokenReady && node.secretReady) detailParts.push(t('relayReady'));
  }
  if (node.pollSeconds > 0) {
    detailParts.push(t('pollEvery', {seconds: node.pollSeconds}));
  }
  for (const tag of node.labels.slice(0, 3)) {
    detailParts.push(tag);
  }

  let warning = '';
  if (!node.secretReady) warning = t('secretMissing');
  else if (node.transport === 'connect' && !node.accountTokenReady) warning = t('tokenMissing');
  else if (node.screenError && node.status === 'offline') warning = node.screenError;
  else if (node.pollOk === false && node.pollError) warning = `${t('lastPollFailed')} (${node.pollError})`;

  return {
    id: node.id,
    title: node.label,
    statusLine: statusParts.join(' · '),
    transportBadge,
    capabilityChips: node.capabilities.map(cap => capabilityLabel(cap, language)),
    detailLine: detailParts.join(' · '),
    warning,
    remoteScreenRoute: node.screenTarget ? `/workspaces?target=${encodeURIComponent(node.screenTarget)}` : '/workspaces',
    canOpenRemoteScreen: node.hasScreen,
  };
}
