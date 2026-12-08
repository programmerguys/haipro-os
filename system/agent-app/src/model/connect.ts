/**
 * Pure model for the HaiPro Connect device management screen.
 * Merges live read-only data from `remote/nodes`, `screens` (`screen/list`), and `delegates`
 * (`delegate/list`) into a unified list of connected computers with inferred device icons,
 * transport type, capabilities, online status, and star-orbit canvas geometry.
 *
 * Free of React and native imports so every parser and layout rule is unit-tested in Node.
 */
import type {Language} from '../i18n/index.ts';
import {connectTextFor} from '../i18n/connect.ts';
import {computerRoster, type RefreshError} from './computers.ts';
import type {Delegation} from './delegation.ts';
import type {ScreenEntry} from './screens.ts';

export type DeviceType = 'mac_mini' | 'laptop' | 'desktop' | 'server' | 'phone' | 'tablet' | 'tv' | 'speaker' | 'car' | 'generic';

export type IconSource =
  | {tier: 'custom'; kind: 'svg-data'; svg: string}
  | {tier: 'custom'; kind: 'svg-url'; uri: string}
  | {tier: 'custom'; kind: 'image'; uri: string}
  | {tier: 'builtin'; key: DeviceType}
  | {tier: 'generic'};

export type ConnectTransport = 'connect' | 'direct';
export type ConnectCapability = 'delegate' | 'screen' | 'files' | 'chat' | 'ota';
export type ConnectNodeStatus = 'online' | 'standby' | 'offline' | 'unconfigured';
export type StateTone = 'success' | 'attention' | 'muted' | 'error';

export interface RawRemoteNode {
  id: string;
  label: string;
  transport: ConnectTransport;
  tasks: string[];
  labels: string[];
  platform: string;
  pollSeconds: number;
  secretReady: boolean;
  connectRegistered: boolean;
  accountTokenReady: boolean;
  sessionActive: boolean;
  pollOk: boolean | null;
  pollError: string;
  machineId: string;
}

export interface ParsedRemoteNodes {
  configured: boolean;
  nodes: RawRemoteNode[];
  errors: string[];
}

export interface HaiproNode {
  id: string;
  label: string;
  deviceType: DeviceType;
  transport: ConnectTransport;
  status: ConnectNodeStatus;
  capabilities: ConnectCapability[];
  labels: string[];
  runningTasks: number;
  hasScreen: boolean;
  screenTarget: string | null;
  screenOnline: boolean;
  screenWidth: number;
  screenHeight: number;
  screenError: string;
  secretReady: boolean;
  accountTokenReady: boolean;
  sessionActive: boolean;
  pollSeconds: number;
  pollOk: boolean | null;
  pollError: string;
}

const rec = (value: unknown): Record<string, unknown> =>
  value !== null && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {};

const str = (value: unknown, max = 80): string =>
  typeof value === 'string' ? value.replace(/[\u0000-\u001f\u007f]+/g, ' ').trim().slice(0, max) : '';

const strList = (value: unknown, limit = 64): string[] =>
  Array.isArray(value) ? value.map(item => str(item, 64)).filter(Boolean).slice(0, limit) : [];

/** Infers the best built-in hardware icon for a connected device. */
export function inferDeviceType(nodeId: string, label = '', labels: readonly string[] = [], platform = ''): DeviceType {
  const names = `${nodeId} ${label} ${labels.join(' ')} ${platform}`.toLowerCase();
  if (/(^|[\s_-])(tv|android[\s_-]?tv|apple[\s_-]?tv|google[\s_-]?tv|smart[\s_-]?tv|fire[\s_-]?tv|webos|tizen)([\s_-]|$)|电视/.test(names)) return 'tv';
  if (/mac[\s_-]*mini/.test(names)) return 'mac_mini';
  if (/\b(server|vps|nas|linux|ubuntu|debian|rack|cloud|ec2|droplet)\b|[-_](srv|vps)\b/.test(names)) return 'server';
  if (/macbook|\bair\b|laptop|notebook|thinkpad|\bmbp\b|\bmba\b|portable/.test(names)) return 'laptop';
  return 'desktop';
}

