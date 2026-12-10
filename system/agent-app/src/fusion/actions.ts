// SPDX-License-Identifier: Apache-2.0
/**
 * Fusion actions from JS: one gateway action, `fusion` with `{operation, args}`, which the system assistant turns
 * into the broker's `haipro` control `fusion/<operation>` (AgentGatewayProtocol.FUSION_OPERATIONS, the contract's
 * action table). A group that is not installed answers `FUSION_GROUP_UNAVAILABLE` (an AgentGatewayError code).
 */
import {callAgent} from '../native/agent';

export const FUSION_OPERATIONS = [
  'status',
  'task/list', 'task/get', 'task/answer', 'task/hide', 'task/unhide', 'task/open', 'task/track', 'task/inject', 'task/clear',
  'notch/shown', 'ledger/get', 'ledger/reset',
  'sidekey/state', 'sidekey/arm',
  'field/propose', 'field/get', 'field/insert', 'field/discard', 'field/probe', 'tools/list', 'tools/call',
  'saved/add', 'saved/list', 'saved/get', 'saved/delete', 'saved/read', 'entry/oneshot',
  'rules/get', 'rules/set', 'rules/recent', 'apps/list',
  'wheel/recommend', 'fleet/status', 'fleet/handoff',
] as const;

export type FusionOperation = typeof FUSION_OPERATIONS[number];

export const FUSION_GROUP_UNAVAILABLE = 'FUSION_GROUP_UNAVAILABLE';

export const fusionCall = <T = Record<string, unknown>>(operation: FusionOperation, args: Record<string, unknown> = {}): Promise<T> =>
  callAgent<T>('fusion', {operation, args});