/** Parses the read-only `remote/nodes` gateway response defensively (never reads or exposes secrets). */
export function parseRemoteNodes(value: unknown): ParsedRemoteNodes {
  const root = rec(value);
  const configured = root.configured === true;
  const rows = Array.isArray(root.nodes) ? root.nodes : [];
  const seen = new Set<string>();
  const nodes: RawRemoteNode[] = [];
  for (const raw of rows) {
    const row = rec(raw);
    const id = str(row.id, 32);
    if (!id || !/^[a-z0-9][a-z0-9_-]{0,31}$/.test(id) || seen.has(id)) continue;
    seen.add(id);
    const transport: ConnectTransport = row.transport === 'connect' ? 'connect' : 'direct';
    const connectObj = rec(row.connect);
    const sessionObj = rec(connectObj.session);
    const pollObj = row.poll !== undefined ? rec(row.poll) : null;
    const pollOk = pollObj && typeof pollObj.ok === 'boolean' ? pollObj.ok : null;
    nodes.push({
      id,
      label: str(row.label, 80) || str(row.name, 80) || id,
      transport,
      tasks: strList(row.tasks, 64),
      labels: strList(row.labels, 16),
      platform: str(row.platform, 48) || str(connectObj.platform, 48),
      pollSeconds: typeof row.pollSeconds === 'number' && Number.isFinite(row.pollSeconds) && row.pollSeconds > 0 ? Math.round(row.pollSeconds) : 0,
      secretReady: row.secretReady !== false,
      connectRegistered: connectObj.registered === true,
      accountTokenReady: transport === 'connect' ? connectObj.accountTokenReady !== false : true,
      sessionActive: sessionObj.active === true,
      pollOk,
      pollError: pollObj ? str(pollObj.error, 96) : '',
      machineId: str(connectObj.machineId, 64),
    });
  }
  const errors = Array.isArray(root.errors) ? root.errors.map(item => str(item, 120)).filter(Boolean) : [];
  return {configured, nodes, errors};
}

/** Derives human-facing capability badges from a node's configured tasks and screen availability. */
export function deriveCapabilities(tasks: readonly string[], hasScreen: boolean, pollSeconds = 0): ConnectCapability[] {
  const caps: ConnectCapability[] = [];
  if (tasks.some(task => task.startsWith('delegate.'))) caps.push('delegate');
  if (hasScreen || tasks.some(task => task.startsWith('screen.'))) caps.push('screen');
  if (tasks.some(task => task === 'file.read' || task.startsWith('files.') || task.startsWith('artifact.'))) caps.push('files');
  if (tasks.some(task => task === 'chat.send' || task.startsWith('chat.')) || pollSeconds > 0) caps.push('chat');
  if (tasks.some(task => task.startsWith('ota.'))) caps.push('ota');
  return caps;
}

/**
 * Merges `remote/nodes`, `screens/list`, and `delegates/list` into the screen's unified node list.
 * Online nodes come first, then standby, then offline, then unconfigured; ties sort by label/id.
 */
export function mergeConnectNodes(input: {
  remoteNodes?: readonly RawRemoteNode[];
  screens?: readonly ScreenEntry[];
  delegations?: readonly Delegation[];
  refreshErrors?: readonly RefreshError[];
}): HaiproNode[] {
  const remoteNodes = input.remoteNodes ?? [];
  const screens = input.screens ?? [];
  const delegations = input.delegations ?? [];
  const refreshErrors = input.refreshErrors ?? [];

  const screenByNode = new Map<string, ScreenEntry>();
  for (const screen of screens) {
    if (screen.kind === 'remote' && screen.target.startsWith('remote:')) {
      screenByNode.set(screen.target.slice('remote:'.length), screen);
    }
  }

  const roster = computerRoster(delegations, refreshErrors);
  const rosterByNode = new Map(roster.map(c => [c.nodeId, c]));
  const unreachable = new Set(refreshErrors.map(e => e.nodeId));
  const rawByNode = new Map(remoteNodes.map(n => [n.id, n]));

  const allIds = new Set<string>([
    ...rawByNode.keys(),
    ...screenByNode.keys(),
    ...rosterByNode.keys(),
  ]);

  const merged: HaiproNode[] = [];
  for (const id of allIds) {
    const raw = rawByNode.get(id);
    const screen = screenByNode.get(id);
    const comp = rosterByNode.get(id);

    const label = raw?.label || screen?.label || comp?.label || id;
    const labels = raw?.labels ?? [];
    const transport: ConnectTransport = raw?.transport ?? 'connect';
    const hasScreen = Boolean(screen) || Boolean(raw?.tasks.some(t => t.startsWith('screen.')));
    const tasks = raw?.tasks ?? (comp ? ['delegate.start'] : []);
    const capabilities = deriveCapabilities(tasks, hasScreen, raw?.pollSeconds ?? 0);

    const secretReady = raw ? raw.secretReady : true;
    const accountTokenReady = raw ? raw.accountTokenReady : true;
    const sessionActive = raw ? raw.sessionActive : false;
    const pollOk = raw ? raw.pollOk : null;

    let status: ConnectNodeStatus;
    if (!secretReady || (transport === 'connect' && !accountTokenReady)) {
      status = 'unconfigured';
    } else if (screen?.online || sessionActive || pollOk === true || comp?.presence === 'online') {
      status = 'online';
    } else if (unreachable.has(id) || (screen && !screen.online && Boolean(screen.error)) || pollOk === false) {
      status = 'offline';
    } else {
      status = 'standby';
    }

    merged.push({
      id,
      label,
      deviceType: inferDeviceType(id, label, labels, raw?.platform ?? ''),
      transport,
      status,
      capabilities,
      labels,
      runningTasks: comp?.running ?? 0,
      hasScreen,
      screenTarget: hasScreen ? `remote:${id}` : null,
      screenOnline: screen?.online === true,
      screenWidth: screen?.width ?? 0,
      screenHeight: screen?.height ?? 0,
      screenError: screen?.error ?? '',
      secretReady,
      accountTokenReady,
      sessionActive,
      pollSeconds: raw?.pollSeconds ?? 0,
      pollOk,
      pollError: raw?.pollError ?? '',
    });
  }

  const rank: Record<ConnectNodeStatus, number> = {online: 0, standby: 1, offline: 2, unconfigured: 3};
  return merged.sort((a, b) => rank[a.status] - rank[b.status] || a.id.localeCompare(b.id));
}

export function stateTone(status: ConnectNodeStatus): StateTone {
  if (status === 'online') return 'success';
  if (status === 'standby') return 'attention';
  if (status === 'unconfigured') return 'error';
  return 'muted';
}

export const isLive = (status: ConnectNodeStatus): boolean => status === 'online';

export function resolveIcon(node: Pick<HaiproNode, 'deviceType'>): IconSource {
  return {tier: 'builtin', key: node.deviceType};
}

export function statusLabel(status: ConnectNodeStatus, language: Language): string {
  const t = connectTextFor(language);
  switch (status) {
    case 'online': return t('statusOnline');
    case 'standby': return t('statusStandby');
    case 'offline': return t('statusOffline');
    case 'unconfigured': return t('statusUnconfigured');
  }
}

export function transportLabel(transport: ConnectTransport, language: Language): string {
  const t = connectTextFor(language);
  return transport === 'connect' ? t('transportConnect') : t('transportDirect');
}

export function capabilityLabel(cap: ConnectCapability, language: Language): string {
  const t = connectTextFor(language);
  switch (cap) {
    case 'delegate': return t('capDelegate');
    case 'screen': return t('capScreen');
    case 'files': return t('capFiles');
    case 'chat': return t('capChat');
    case 'ota': return t('capOta');
  }
}

/** Short label for the orbit bubble pill (at most 14 chars). */
export function orbitName(name: string): string {
  const trimmed = name.trim();
  return trimmed.length > 14 ? `${trimmed.slice(0, 13)}…` : trimmed;
}

export interface OrbitSlot {x: number; y: number; ring: 0 | 1}
export interface OrbitLayout {
  center: {x: number; y: number};
  radii: [number, number];
  aspect: number;
  slots: OrbitSlot[];
  labelHalf: number;
}

/**
 * Places `count` orbiting bubbles (nodes + the "+" Connect bubble) on one or two elliptical rings
 * around the centre phone orb so bubbles and labels stay legible on any portrait or foldable screen.
 */
export function orbitLayout(count: number, width: number, height: number): OrbitLayout {
  const w = Math.max(240, width);
  const h = Math.max(200, height);
  const center = {x: w / 2, y: h * 0.5};
  const maxRy = Math.max(70, Math.min(h * 0.36, 148));
  const maxRx = Math.max(96, Math.min(w * 0.39, 178));
  const aspect = Math.max(1, Math.min(1.45, maxRx / maxRy));
  const innerR = Math.round(maxRy * (count <= 5 ? 0.86 : 0.72));
  const outerR = Math.round(maxRy * 1.04);
  const radii: [number, number] = [innerR, outerR];

  const slots: OrbitSlot[] = [];
  if (count > 0) {
    const innerCount = Math.min(count, 5);
    const outerCount = Math.max(0, count - innerCount);
    const startAngle = -Math.PI / 2;
    for (let i = 0; i < innerCount; i++) {
      const angle = startAngle + (2 * Math.PI * i) / innerCount;
      slots.push({
        x: Math.round(center.x + innerR * aspect * Math.cos(angle)),
        y: Math.round(center.y + innerR * Math.sin(angle)),
        ring: 0,
      });
    }
    for (let i = 0; i < outerCount; i++) {
      const angle = startAngle + Math.PI / Math.max(1, outerCount) + (2 * Math.PI * i) / outerCount;
      slots.push({
        x: Math.round(center.x + outerR * aspect * Math.cos(angle)),
        y: Math.round(center.y + outerR * Math.sin(angle)),
        ring: 1,
      });
    }
  }
  const labelHalf = Math.max(46, Math.min(68, Math.floor(w / 6)));
  return {center, radii, aspect, slots, labelHalf};
}

/** Concise summary line for the `/system-ai` entry row. */
export function connectEntrySummary(nodes: readonly HaiproNode[], language: Language): string {
  const t = connectTextFor(language);
  if (!nodes.length) return t('entrySubtitle');
  const sep = language === 'zh' ? '、' : ', ';
  const names = nodes.slice(0, 2).map(n => n.label).join(sep) + (nodes.length > 2 ? '…' : '');
  const online = nodes.filter(n => n.status === 'online').length;
  return online > 0
    ? t('entrySummaryOnline', {names, online})
    : t('entrySummaryConfigured', {names, total: nodes.length});
}
